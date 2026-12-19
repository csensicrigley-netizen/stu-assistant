package com.stuassistant.app.nativeapp

import com.stuassistant.app.nativeapp.local.CampusEnvironment
import com.stuassistant.app.nativeapp.local.CampusFailureKind
import com.stuassistant.app.nativeapp.local.CampusProbeReport
import com.stuassistant.app.nativeapp.local.CampusRouteChangedException
import com.stuassistant.app.nativeapp.local.CampusRouteSnapshot
import com.stuassistant.app.nativeapp.local.CampusTransport
import com.stuassistant.app.nativeapp.local.LocalSchoolError
import com.stuassistant.app.nativeapp.local.LocalSchoolHttp
import com.stuassistant.app.nativeapp.local.SessionProbeStatus
import com.stuassistant.app.nativeapp.local.SourceProbeOutcome
import com.stuassistant.app.nativeapp.local.SourceReachability
import java.io.File
import java.time.ZonedDateTime
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CampusSyncCoordinatorTest {

    private class InMemoryJsonPersistence : CampusJsonPersistence {
        var stored: JSONObject? = null
        override fun read(): JSONObject? = stored?.let { JSONObject(it.toString()) }
        override fun write(value: JSONObject) {
            stored = JSONObject(value.toString())
        }
        override fun remove() {
            stored = null
        }
    }

    private fun wifiRoute(revision: Long = 1L) = CampusRouteSnapshot(
        revision = revision,
        transport = CampusTransport.WIFI,
        validated = true,
    )

    // =========================================================================
    // 1. CampusAutoReloginBreaker
    // =========================================================================

    @Test
    fun breaker_tripsOpenImmediatelyOnAllAuthSafetyFailuresAndPersists() {
        val tripCases = listOf(
            CampusFailureKind.LOGIN_REJECTED to "invalid_credentials",
            CampusFailureKind.INTERACTION_REQUIRED to "captcha_required",
            CampusFailureKind.AUTH_OUTCOME_UNKNOWN to "authentication_outcome_unknown",
            CampusFailureKind.SCHEMA_CHANGED to "authentication_schema_changed",
            CampusFailureKind.UNSAFE_ROUTE to "unsafe_redirect",
            CampusFailureKind.UNKNOWN to "identity_mismatch",
            CampusFailureKind.UNKNOWN to "authentication_identity_mismatch",
        )
        for ((kind, code) in tripCases) {
            val storage = InMemoryJsonPersistence()
            val breaker = CampusAutoReloginBreaker(storage)
            breaker.recordAttempt("jw", routeRevision = 1L)
            breaker.recordFailure("jw", routeRevision = 1L, failureKind = kind, errorCode = code)

            assertTrue("Expected circuit open for $kind/$code", breaker.isOpen("jw"))
            assertTrue("Expected openReasons entry for $kind/$code", breaker.openReasons().containsKey("jw"))

            // Reload from persistence and verify circuit remains OPEN even on a brand-new route revision.
            val reloaded = CampusAutoReloginBreaker(storage)
            val decision = reloaded.canAttempt("jw", wifiRoute(revision = 99L))
            assertFalse("Reloaded circuit must stay open for $kind/$code", decision.allowed)
            assertEquals(CampusAutoReloginBreaker.BlockReason.CIRCUIT_OPEN, decision.blockReason)

            // Manual login clears the circuit cleanly.
            reloaded.resetOnManualLogin("jw")
            assertFalse(reloaded.isOpen("jw"))
            assertTrue(reloaded.openReasons().isEmpty())
            assertTrue(reloaded.canAttempt("jw", wifiRoute(revision = 99L)).allowed)
            assertNull("Storage should be removed when no open/failed circuits remain", storage.stored)
        }
    }

    @Test
    fun breaker_enforcesPerRevisionCapAndConsecutiveFailurePause() {
        var now = 1_000_000L
        val storage = InMemoryJsonPersistence()
        val breaker = CampusAutoReloginBreaker(
            persistence = storage,
            clockMs = { now },
            consecutivePauseMs = 30 * 60_000L,
        )

        // Attempt 1 on revision 1 fails with TIMEOUT -> blocks retry on same revision 1.
        assertTrue(breaker.canAttempt("jw", wifiRoute(revision = 1L)).allowed)
        breaker.recordAttempt("jw", routeRevision = 1L)
        breaker.recordFailure("jw", routeRevision = 1L, failureKind = CampusFailureKind.TIMEOUT, errorCode = "request_timeout")
        assertFalse("Transport failure must not permanently open breaker", breaker.isOpen("jw"))

        val sameRev = breaker.canAttempt("jw", wifiRoute(revision = 1L))
        assertFalse(sameRev.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.REVISION_BUDGET_EXHAUSTED, sameRev.blockReason)

        // Switching to revision 2 allows 2nd attempt.
        assertTrue(breaker.canAttempt("jw", wifiRoute(revision = 2L)).allowed)
        breaker.recordAttempt("jw", routeRevision = 2L)
        breaker.recordFailure("jw", routeRevision = 2L, failureKind = CampusFailureKind.CONNECTION, errorCode = "network_error")

        // After 2 consecutive failures, even revision 3 is paused during the cooldown window.
        val rev3Immediate = breaker.canAttempt("jw", wifiRoute(revision = 3L))
        assertFalse(rev3Immediate.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.CONSECUTIVE_FAILURE_BUDGET_EXHAUSTED, rev3Immediate.blockReason)

        // After pause expires on a new route, one recovery attempt is allowed again.
        now += 31 * 60_000L
        assertFalse("Same revision 2 stays blocked even after pause", breaker.canAttempt("jw", wifiRoute(revision = 2L)).allowed)
        assertTrue("New revision 3 allowed after pause expires", breaker.canAttempt("jw", wifiRoute(revision = 3L)).allowed)

        // Recording success resets everything cleanly.
        breaker.recordSuccess("jw")
        assertTrue(breaker.canAttempt("jw", wifiRoute(revision = 2L)).allowed)
    }

    @Test
    fun breaker_blocksOfflineBlockedCaptivePortalAndFakeIpRoutes() {
        val breaker = CampusAutoReloginBreaker(InMemoryJsonPersistence())

        val offline = breaker.canAttempt("jw", CampusRouteSnapshot(1L, CampusTransport.OFFLINE))
        assertFalse(offline.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.OFFLINE, offline.blockReason)

        val blocked = breaker.canAttempt("jw", CampusRouteSnapshot(2L, CampusTransport.WIFI, blocked = true))
        assertFalse(blocked.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.ROUTE_BLOCKED, blocked.blockReason)

        val portal = breaker.canAttempt("jw", CampusRouteSnapshot(3L, CampusTransport.WIFI, captivePortal = true))
        assertFalse(portal.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.CAPTIVE_PORTAL, portal.blockReason)

        val fakeIp = breaker.canAttempt("jw", wifiRoute(revision = 4L), fakeIpSuspected = true)
        assertFalse(fakeIp.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.FAKE_IP_SUSPECTED, fakeIp.blockReason)

        // None of those route blocks should consume budget or open the circuit.
        assertFalse(breaker.isOpen("jw"))
        assertTrue(breaker.canAttempt("jw", wifiRoute(revision = 4L), fakeIpSuspected = false).allowed)
    }

    @Test
    fun breaker_scopesPerRevisionCounterToProcessEpochWhilePreservingOpenAndFailureState() {
        val storage = InMemoryJsonPersistence()
        val firstProcess = CampusAutoReloginBreaker(
            persistence = storage,
            processEpoch = "proc-1",
        )
        firstProcess.recordAttempt("jw", routeRevision = 1L)
        firstProcess.recordFailure("jw", routeRevision = 1L, failureKind = CampusFailureKind.TIMEOUT, errorCode = "request_timeout")

        // Same process reload preserves per-revision cap on revision 1.
        val sameProcessReload = CampusAutoReloginBreaker(
            persistence = storage,
            processEpoch = "proc-1",
        )
        val sameProcDecision = sameProcessReload.canAttempt("jw", wifiRoute(revision = 1L))
        assertFalse(sameProcDecision.allowed)
        assertEquals(CampusAutoReloginBreaker.BlockReason.REVISION_BUDGET_EXHAUSTED, sameProcDecision.blockReason)

        // Fresh OS process restart (new processEpoch) clears stale per-revision counter so revision 1
        // does NOT collide, while keeping consecutiveFailures and open circuits intact.
        val nextProcess = CampusAutoReloginBreaker(
            persistence = storage,
            processEpoch = "proc-2",
        )
        assertEquals(1, nextProcess.stateOf("jw").consecutiveFailures)
        assertEquals(-1L, nextProcess.stateOf("jw").lastAttemptRevision)
        assertTrue("Fresh process revision 1 must not collide with previous process", nextProcess.canAttempt("jw", wifiRoute(revision = 1L)).allowed)

        // Permanent open circuit MUST survive across process restarts.
        firstProcess.recordFailure("mystu", routeRevision = 1L, failureKind = CampusFailureKind.LOGIN_REJECTED, errorCode = "invalid_credentials")
        val nextProcessAfterTrip = CampusAutoReloginBreaker(
            persistence = storage,
            processEpoch = "proc-2",
        )
        assertTrue(nextProcessAfterTrip.isOpen("mystu"))
        assertEquals(
            CampusAutoReloginBreaker.BlockReason.CIRCUIT_OPEN,
            nextProcessAfterTrip.canAttempt("mystu", wifiRoute(revision = 1L)).blockReason,
        )
    }

    @Test
    fun backgroundMutationReload_reconcilesBreakerAndDeferredStoreAfterExternalWrites() {
        val breakerStorage = InMemoryJsonPersistence()
        val deferredStorage = InMemoryJsonPersistence()

        // Simulate live foreground instances + separate background worker instances sharing encrypted storage.
        val fgBreaker = CampusAutoReloginBreaker(breakerStorage, processEpoch = "proc-shared")
        val fgDeferred = CampusDeferredSyncStore(deferredStorage)
        fgDeferred.addAll(listOf("jw", "mystu"))
        assertEquals(setOf("jw", "mystu"), fgDeferred.read())
        assertFalse(fgBreaker.isOpen("jw"))

        val bgBreaker = CampusAutoReloginBreaker(breakerStorage, processEpoch = "proc-shared")
        val bgDeferred = CampusDeferredSyncStore(deferredStorage)
        // Background worker succeeds on mystu (clears deferred) and hits LOGIN_REJECTED on jw (trips breaker).
        bgDeferred.remove("mystu")
        bgDeferred.remove("jw")
        bgBreaker.recordFailure("jw", routeRevision = 2L, failureKind = CampusFailureKind.LOGIN_REJECTED, errorCode = "invalid_credentials")
        val beforeEpoch = NativeStore.currentStorageMutationEpoch()
        val afterEpoch = NativeStore.notifyExternalStorageMutation()
        assertEquals(beforeEpoch + 1L, afterEpoch)

        // Foreground reconciles from disk without losing background state.
        fgBreaker.reloadFromPersistence()
        fgDeferred.reloadFromPersistence()
        assertTrue("Foreground must observe background breaker trip", fgBreaker.isOpen("jw"))
        assertTrue("Foreground must observe background deferred clearing", fgDeferred.read().isEmpty())

        // Verify route property comparison catches network switches that occurred while backgrounded,
        // and resolveRouteTransition treats forceRealChange as a real change even when prevRevision == -1L.
        val beforeBg = CampusRouteSnapshot(revision = 1L, transport = CampusTransport.OFFLINE)
        val sameAfterBg = CampusRouteSnapshot(revision = 2L, transport = CampusTransport.OFFLINE)
        val switchedAfterBg = CampusRouteSnapshot(revision = 2L, transport = CampusTransport.WIFI, validated = true)
        assertTrue(NativeStore.sameRouteProperties(beforeBg, sameAfterBg))
        assertFalse(NativeStore.sameRouteProperties(beforeBg, switchedAfterBg))

        val changedWhileBg = !NativeStore.sameRouteProperties(beforeBg, switchedAfterBg)
        val bgResume = NativeStore.resolveRouteTransition(
            prevRevision = -1L,
            currentEnvironment = CampusEnvironment.OFFLINE,
            snap = switchedAfterBg,
            initial = !changedWhileBg,
            forceRealChange = changedWhileBg,
            inForeground = true,
        )
        assertTrue("Background switch must trigger real route change even after prevRevision reset", bgResume.isRealRouteChange)
        assertEquals("Environment must clear stale OFFLINE on background recovery", CampusEnvironment.UNKNOWN, bgResume.nextEnvironment)
        assertTrue("Foreground recovery catch-up must be scheduled", bgResume.shouldScheduleRecovery)

        // First cold-start initial snapshot without background change must NOT trigger recovery.
        val coldStart = NativeStore.resolveRouteTransition(
            prevRevision = -1L,
            currentEnvironment = CampusEnvironment.UNKNOWN,
            snap = switchedAfterBg,
            initial = true,
            forceRealChange = false,
            inForeground = true,
        )
        assertFalse(coldStart.isRealRouteChange)
        assertFalse(coldStart.shouldScheduleRecovery)
    }

    // =========================================================================
    // 2. lastSuccessAt Preservation & MAINTENANCE Short-Circuit
    // =========================================================================

    @Test
    fun upsertSourceStatusEntry_preservesLastSuccessAtAcrossFailuresAndUnblocksAutoSync() {
        val doc = JSONObject().put("boundSources", JSONArray().put("jw"))
        val tSuccess = 1_700_000_000.0
        val tFailure = tSuccess + 35 * 60.0 // 35 minutes later (stale > 30m)

        upsertSourceStatusEntry(
            doc = doc,
            source = "jw",
            state = "ok",
            code = 0,
            nowSec = tSuccess,
            reachability = SourceReachability.REACHABLE.name,
        )
        val afterOk = StatusSource.fromJson(doc.getJSONArray("sources").getJSONObject(0))
        assertEquals(tSuccess, afterOk.at!!, 0.001)
        assertEquals(tSuccess, afterOk.lastSuccessAt!!, 0.001)
        assertEquals(tSuccess, afterOk.lastCheckedAt!!, 0.001)

        // Transient off-campus failure must NOT overwrite lastSuccessAt / at!
        upsertSourceStatusEntry(
            doc = doc,
            source = "jw",
            state = "maintenance",
            code = 2,
            nowSec = tFailure,
            failureKind = CampusFailureKind.TIMEOUT.name,
            reachability = SourceReachability.UNREACHABLE.name,
        )
        val afterFail = StatusSource.fromJson(doc.getJSONArray("sources").getJSONObject(0))
        assertEquals("at must stay pinned to lastSuccessAt", tSuccess, afterFail.at!!, 0.001)
        assertEquals(tSuccess, afterFail.lastSuccessAt!!, 0.001)
        assertEquals(tFailure, afterFail.lastCheckedAt!!, 0.001)
        assertEquals(CampusFailureKind.TIMEOUT.name, afterFail.failureKind)
        assertEquals(SourceReachability.UNREACHABLE.name, afterFail.reachability)

        // Immediately 10s after the failure (e.g. user reconnected to campus Wi-Fi), source MUST
        // still be considered stale (35m10s since lastSuccessAt) and eligible for sync!
        val checkNowMs = ((tFailure + 10.0) * 1000.0).toLong()
        assertTrue(shouldAutoSyncLocalSources(doc, checkNowMs, deferredSources = emptySet()))
        assertTrue(sourceNeedsSyncByTimestamps(doc, "jw", checkNowMs, deferredSources = emptySet()))
    }

    @Test
    fun executeBreakerGuardedSourceSync_shortCircuitsMaintenanceWithoutDoubleHitOrRelogin() = runBlocking {
        val breaker = CampusAutoReloginBreaker(InMemoryJsonPersistence())
        var probeCalls = 0
        var loginCalls = 0
        var syncCalls = 0

        val outcome = executeBreakerGuardedSourceSync(
            source = "jw",
            host = LocalSchoolHttp.JW_HOST,
            route = wifiRoute(revision = 5L),
            routeGuard = {},
            breaker = breaker,
            fakeIpSuspected = false,
            knownProbeOutcome = SourceProbeOutcome(
                source = "jw",
                reachability = SourceReachability.MAINTENANCE,
                failureKind = CampusFailureKind.UNAVAILABLE,
                detail = "教务系统夜间维护中。",
                routeRevision = 5L,
            ),
            initialSession = JSONObject().put("cookies", JSONArray().put(JSONObject().put("name", "JSESSIONID"))),
            savedCredentials = "20240001" to "secret",
            probeSession = { _, _ ->
                probeCalls++
                SessionProbeStatus.MAINTENANCE
            },
            login = { _, _, _ ->
                loginCalls++
                JSONObject()
            },
            sync = { _, _ ->
                syncCalls++
                JSONObject() to "unexpected"
            },
            persistSession = {},
            onSynced = {},
            isExpiredError = { false },
        )

        assertFalse(outcome.synced)
        assertTrue(outcome.deferred)
        assertFalse(outcome.routeChanged)
        assertEquals("maintenance", outcome.recordedState)
        assertEquals(2, outcome.recordedCode)
        assertEquals(CampusFailureKind.UNAVAILABLE, outcome.failureKind)
        assertEquals(SourceReachability.MAINTENANCE, outcome.reachability)
        assertEquals("probeSession must run once", 1, probeCalls)
        assertEquals("Auto-relogin must NOT run on MAINTENANCE", 0, loginCalls)
        assertEquals("Full sync must NOT run on MAINTENANCE", 0, syncCalls)
        assertFalse("MAINTENANCE must NOT trip breaker open", breaker.isOpen("jw"))
    }

    @Test
    fun executeBreakerGuardedSourceSync_shortCircuitsOfflineAndPortalBeforeAnyNetworkCall() = runBlocking {
        val breaker = CampusAutoReloginBreaker(InMemoryJsonPersistence())
        var anyNetworkCall = 0

        val offlineOutcome = executeBreakerGuardedSourceSync(
            source = "mystu",
            host = LocalSchoolHttp.MYSTU_HOST,
            route = CampusRouteSnapshot(1L, CampusTransport.OFFLINE),
            routeGuard = {},
            breaker = breaker,
            fakeIpSuspected = false,
            knownProbeOutcome = null,
            initialSession = JSONObject(),
            savedCredentials = "20240001" to "secret",
            probeSession = { _, _ -> anyNetworkCall++; SessionProbeStatus.LIVE },
            login = { _, _, _ -> anyNetworkCall++; JSONObject() },
            sync = { _, _ -> anyNetworkCall++; JSONObject() to Unit },
            persistSession = {},
            onSynced = {},
            isExpiredError = { false },
        )
        assertEquals(CampusFailureKind.OFFLINE, offlineOutcome.failureKind)
        assertTrue(offlineOutcome.deferred)
        assertEquals(0, anyNetworkCall)

        val portalOutcome = executeBreakerGuardedSourceSync(
            source = "mystu",
            host = LocalSchoolHttp.MYSTU_HOST,
            route = CampusRouteSnapshot(2L, CampusTransport.WIFI, captivePortal = true),
            routeGuard = {},
            breaker = breaker,
            fakeIpSuspected = false,
            knownProbeOutcome = null,
            initialSession = JSONObject(),
            savedCredentials = "20240001" to "secret",
            probeSession = { _, _ -> anyNetworkCall++; SessionProbeStatus.LIVE },
            login = { _, _, _ -> anyNetworkCall++; JSONObject() },
            sync = { _, _ -> anyNetworkCall++; JSONObject() to Unit },
            persistSession = {},
            onSynced = {},
            isExpiredError = { false },
        )
        assertEquals(CampusFailureKind.CAPTIVE_PORTAL, portalOutcome.failureKind)
        assertTrue(portalOutcome.deferred)
        assertEquals(0, anyNetworkCall)
    }

    // =========================================================================
    // 3. Deferred Sources Persistence & Route-Recovery Clearing
    // =========================================================================

    @Test
    fun deferredSyncStore_persistsNormalizesAndClearsPerSource() {
        val storage = InMemoryJsonPersistence()
        val store = CampusDeferredSyncStore(storage)

        assertTrue(store.read().isEmpty())
        store.addAll(listOf("jw", "med_jw", "public", "manual"))
        assertEquals(setOf("jw", "med"), store.read())

        // Reload from persisted JSON.
        val reloaded = CampusDeferredSyncStore(storage)
        assertEquals(setOf("jw", "med"), reloaded.read())

        // Route recovery sync succeeds for jw -> clears jw while keeping med.
        reloaded.remove("jw")
        assertEquals(setOf("med"), reloaded.read())

        // Clearing final deferred source removes storage entry completely.
        reloaded.remove("med")
        assertTrue(reloaded.read().isEmpty())
        assertNull(storage.stored)
    }

    // =========================================================================
    // 4. CampusRouteChangedException Safe Discard
    // =========================================================================

    @Test
    fun executeBreakerGuardedSourceSync_discardsStaleResultOnRouteChangeWithoutTrippingBreaker() = runBlocking {
        val breaker = CampusAutoReloginBreaker(InMemoryJsonPersistence())
        var committed = false
        var persistedSession = false
        var currentRevision = 10L
        val guard: () -> Unit = {
            if (currentRevision != 10L) throw CampusRouteChangedException()
        }

        val outcome = executeBreakerGuardedSourceSync(
            source = "jw",
            host = LocalSchoolHttp.JW_HOST,
            route = wifiRoute(revision = 10L),
            routeGuard = guard,
            breaker = breaker,
            fakeIpSuspected = false,
            knownProbeOutcome = null,
            initialSession = JSONObject().put("cookies", JSONArray()),
            savedCredentials = "20240001" to "secret",
            probeSession = { _, _ -> SessionProbeStatus.LIVE },
            login = { _, _, _ -> JSONObject() },
            sync = { session, _ ->
                // Simulate OS default route changing mid-flight before commit!
                currentRevision = 11L
                session to "stale-payload"
            },
            persistSession = { persistedSession = true },
            onSynced = { committed = true },
            isExpiredError = { false },
        )

        assertFalse(outcome.synced)
        assertTrue(outcome.routeChanged)
        assertTrue(outcome.deferred)
        assertNull("Route change must NOT overwrite source status", outcome.recordedState)
        assertFalse("Stale payload must NOT commit", committed)
        assertFalse("Stale session must NOT persist", persistedSession)
        assertFalse("Route change must NOT trip breaker", breaker.isOpen("jw"))
        assertEquals(0, breaker.stateOf("jw").consecutiveFailures)
    }

    // =========================================================================
    // 5. CampusSyncScheduler Night-Window Helper
    // =========================================================================

    @Test
    fun scheduler_skipsJwDuringOvernightMaintenanceWindowOnly() {
        fun cstMillis(hour: Int, minute: Int): Long =
            ZonedDateTime.of(2026, 11, 24, hour, minute, 0, 0, AcademicClock.zone)
                .toInstant()
                .toEpochMilli()

        assertTrue(CampusSyncScheduler.isJwNightWindow(cstMillis(0, 0)))
        assertTrue(CampusSyncScheduler.isJwNightWindow(cstMillis(3, 15)))
        assertTrue(CampusSyncScheduler.isJwNightWindow(cstMillis(5, 59)))
        assertFalse(CampusSyncScheduler.isJwNightWindow(cstMillis(6, 0)))
        assertFalse(CampusSyncScheduler.isJwNightWindow(cstMillis(14, 30)))
        assertFalse(CampusSyncScheduler.isJwNightWindow(cstMillis(23, 59)))

        val deferred = setOf("jw", "mystu", "med_jw")
        assertEquals(
            setOf("mystu", "med"),
            CampusSyncScheduler.filterSourcesForBackgroundCatchUp(deferred, cstMillis(2, 0)),
        )
        assertEquals(
            setOf("jw", "mystu", "med"),
            CampusSyncScheduler.filterSourcesForBackgroundCatchUp(deferred, cstMillis(8, 30)),
        )
    }

    // =========================================================================
    // 6. NativeState Snapshot & Error Formatting Helpers
    // =========================================================================

    @Test
    fun campusNetworkSnapshotAndFormatLocalError_exposeClearCalmDiagnostics() {
        val snap = CampusNetworkSnapshot(
            environment = CampusEnvironment.OFF_CAMPUS_DIRECT,
            route = CampusRouteSnapshot(3L, CampusTransport.CELLULAR, validated = true),
            campusIntranetReachable = false,
            sources = mapOf(
                CampusProbeReport.SOURCE_MED_JW to SourceProbeOutcome(
                    source = CampusProbeReport.SOURCE_MED_JW,
                    reachability = SourceReachability.REACHABLE,
                ),
            ),
            deferredSources = setOf("jw"),
        )
        assertTrue(snap.isOffCampusDirect)
        assertFalse(snap.isCampusDirect)
        assertFalse(snap.isCaptivePortal)
        assertFalse(snap.isProxyInterfered)
        assertNotNull(snap.outcomeFor("med"))

        assertTrue(formatLocalError(CampusRouteChangedException()).contains("切换"))
        assertTrue(formatLocalError(LocalSchoolError("fake_ip_proxy", "raw")).contains("198.18"))
        assertTrue(formatLocalError(LocalSchoolError("captive_portal", "raw")).contains("上网认证"))
        assertTrue(formatLocalError(LocalSchoolError("offline", "raw")).contains("离线"))
        assertTrue(formatLocalError(LocalSchoolError("circuit_open", "raw")).contains("暂停"))

        // NativeApiError must preserve failureKind (including source_unavailable + FAKE_IP_PROXY).
        val wrappedFakeIp = NativeApiError(
            code = "source_unavailable",
            status = 0,
            detail = "raw",
            failureKind = CampusFailureKind.FAKE_IP_PROXY,
        )
        val wrappedMsg = formatLocalError(wrappedFakeIp)
        assertTrue("Expected direct-rule guidance for wrapped fake-IP error: $wrappedMsg", wrappedMsg.contains("DOMAIN-SUFFIX,stu.edu.cn,DIRECT"))

        val wrappedTls = NativeApiError(
            code = "med_unreachable",
            status = 0,
            detail = "raw",
            failureKind = CampusFailureKind.TLS,
        )
        assertTrue(formatLocalError(wrappedTls).contains("安全连接"))

        // Verify formatLocalError never tells users to disable proxy / VPN / custom DNS.
        val forbidden = listOf("关闭代理", "关闭 Clash", "关闭 VPN", "关闭自定义 DNS", "关闭私人 DNS", "暂停代理")
        val allFormatted = listOf(
            formatLocalError(LocalSchoolError("fake_ip_proxy", "raw")),
            formatLocalError(LocalSchoolError("dns_error", "raw")),
            formatLocalError(LocalSchoolError("tls_error", "raw")),
            formatLocalError(LocalSchoolError("network_error", "raw", failureKind = CampusFailureKind.FAKE_IP_PROXY)),
            formatLocalError(wrappedFakeIp),
            formatLocalError(wrappedTls),
        )
        for (text in allFormatted) {
            for (bad in forbidden) {
                assertFalse("formatLocalError leaked forbidden snippet '$bad': $text", text.contains(bad, ignoreCase = true))
            }
        }
    }

    // =========================================================================
    // 7. Manifest Isolation Across Main & All 5 Standalone Probe Variants
    // =========================================================================

    @Test
    fun manifests_declareLightweightJobServiceInMainAndStripBothInAllFiveProbes() {
        val srcRoot = resolveAppSrcRoot()
        val mainManifest = File(srcRoot, "main/AndroidManifest.xml")
        assertTrue("Missing main manifest at ${mainManifest.absolutePath}", mainManifest.isFile)
        val mainText = mainManifest.readText(Charsets.UTF_8)

        assertTrue(mainText.contains("android.permission.ACCESS_NETWORK_STATE"))
        assertTrue(mainText.contains(".nativeapp.CampusSyncJobService"))
        assertTrue(mainText.contains("android.permission.BIND_JOB_SERVICE"))
        assertTrue(mainText.contains("""android:allowBackup="false""""))
        assertTrue(mainText.contains("""android:usesCleartextTraffic="false""""))
        assertFalse("Must NOT add WAKE_LOCK", mainText.contains("android.permission.WAKE_LOCK"))
        assertFalse("Must NOT add RECEIVE_BOOT_COMPLETED", mainText.contains("android.permission.RECEIVE_BOOT_COMPLETED"))

        val mainDoc = parseXml(mainManifest)
        val services = mainDoc.getElementsByTagName("service")
        var foundJobService = false
        for (i in 0 until services.length) {
            val el = services.item(i) as org.w3c.dom.Element
            if (el.getAttribute("android:name") == ".nativeapp.CampusSyncJobService") {
                foundJobService = true
                assertEquals("false", el.getAttribute("android:exported"))
                assertEquals("android.permission.BIND_JOB_SERVICE", el.getAttribute("android:permission"))
            }
        }
        assertTrue("Main manifest must declare non-exported CampusSyncJobService", foundJobService)

        val probes = listOf("liveprobe", "huaweiprobe", "vivoprobe", "vivoidentity", "vivomap")
        for (probe in probes) {
            val manifest = File(srcRoot, "$probe/AndroidManifest.xml")
            assertTrue("Missing probe manifest: ${manifest.absolutePath}", manifest.isFile)
            val doc = parseXml(manifest)

            val perms = doc.getElementsByTagName("uses-permission")
            var stripsAccessNetwork = false
            for (i in 0 until perms.length) {
                val el = perms.item(i) as org.w3c.dom.Element
                if (el.getAttribute("android:name") == "android.permission.ACCESS_NETWORK_STATE" &&
                    el.getAttribute("tools:node") == "remove"
                ) {
                    stripsAccessNetwork = true
                }
            }
            assertTrue("$probe manifest must strip ACCESS_NETWORK_STATE with tools:node=\"remove\"", stripsAccessNetwork)

            val probeServices = doc.getElementsByTagName("service")
            var stripsJobService = false
            for (i in 0 until probeServices.length) {
                val el = probeServices.item(i) as org.w3c.dom.Element
                if (el.getAttribute("android:name") == ".nativeapp.CampusSyncJobService" &&
                    el.getAttribute("tools:node") == "remove"
                ) {
                    stripsJobService = true
                }
            }
            assertTrue("$probe manifest must strip CampusSyncJobService with tools:node=\"remove\"", stripsJobService)
        }
    }

    private fun resolveAppSrcRoot(): File {
        val candidates = listOf(
            File("src"),
            File("app/src"),
            File("web/android/app/src"),
        )
        return candidates.firstOrNull { File(it, "main/AndroidManifest.xml").isFile }
            ?: error("Could not locate Android app/src directory from ${File(".").absolutePath}")
    }

    private fun parseXml(file: File): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        return factory.newDocumentBuilder().parse(file)
    }
}

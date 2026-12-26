package com.stuassistant.app.nativeapp

import com.stuassistant.app.nativeapp.local.CampusEnvironment
import com.stuassistant.app.nativeapp.local.CampusFailureKind
import com.stuassistant.app.nativeapp.local.CampusProbeReport
import com.stuassistant.app.nativeapp.local.CampusRouteSnapshot
import com.stuassistant.app.nativeapp.local.CampusTransport
import com.stuassistant.app.nativeapp.local.SourceProbeOutcome
import com.stuassistant.app.nativeapp.local.SourceReachability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CampusNetworkUiFormatTest {

    private val forbiddenCopySnippets = listOf(
        "关闭 Clash",
        "关闭Clash",
        "关闭代理",
        "暂停代理",
        "关闭 VPN",
        "关闭VPN",
        "关闭私人 DNS",
        "关闭私人DNS",
        "关闭加密 DNS",
        "关闭加密DNS",
        "关闭自定义 DNS",
        "关闭自定义DNS",
        "停用代理",
        "关掉代理",
        "Exception",
        "okhttp",
        "java.",
        "javax.",
        "StackTrace",
    )

    private fun assertCalmChineseCopy(label: String, text: String) {
        assertTrue("$label should not be blank", text.isNotBlank())
        assertTrue(
            "$label should contain Chinese user guidance, got: $text",
            text.any { ch -> ch in '\u4E00'..'\u9FFF' },
        )
        for (bad in forbiddenCopySnippets) {
            assertFalse("$label leaked forbidden phrase '$bad': $text", text.contains(bad, ignoreCase = true))
        }
        for (kind in CampusFailureKind.entries) {
            if (kind.name.length >= 4) {
                assertFalse(
                    "$label leaked raw failure enum '${kind.name}': $text",
                    text.contains(kind.name),
                )
            }
        }
    }

    private fun healthySnapshot(
        environment: CampusEnvironment,
        transport: CampusTransport = CampusTransport.WIFI,
    ): CampusNetworkSnapshot {
        val sources = CampusProbeReport.let {
            mapOf(
                it.SOURCE_SSO to SourceProbeOutcome(it.SOURCE_SSO, SourceReachability.REACHABLE),
                it.SOURCE_JW to SourceProbeOutcome(it.SOURCE_JW, SourceReachability.REACHABLE),
                it.SOURCE_MYSTU to SourceProbeOutcome(it.SOURCE_MYSTU, SourceReachability.REACHABLE),
                it.SOURCE_MED_JW to SourceProbeOutcome(it.SOURCE_MED_JW, SourceReachability.REACHABLE),
            )
        }
        return CampusNetworkSnapshot(
            environment = environment,
            route = CampusRouteSnapshot(revision = 1L, transport = transport, validated = true),
            campusIntranetReachable = environment == CampusEnvironment.CAMPUS_DIRECT,
            sources = sources,
            checkedAtMs = 1_700_000_000_000L,
        )
    }

    @Test
    fun campusEnvironmentLabel_mapsEveryEnvironmentAndRouteFallbackCleanly() {
        val expected = mapOf(
            CampusEnvironment.CAMPUS_DIRECT to "校内直连",
            CampusEnvironment.OFF_CAMPUS_DIRECT to "校外国内直连",
            CampusEnvironment.CAMPUS_PRE_PORTAL to "校园网待认证",
            CampusEnvironment.PROXY_OR_VPN_INTERFERED to "代理/VPN 干扰",
            CampusEnvironment.OFFLINE to "离线缓存",
            CampusEnvironment.LIMITED_OR_UNREACHABLE to "学校暂不可达",
            CampusEnvironment.UNKNOWN to "待检测",
        )
        assertEquals(CampusEnvironment.entries.size, expected.size)
        for ((env, label) in expected) {
            val actual = campusEnvironmentLabel(CampusNetworkSnapshot(environment = env))
            assertEquals("Label mismatch for $env", label, actual)
            assertCalmChineseCopy("env:$env", actual)
        }

        // Route-derived fallbacks while environment is still UNKNOWN
        assertEquals(
            "离线缓存",
            campusEnvironmentLabel(
                CampusNetworkSnapshot(
                    environment = CampusEnvironment.UNKNOWN,
                    route = CampusRouteSnapshot(1L, CampusTransport.OFFLINE),
                ),
            ),
        )
        assertEquals(
            "校园网待认证",
            campusEnvironmentLabel(
                CampusNetworkSnapshot(
                    environment = CampusEnvironment.UNKNOWN,
                    route = CampusRouteSnapshot(1L, CampusTransport.WIFI, captivePortal = true),
                ),
            ),
        )
        assertEquals(
            "代理/VPN 干扰",
            campusEnvironmentLabel(
                CampusNetworkSnapshot(
                    environment = CampusEnvironment.UNKNOWN,
                    fakeIpSuspected = true,
                ),
            ),
        )
    }

    @Test
    fun campusFailureHint_coversEveryFailureKindCalmlyWithoutRawLeaksOrDisableAdvice() {
        val contexts = listOf(
            CampusNetworkSnapshot(),
            healthySnapshot(CampusEnvironment.OFF_CAMPUS_DIRECT, CampusTransport.CELLULAR),
            CampusNetworkSnapshot(
                environment = CampusEnvironment.PROXY_OR_VPN_INTERFERED,
                route = CampusRouteSnapshot(2L, CampusTransport.VPN),
                fakeIpSuspected = true,
            ),
            CampusNetworkSnapshot(
                environment = CampusEnvironment.LIMITED_OR_UNREACHABLE,
                route = CampusRouteSnapshot(3L, CampusTransport.WIFI, privateDnsActive = true),
            ),
            CampusNetworkSnapshot(
                environment = CampusEnvironment.OFFLINE,
                route = CampusRouteSnapshot(4L, CampusTransport.OFFLINE),
            ),
            CampusNetworkSnapshot(
                environment = CampusEnvironment.CAMPUS_PRE_PORTAL,
                route = CampusRouteSnapshot(5L, CampusTransport.WIFI, captivePortal = true),
            ),
        )

        assertEquals("", campusFailureHint(CampusFailureKind.NONE.name, CampusNetworkSnapshot()))

        for (kind in CampusFailureKind.entries) {
            if (kind == CampusFailureKind.NONE) continue
            for (ctx in contexts) {
                val hint = campusFailureHint(kind.name, ctx)
                assertCalmChineseCopy("failureKind:${kind.name}/${ctx.environment}", hint)
            }
        }

        // Proxy fake-IP hint recommends split-tunnel direct rule rather than turning off proxy
        val proxyHint = campusFailureHint(
            CampusFailureKind.FAKE_IP_PROXY.name,
            CampusNetworkSnapshot(environment = CampusEnvironment.PROXY_OR_VPN_INTERFERED, fakeIpSuspected = true),
        )
        assertTrue("Expected direct rule guidance in: $proxyHint", proxyHint.contains("直连"))

        // Raw exception strings and blank codes never leak
        for (raw in listOf("", "   ", "java.net.SocketTimeoutException: timed out", "UNKNOWN_INTERNAL_CODE")) {
            val fallback = campusFailureHint(raw, CampusNetworkSnapshot())
            assertCalmChineseCopy("raw:$raw", fallback)
            assertFalse("Raw input leaked: $fallback", fallback.contains("SocketTimeoutException"))
            assertFalse("Raw code leaked: $fallback", fallback.contains("UNKNOWN_INTERNAL_CODE"))
        }
    }

    @Test
    fun shouldShowBindPreflightCard_zeroNoiseWhenHealthyAndShownOnEveryAbnormalCondition() {
        val allSources = listOf("campus", "sso", "jw", "mystu", "med", "med_jw")

        // Initial unprobed UNKNOWN state -> zero premature clutter
        val initial = CampusNetworkSnapshot()
        for (src in allSources) {
            assertFalse("Initial UNKNOWN should not show preflight for $src", shouldShowBindPreflightCard(initial, src))
        }

        // Healthy CAMPUS_DIRECT and OFF_CAMPUS_DIRECT -> zero clutter
        for (healthyEnv in listOf(CampusEnvironment.CAMPUS_DIRECT, CampusEnvironment.OFF_CAMPUS_DIRECT)) {
            val snap = healthySnapshot(healthyEnv)
            for (src in allSources) {
                assertFalse("Healthy $healthyEnv should not show preflight for $src", shouldShowBindPreflightCard(snap, src))
            }
        }

        // Abnormal environments -> always show preflight
        val abnormalEnvs = listOf(
            CampusEnvironment.OFFLINE,
            CampusEnvironment.CAMPUS_PRE_PORTAL,
            CampusEnvironment.PROXY_OR_VPN_INTERFERED,
            CampusEnvironment.LIMITED_OR_UNREACHABLE,
        )
        for (env in abnormalEnvs) {
            val snap = CampusNetworkSnapshot(environment = env)
            for (src in allSources) {
                assertTrue("Abnormal $env must show preflight for $src", shouldShowBindPreflightCard(snap, src))
            }
        }

        // Per-source UNREACHABLE / MAINTENANCE isolation
        val medOutage = healthySnapshot(CampusEnvironment.OFF_CAMPUS_DIRECT).copy(
            sources = mapOf(
                CampusProbeReport.SOURCE_SSO to SourceProbeOutcome(CampusProbeReport.SOURCE_SSO, SourceReachability.REACHABLE),
                CampusProbeReport.SOURCE_JW to SourceProbeOutcome(CampusProbeReport.SOURCE_JW, SourceReachability.REACHABLE),
                CampusProbeReport.SOURCE_MYSTU to SourceProbeOutcome(CampusProbeReport.SOURCE_MYSTU, SourceReachability.REACHABLE),
                CampusProbeReport.SOURCE_MED_JW to SourceProbeOutcome(
                    CampusProbeReport.SOURCE_MED_JW,
                    SourceReachability.UNREACHABLE,
                    CampusFailureKind.TIMEOUT,
                ),
            ),
        )
        assertTrue(shouldShowBindPreflightCard(medOutage, "med_jw"))
        assertTrue(shouldShowBindPreflightCard(medOutage, "med"))
        assertFalse(shouldShowBindPreflightCard(medOutage, "campus"))
        assertFalse(shouldShowBindPreflightCard(medOutage, "jw"))

        val jwMaintenance = healthySnapshot(CampusEnvironment.CAMPUS_DIRECT).copy(
            sources = mapOf(
                CampusProbeReport.SOURCE_SSO to SourceProbeOutcome(CampusProbeReport.SOURCE_SSO, SourceReachability.REACHABLE),
                CampusProbeReport.SOURCE_JW to SourceProbeOutcome(
                    CampusProbeReport.SOURCE_JW,
                    SourceReachability.MAINTENANCE,
                    CampusFailureKind.UNAVAILABLE,
                ),
                CampusProbeReport.SOURCE_MYSTU to SourceProbeOutcome(CampusProbeReport.SOURCE_MYSTU, SourceReachability.REACHABLE),
                CampusProbeReport.SOURCE_MED_JW to SourceProbeOutcome(CampusProbeReport.SOURCE_MED_JW, SourceReachability.REACHABLE),
            ),
        )
        assertTrue(shouldShowBindPreflightCard(jwMaintenance, "jw"))
        assertTrue(shouldShowBindPreflightCard(jwMaintenance, "campus"))
        assertFalse(shouldShowBindPreflightCard(jwMaintenance, "med_jw"))
    }

    @Test
    fun campusIntranetHintLabel_coversEveryCampusEnvironmentCalmly() {
        assertEquals(
            "校内直连可用",
            campusIntranetHintText(CampusNetworkSnapshot(environment = CampusEnvironment.CAMPUS_DIRECT)),
        )
        assertEquals(
            "校外模式 · 建议经学校 WebVPN 访问",
            campusIntranetHintText(CampusNetworkSnapshot(environment = CampusEnvironment.OFF_CAMPUS_DIRECT)),
        )
        assertEquals(
            "校园网未认证",
            campusIntranetHintText(CampusNetworkSnapshot(environment = CampusEnvironment.CAMPUS_PRE_PORTAL)),
        )
        assertEquals(
            "正在检测校园网连接…",
            campusIntranetHintText(CampusNetworkSnapshot(environment = CampusEnvironment.UNKNOWN, probing = true)),
        )

        for (env in CampusEnvironment.entries) {
            val text = campusIntranetHintText(CampusNetworkSnapshot(environment = env))
            assertCalmChineseCopy("intranetHint:$env", text)
        }
    }

    @Test
    fun preflightActionsAndCopy_offerDirectRuleAndWebVpnAppropriately() {
        assertEquals("DOMAIN-SUFFIX,stu.edu.cn,DIRECT", NativeStore.DIRECT_PROXY_RULE)
        assertEquals("https://webvpn.stu.edu.cn/", NativeStore.WEBVPN_URL)

        val healthyWifi = healthySnapshot(CampusEnvironment.CAMPUS_DIRECT, CampusTransport.WIFI)
        assertFalse(shouldOfferDirectProxyRule(healthyWifi))
        assertFalse(shouldOfferWebVpn(healthyWifi))

        val offCampus = healthySnapshot(CampusEnvironment.OFF_CAMPUS_DIRECT, CampusTransport.CELLULAR)
        assertFalse(shouldOfferDirectProxyRule(offCampus))
        assertTrue(shouldOfferWebVpn(offCampus))

        val proxySnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.PROXY_OR_VPN_INTERFERED,
            route = CampusRouteSnapshot(2L, CampusTransport.VPN),
            fakeIpSuspected = true,
        )
        assertTrue(shouldOfferDirectProxyRule(proxySnap))

        val offlineSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.OFFLINE,
            route = CampusRouteSnapshot(3L, CampusTransport.OFFLINE),
        )
        assertFalse(shouldOfferWebVpn(offlineSnap))

        val portalSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.CAMPUS_PRE_PORTAL,
            route = CampusRouteSnapshot(4L, CampusTransport.WIFI, captivePortal = true),
        )
        assertFalse(shouldOfferWebVpn(portalSnap))

        for (env in CampusEnvironment.entries) {
            val snap = CampusNetworkSnapshot(environment = env)
            assertCalmChineseCopy("headline:$env", campusPreflightHeadline(snap, "campus"))
            assertCalmChineseCopy("body:$env", campusPreflightBody(snap, "campus"))
            assertCalmChineseCopy("medBody:$env", campusPreflightBody(snap, "med_jw"))
            assertCalmChineseCopy("diagSummary:$env", campusDiagEnvironmentSummary(snap))
        }
    }

    @Test
    fun diagHelpersAndCalmCachedStatus_preserveLastSuccessAndKeepNoiseZeroWhenHealthy() {
        assertNull(campusDeferredCatchUpSummary(emptySet()))
        assertEquals("有 2 个源将在网络恢复后静默补拉", campusDeferredCatchUpSummary(setOf("jw", "mystu")))

        val nowMs = 1_760_000_000_000L
        val lastSuccessSec = (nowMs - 10 * 60_000L) / 1000.0
        val maintStatus = StatusSource(
            source = "jw",
            state = "maintenance",
            code = 2,
            at = lastSuccessSec,
            lastSuccessAt = lastSuccessSec,
            lastCheckedAt = nowMs / 1000.0,
            failureKind = CampusFailureKind.UNAVAILABLE.name,
            reachability = SourceReachability.MAINTENANCE.name,
        )
        val shortStatus = campusSourceShortStatus(maintStatus, CampusNetworkSnapshot())
        assertFalse("Must not fall back to generic alarmist string", shortStatus == "学校系统暂不可达")
        val detail = campusSourceStatusDetail(maintStatus, CampusNetworkSnapshot(), nowMs = nowMs)
        assertNotNull(detail)
        assertTrue("Expected lastSuccessAt preserved in detail: $detail", detail!!.contains("上次成功：10 分钟前"))
        assertCalmChineseCopy("sourceDetail", detail)

        // Calm cached strip stays hidden when healthy
        assertNull(campusCalmCachedHint(healthySnapshot(CampusEnvironment.CAMPUS_DIRECT), nowMs - 600_000L, nowMs))
        assertNull(campusCalmCachedHint(healthySnapshot(CampusEnvironment.OFF_CAMPUS_DIRECT), nowMs - 600_000L, nowMs))

        // Calm cached strip shows lastSuccessAt for OFFLINE / CAPTIVE_PORTAL / PROXY_OR_VPN_INTERFERED
        for (env in listOf(
            CampusEnvironment.OFFLINE,
            CampusEnvironment.CAMPUS_PRE_PORTAL,
            CampusEnvironment.PROXY_OR_VPN_INTERFERED,
        )) {
            val hint = campusCalmCachedHint(
                CampusNetworkSnapshot(environment = env),
                lastSuccessMs = nowMs - 15 * 60_000L,
                nowMs = nowMs,
            )
            assertNotNull("Expected calm cached hint for $env", hint)
            assertTrue("Expected last sync time in hint for $env: $hint", hint!!.contains("15 分钟前"))
            if (env == CampusEnvironment.PROXY_OR_VPN_INTERFERED) {
                assertTrue("Expected exact navigation path in proxy cached hint: $hint", hint.contains("我的 → 课表与账号"))
            }
            assertCalmChineseCopy("calmCached:$env", hint)
        }

        // Direct environments with Clash fake-IP working must NEVER contradict as isProxyInterfered
        for (directEnv in listOf(CampusEnvironment.CAMPUS_DIRECT, CampusEnvironment.OFF_CAMPUS_DIRECT)) {
            val directFakeIp = healthySnapshot(directEnv, CampusTransport.VPN).copy(fakeIpSuspected = true)
            assertFalse("Healthy $directEnv must not set isProxyInterfered", directFakeIp.isProxyInterfered)
            assertFalse("Healthy $directEnv must not show preflight banner", shouldShowBindPreflightCard(directFakeIp, "campus"))
            assertNull("Healthy $directEnv must not show calm cached strip", campusCalmCachedHint(directFakeIp, nowMs - 600_000L, nowMs))
            val liveState = NativeState(
                mode = "live",
                boundSources = setOf("jw"),
                sources = listOf(StatusSource("jw", "ok", at = nowMs / 1000.0 - 300).toJson()),
                campusNetwork = directFakeIp,
            )
            assertEquals("5 分钟前同步", academicCalmModeLabel(liveState, nowMs = nowMs))
        }

        // Academic mode label uses lastSuccessAt cleanly under offline cached mode
        val cachedState = NativeState(
            mode = "cached",
            boundSources = setOf("jw"),
            sources = listOf(StatusSource("jw", "ok", at = nowMs / 1000.0 - 300).toJson()),
            campusNetwork = CampusNetworkSnapshot(environment = CampusEnvironment.OFFLINE),
        )
        assertEquals("离线 · 5 分钟前", academicCalmModeLabel(cachedState, nowMs = nowMs))

        // Breaker hint sanitizes raw technical text
        val sanitized = campusBreakerHint("java.lang.IllegalStateException: boom")
        assertCalmChineseCopy("breakerSanitized", sanitized)
    }

    @Test
    fun noticesAdvanceIndependentlyOfOldImportsAndRemovedAccounts() {
        val now = AcademicClock.parseTime("2026-12-26T21:10:00+08:00")!!
        val yesterday = now - 86_400_000L
        val manual = StatusSource("manual", "ok", at = yesterday / 1000.0).toJson()
        val removed = StatusSource("med", "ok", at = now / 1000.0).toJson()
        for (bound in listOf(emptySet(), setOf("manual"))) {
            val state = NativeState(mode = "live", boundSources = bound,
                syncedAt = yesterday, sources = listOf(manual, removed))
            assertNull(campusLastSuccessMs(state))
            assertEquals("刷新通知", academicCalmModeLabel(state, now))
            val refreshed = state.copy(sources = state.sources + StatusSource("public", "ok", at = now / 1000.0).toJson())
            assertEquals("通知 · 刚刚", academicCalmModeLabel(refreshed, now))
            assertEquals("通知 · 1 分钟前", academicCalmModeLabel(refreshed, now + 60_000L))
            assertNull(campusLastSuccessMs(refreshed))
        }
    }

    @Test
    fun schoolFailureCannotBeClearedByPublicSuccessOrAccountBinding() {
        val now = AcademicClock.parseTime("2026-12-26T21:10:00+08:00")!!
        val yesterday = now - 86_400_000L
        for (source in listOf("jw", "mystu", "med")) {
            val public = StatusSource("public", "ok", at = now / 1000.0).toJson()
            val state = NativeState(mode = "live", boundSources = setOf(source, "manual"),
                syncedAt = now, sources = listOf(public, StatusSource("manual", "ok", at = now / 1000.0).toJson()))
            assertEquals("待同步", academicCalmModeLabel(state, now))
            val doc = org.json.JSONObject()
            upsertSourceStatusEntry(doc, source, "ok", 0, yesterday / 1000.0)
            fun read() = state.copy(sources = state.sources + doc.getJSONArray("sources").getJSONObject(0))
            assertEquals("23 小时前同步", academicCalmModeLabel(read(), now - 1))
            assertEquals("昨天同步", academicCalmModeLabel(read(), now))
            for ((status, expected) in listOf("failed" to "同步失败", "need_login" to "需重新登录", "maintenance" to "系统维护中")) {
                val kind = if (status == "maintenance") CampusFailureKind.UNAVAILABLE.name else ""
                upsertSourceStatusEntry(doc, source, status, 1, now / 1000.0, failureKind = kind)
                assertEquals(expected, academicCalmModeLabel(read(), now))
                assertEquals(yesterday, campusLastSuccessMs(read()))
            }
            upsertSourceStatusEntry(doc, source, "ok", 0, now / 1000.0)
            assertEquals("刚刚同步", academicCalmModeLabel(read(), now))
            assertEquals("1 分钟前同步", academicCalmModeLabel(read(), now + 60_000L))
        }
    }

    @Test
    fun mixedSuccessAndDeferredSourcesRemainVisible() {
        val now = 1_760_000_000_000L
        val jw = StatusSource("jw", "ok", at = now / 1000.0).toJson()
        val failed = StatusSource("mystu", "failed", code = 1).toJson()
        val mixed = NativeState(mode = "live", boundSources = setOf("jw", "mystu"), sources = listOf(jw, failed))
        assertEquals("部分未同步", academicCalmModeLabel(mixed, now))
        val deferred = mixed.copy(boundSources = setOf("jw"), campusNetwork = CampusNetworkSnapshot(deferredSources = setOf("jw")))
        assertEquals("待同步", academicCalmModeLabel(deferred, now))
        assertEquals("同步中…", academicCalmModeLabel(deferred.copy(syncing = true), now))
        assertEquals("刚刚同步", academicCalmModeLabel(mixed.copy(boundSources = setOf("jw")), now))
    }

    @Test
    fun diagSubtitleAndAutoProbeStayHonestAcrossRouteChanges() {
        val nowMs = 1_760_000_000_000L

        val offlineSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.OFFLINE,
            route = CampusRouteSnapshot(revision = 2L, transport = CampusTransport.OFFLINE),
            checkedAtMs = 0L,
        )
        assertEquals("无网络连接 · 使用本地缓存", campusDiagSubtitle(offlineSnap, nowMs = nowMs))
        assertFalse(shouldAutoProbeOnScreen(offlineSnap))

        val recoveredUnprobed = CampusNetworkSnapshot(
            environment = CampusEnvironment.UNKNOWN,
            route = CampusRouteSnapshot(revision = 3L, transport = CampusTransport.WIFI),
            checkedAtMs = 0L,
        )
        assertEquals("Wi-Fi · 随时检测学校连通性", campusDiagSubtitle(recoveredUnprobed, nowMs = nowMs))
        assertTrue(shouldAutoProbeOnScreen(recoveredUnprobed))

        val probingSnap = recoveredUnprobed.copy(probing = true)
        assertEquals("正在匿名检测学校入口…", campusDiagSubtitle(probingSnap, nowMs = nowMs))
        assertFalse(shouldAutoProbeOnScreen(probingSnap))

        val probedSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.OFF_CAMPUS_DIRECT,
            route = CampusRouteSnapshot(revision = 3L, transport = CampusTransport.WIFI),
            checkedAtMs = nowMs - 120_000L,
        )
        assertEquals("2 分钟前检测 · Wi-Fi", campusDiagSubtitle(probedSnap, nowMs = nowMs))
        assertFalse(shouldAutoProbeOnScreen(probedSnap))

        val portalSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.CAMPUS_PRE_PORTAL,
            route = CampusRouteSnapshot(revision = 4L, transport = CampusTransport.WIFI, captivePortal = true),
            checkedAtMs = 0L,
        )
        assertEquals("Wi-Fi · 校园网待认证", campusDiagSubtitle(portalSnap, nowMs = nowMs))
        assertFalse(shouldAutoProbeOnScreen(portalSnap))

        val blockedSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.UNKNOWN,
            route = CampusRouteSnapshot(revision = 5L, transport = CampusTransport.WIFI, blocked = true),
            checkedAtMs = 0L,
        )
        assertFalse("Blocked route must not auto-probe", shouldAutoProbeOnScreen(blockedSnap))

        val uninitializedPlaceholder = CampusNetworkSnapshot(
            environment = CampusEnvironment.UNKNOWN,
            route = CampusRouteSnapshot(revision = 0L, transport = CampusTransport.OTHER),
            checkedAtMs = 0L,
        )
        assertFalse(
            "Uninitialized rev=0 placeholder must wait for initial route capture",
            shouldAutoProbeOnScreen(uninitializedPlaceholder),
        )

        val fallbackOtherSnap = CampusNetworkSnapshot(
            environment = CampusEnvironment.UNKNOWN,
            route = CampusRouteSnapshot(revision = 1L, transport = CampusTransport.OTHER),
            checkedAtMs = 0L,
        )
        assertTrue("Captured fallback OTHER route may still auto-probe when unprobed", shouldAutoProbeOnScreen(fallbackOtherSnap))
    }
}

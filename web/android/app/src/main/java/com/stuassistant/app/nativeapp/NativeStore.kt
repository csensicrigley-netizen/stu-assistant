package com.stuassistant.app.nativeapp

import android.content.Context
import android.util.Base64
import com.stuassistant.app.BuildConfig
import com.stuassistant.app.nativeapp.local.AndroidCampusRouteObserver
import com.stuassistant.app.nativeapp.local.CampusEnvironment
import com.stuassistant.app.nativeapp.local.CampusFailureKind
import com.stuassistant.app.nativeapp.local.CampusNetworkProbe
import com.stuassistant.app.nativeapp.local.CampusNetworkTransport
import com.stuassistant.app.nativeapp.local.CampusProbeReport
import com.stuassistant.app.nativeapp.local.CampusRouteChangedException
import com.stuassistant.app.nativeapp.local.CampusRouteObserver
import com.stuassistant.app.nativeapp.local.CampusRouteSnapshot
import com.stuassistant.app.nativeapp.local.CampusTransport
import com.stuassistant.app.nativeapp.local.LocalJwClient
import com.stuassistant.app.nativeapp.local.LocalMedJwClient
import com.stuassistant.app.nativeapp.local.LocalMyStuClient
import com.stuassistant.app.nativeapp.local.LocalSchoolError
import com.stuassistant.app.nativeapp.local.LocalSchoolHttp
import com.stuassistant.app.nativeapp.local.LocalTimetableImporter
import com.stuassistant.app.nativeapp.local.MedCaptcha
import com.stuassistant.app.nativeapp.local.SchoolChallengeHandler
import com.stuassistant.app.nativeapp.local.SessionProbeStatus
import com.stuassistant.app.nativeapp.local.SourceProbeOutcome
import com.stuassistant.app.nativeapp.local.SourceReachability
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Result returned to UI after direct-to-school local binding. */
data class LocalCampusBindResult(
    val bound: List<String>,
    val errors: Map<String, NativeApiError>,
)

/**
 * Serialize item edits and their acknowledgements in tap order, even across suspensions.
 * Start in the callback context so withContext(io) really dispatches the first write.
 * Starting an IO coroutine UNDISPATCHED on the UI thread can otherwise run IO inline.
 */
internal class ItemEditQueue(
    private val scope: CoroutineScope,
    private val callbacks: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val order = Mutex()

    fun submit(onFinished: (Exception?) -> Unit, write: suspend () -> Unit) {
        scope.launch(callbacks) {
            order.withLock {
                val failure = try {
                    withContext(io) { write() }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error
                }
                onFinished(failure)
            }
        }
    }
}

/**
 * Pure-local store:
 * - All personal credentials, sessions, timetables, tasks, exams, grades, plans and calendar items
 *   are stored exclusively in Android Keystore AES-256-GCM encrypted local storage.
 * - Direct-to-school sync runs inside this device (`LocalJwClient`, `LocalMyStuClient`, `LocalMedJwClient`).
 * - Public server (`stu.oyishi.asia`) is accessed ONLY via `NativeApi`'s hard public allowlist
 *   (notices, bus, charging, announcements, version check, and user-initiated PII-free `today` export).
 */
class NativeStore internal constructor(
    context: Context,
    private val configuredServerForTests: String? = null,
    private val allowServerChangesForTests: Boolean = false,
    private val legacyServerForTests: String? = null,
    private val jwClient: LocalJwClient = LocalJwClient(),
    private val myStuClient: LocalMyStuClient = LocalMyStuClient(),
    private val medJwClient: LocalMedJwClient = LocalMedJwClient(),
    private val routeObserverForTests: CampusRouteObserver? = null,
    private val networkProbe: CampusNetworkProbe = CampusNetworkProbe(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val autoStartInitRefresh: Boolean = true,
    private val scheduleBackgroundCatchUp: (Context, Set<String>) -> Unit = { ctx, deferred ->
        CampusSyncScheduler.scheduleIfDeferred(ctx, deferred)
    },
    private val isBackgroundWorker: Boolean = false,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("stu.native.settings.v1", Context.MODE_PRIVATE)
    // Both synthetic documents share one origin even if only one is edited.
    // A relaunch after midnight must not move deadlines or duplicate appointments.
    private val previewAnchorDate by lazy {
        val key = "preview.fixture.origin"
        prefs.getString(key, null)?.takeIf { AcademicClock.parseTime(it) != null }
            ?: AcademicClock.moment(clockMs()).date.also { prefs.edit().putString(key, it).apply() }
    }
    private val secure = NativeSecureStorage(app)
    private val reloginBreaker = CampusAutoReloginBreaker(
        persistence = guardedPersistence(CampusAutoReloginBreaker.STORAGE_KEY),
        clockMs = clockMs,
    )
    private val deferredStore = CampusDeferredSyncStore(
        persistence = guardedPersistence(CampusDeferredSyncStore.STORAGE_KEY),
    )
    private val api = NativeApi()
    private val lock = Any()
    private val routeLock = Any()
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val planMutex = Mutex()
    private val itemEdits = ItemEditQueue(jobs)
    @Volatile
    private var generation = 0L
    @Volatile
    private var closed = false
    @Volatile
    private var inForeground = false
    private var countedForeground = false
    private var routeStartJob: Job? = null
    private var routeObserver: CampusRouteObserver? = null
    private var routeCollectJob: Job? = null
    private var routeRecoveryJob: Job? = null
    private var activeAutoSyncJob: Job? = null
    private var probeJob: Deferred<CampusProbeReport?>? = null
    private var probeJobRevision: Long = -1L
    private var lastObservedRouteRevision: Long = -1L
    private var observedObserverRevision: Long = -1L
    private var lastBackgroundedRoute: CampusRouteSnapshot? = null
    private var lastRealRouteChangeAtMs: Long = 0L
    private var observedStorageEpoch: Long = storageMutationEpoch.get()
    private val lastFailureCheckedRevision = hashMapOf<String, Long>()
    private var raw = JSONObject()
    private val mutableState = MutableStateFlow(initialState())
    val state: StateFlow<NativeState> = mutableState.asStateFlow()
    val updater: NativeAppUpdater = NativeAppUpdater(
        context = app,
        fetchVersionMeta = { path -> request(path, auth = false) },
        serverProvider = { state.value.server },
    )

    init {
        if (autoStartInitRefresh && !state.value.preview && state.value.server.isNotBlank()) {
            jobs.launch { runCatching { refresh("read") } }
        }
    }

    // -------------------------------------------------------------------------
    // Campus Network Route Monitoring, Probing & Opportunistic Catch-Up
    // -------------------------------------------------------------------------

    /** Starts observing OS default network transitions while the UI is in the foreground. */
    fun startRouteMonitoring() {
        if (BuildConfig.LOCAL_PREVIEW) return
        backgroundCatchUpJob.getAndSet(null)?.cancel()
        synchronized(routeLock) {
            if (closed) return
            inForeground = true
            if (!countedForeground) {
                countedForeground = true
                activeForegroundCount.incrementAndGet()
            }
            routeStartJob?.cancel()
            routeStartJob = null
            if (state.value.preview) return
            routeStartJob = jobs.launch(Dispatchers.IO) {
                startRouteMonitoringSync()
            }
        }
    }

    private fun startRouteMonitoringSync() {
        if (closed || !inForeground || state.value.preview) return
        // Cancel any in-flight background catch-up immediately so it cannot race with foreground I/O,
        // then reconcile any disk writes made while the app was backgrounded.
        backgroundCatchUpJob.getAndSet(null)?.cancel()
        CampusSyncScheduler.cancel(app)
        jobs.launch { runCatching { awaitBackgroundCatchUpAndReload() } }

        val existing = synchronized(routeLock) {
            if (closed || !inForeground || state.value.preview) return
            routeObserver ?: routeObserverForTests
        }
        val observer: CampusRouteObserver = if (existing != null) {
            existing
        } else {
            // Construct outside routeLock so ConnectivityManager Binder IPC never stalls Main.
            val created = AndroidCampusRouteObserver(app, jobs)
            val adopted = synchronized(routeLock) {
                if (closed || !inForeground || state.value.preview) {
                    null
                } else {
                    routeObserver ?: created.also { routeObserver = it }
                }
            }
            if (adopted !== created) {
                runCatching { created.close() }
            }
            adopted ?: return
        }

        val prevBackgroundRoute = synchronized(routeLock) {
            if (closed || !inForeground || state.value.preview) return
            lastBackgroundedRoute.also { lastBackgroundedRoute = null }
        }

        val initialSnap = runCatching { observer.capture() }.getOrNull()
        if (initialSnap != null) {
            val sameOnResume = prevBackgroundRoute != null &&
                prevBackgroundRoute.revision > 0L &&
                sameRouteProperties(prevBackgroundRoute, initialSnap)
            val changedWhileBackgrounded = prevBackgroundRoute != null &&
                !sameRouteProperties(prevBackgroundRoute, initialSnap)
            handleRouteChanged(
                snap = initialSnap,
                initial = !changedWhileBackgrounded && synchronized(routeLock) { lastObservedRouteRevision < 0L },
                forceRealChange = changedWhileBackgrounded,
                preserveRouteOnNoOpResume = sameOnResume,
            )
        }
        synchronized(routeLock) {
            if (closed || !inForeground || state.value.preview) return
            if (routeObserver !== observer && routeObserverForTests !== observer) return
            routeCollectJob?.cancel()
            routeCollectJob = jobs.launch {
                observer.changes.collect { snap ->
                    handleRouteChanged(snap, initial = false)
                }
            }
        }
    }

    /** Stops foreground route observation and cancels pending route-recovery debounces. */
    fun stopRouteMonitoring() {
        val toClose: CampusRouteObserver? = synchronized(routeLock) {
            inForeground = false
            if (countedForeground) {
                countedForeground = false
                activeForegroundCount.decrementAndGet()
            }
            lastBackgroundedRoute = state.value.campusNetwork.route
            routeStartJob?.cancel()
            routeStartJob = null
            routeRecoveryJob?.cancel()
            routeRecoveryJob = null
            routeCollectJob?.cancel()
            routeCollectJob = null
            activeAutoSyncJob?.cancel()
            activeAutoSyncJob = null
            if (routeObserverForTests == null) {
                routeObserver.also { routeObserver = null }
            } else {
                null
            }
        }
        if (toClose != null) {
            cleanupScope.launch { runCatching { toClose.close() } }
        }
    }

    /**
     * Schedules a single lightweight `JobScheduler` catch-up if any local source is deferred,
     * or cancels any pending job when everything is already up-to-date.
     */
    fun onAppBackgrounded() {
        if (BuildConfig.LOCAL_PREVIEW || closed) return
        val previewSnapshot = state.value.preview
        jobs.launch(Dispatchers.IO) {
            if (closed || inForeground) return@launch
            val deferred = if (previewSnapshot || state.value.preview) emptySet() else deferredStore.read()
            if (closed || inForeground) return@launch
            scheduleBackgroundCatchUp(app, deferred)
        }
    }

    /** Remaining settle debounce window after a live route switch (0ms on an already-settled route). */
    internal fun routeSettleRemainingMs(): Long {
        val changedAt = synchronized(routeLock) { lastRealRouteChangeAtMs }
        if (changedAt <= 0L) return 0L
        val elapsed = clockMs() - changedAt
        return (CAMPUS_UI_AUTO_PROBE_SETTLE_MS - elapsed).coerceAtLeast(0L)
    }

    /** Runs an anonymous HTTPS campus/source reachability check and updates `state.campusNetwork`. */
    fun checkCampusConnection(force: Boolean = true) {
        launchCampusProbe(force = force)
    }

    private fun launchCampusProbe(
        force: Boolean,
        targets: Set<String> = CampusNetworkProbe.ALL_SOURCES,
        expectedRevision: Long? = null,
    ): Deferred<CampusProbeReport?>? {
        if (BuildConfig.LOCAL_PREVIEW) return null
        val launched: Deferred<CampusProbeReport?> = synchronized(routeLock) {
            if (closed || state.value.preview) return null
            val currentRev = expectedRevision
                ?: state.value.campusNetwork.route.revision.takeIf { it > 0L }
                ?: lastObservedRouteRevision
            val existing = probeJob
            if (!force && existing != null && existing.isActive &&
                (probeJobRevision == currentRev || probeJobRevision < 0L)
            ) {
                return existing
            }
            existing?.cancel()
            var currentJob: Deferred<CampusProbeReport?>? = null
            currentJob = jobs.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                var owner: NativeSession? = null
                var setProbing = false
                try {
                    owner = session()
                    runCampusProbeOwned(
                        owner = owner,
                        force = force,
                        targets = targets,
                        fromJob = currentJob,
                        onProbingStarted = { setProbing = true },
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: CampusRouteChangedException) {
                    // A newer route callback will supersede this probe.
                    null
                } catch (_: Exception) {
                    // Best-effort diagnostic; never crash or blast global error.
                    null
                } finally {
                    val isStillCurrent = synchronized(routeLock) {
                        if (probeJob === currentJob) {
                            probeJob = null
                            probeJobRevision = -1L
                            true
                        } else {
                            false
                        }
                    }
                    if (isStillCurrent && setProbing && owner != null) {
                        update(owner) { current ->
                            if (current.campusNetwork.probing) {
                                current.copy(campusNetwork = current.campusNetwork.copy(probing = false))
                            } else {
                                current
                            }
                        }
                    }
                }
            }
            probeJob = currentJob
            probeJobRevision = currentRev
            currentJob
        }
        launched.start()
        return launched
    }

    /**
     * Cancels any in-flight background catch-up, waits for the process-wide background mutex,
     * and reloads in-memory `raw`, `reloginBreaker`, and `deferredStore` if background catch-up
     * touched encrypted storage while this store was alive.
     */
    internal suspend fun awaitBackgroundCatchUpAndReload() {
        if (isBackgroundWorker) return
        backgroundCatchUpJob.getAndSet(null)?.cancel()
        backgroundSyncLock.withLock {
            synchronized(lock) {
                reconcileFromDiskLockedIfNeeded()
            }
        }
    }

    private fun copyRawLocked(): JSONObject {
        reconcileFromDiskLockedIfNeeded()
        return copy(raw)
    }

    private fun reconcileFromDiskLockedIfNeeded() {
        val latestEpoch = storageMutationEpoch.get()
        if (latestEpoch == observedStorageEpoch || closed || state.value.preview) return
        observedStorageEpoch = latestEpoch
        reloginBreaker.reloadFromPersistence()
        deferredStore.reloadFromPersistence()
        val freshRaw = runCatching { secure.readCache(LOCAL_DATA_SCOPE) }.getOrNull()
        if (freshRaw != null) {
            raw = freshRaw
        }
        val nextBase = state.value.copy(
            campusNetwork = state.value.campusNetwork.copy(
                deferredSources = deferredStore.read(),
                breakerOpenReasons = reloginBreaker.openReasons(),
            ),
        )
        mutableState.value = withLocalCredentials(present(nextBase, raw))
    }

    private suspend fun runCampusProbeOwned(
        owner: NativeSession,
        force: Boolean,
        targets: Set<String> = CampusNetworkProbe.ALL_SOURCES,
        fromJob: Job? = null,
        onProbingStarted: () -> Unit = {},
    ): CampusProbeReport? {
        val existingObserver = synchronized(routeLock) { routeObserver ?: routeObserverForTests }
        val ephemeralObserver = if (existingObserver == null) AndroidCampusRouteObserver(app, jobs) else null
        val observer = existingObserver ?: ephemeralObserver!!
        return try {
            val route = observer.capture()
            val isCurrent = synchronized(routeLock) {
                if (fromJob != null && probeJob !== fromJob) {
                    false
                } else {
                    if (fromJob != null && probeJob === fromJob) {
                        probeJobRevision = route.revision
                    }
                    true
                }
            }
            if (!isCurrent) return null
            // Avoid 1-frame probing flash when route short-circuits immediately (offline/blocked/portal).
            if (route.isUsableForProbe) {
                onProbingStarted()
                update(owner) { current ->
                    val stillCurrent = synchronized(routeLock) { fromJob == null || probeJob === fromJob }
                    if (!stillCurrent || current.campusNetwork.probing) {
                        current
                    } else {
                        current.copy(campusNetwork = current.campusNetwork.copy(probing = true))
                    }
                }
            }
            val report = networkProbe.probe(
                route = route,
                force = force,
                targets = targets,
                routeGuard = observer.guardFor(route.revision),
            )
            applyProbeReport(owner, report, fromJob = fromJob)
            report
        } finally {
            runCatching { ephemeralObserver?.close() }
        }
    }

    private fun applyProbeReport(
        owner: NativeSession,
        report: CampusProbeReport,
        fromJob: Job? = null,
    ) {
        update(owner) { current ->
            val (activeProbe, lastObsRev) = synchronized(routeLock) {
                probeJob to lastObservedRouteRevision
            }
            if (fromJob != null && activeProbe !== fromJob) {
                return@update current
            }
            val newerProbeActive = activeProbe != null && activeProbe.isActive && activeProbe !== fromJob
            val nextNet = applyProbeReportToSnapshot(
                current = current.campusNetwork,
                report = report,
                lastObservedRouteRevision = lastObsRev,
                newerProbeActive = newerProbeActive,
                deferredSources = deferredStore.read(),
                breakerOpenReasons = reloginBreaker.openReasons(),
            )
            if (nextNet === current.campusNetwork) {
                current
            } else {
                synchronized(routeLock) {
                    if (report.route.revision > lastObservedRouteRevision) {
                        lastObservedRouteRevision = report.route.revision
                    }
                }
                current.copy(campusNetwork = nextNet)
            }
        }
    }

    private fun prepareRouteForStateReset(): Pair<CampusRouteObserver, CampusRouteSnapshot?>? {
        val foreground = synchronized(routeLock) { !closed && inForeground }
        if (!foreground) return null
        backgroundCatchUpJob.getAndSet(null)?.cancel()
        CampusSyncScheduler.cancel(app)
        val existing = synchronized(routeLock) {
            if (closed || !inForeground) return null
            routeObserver ?: routeObserverForTests
        }
        val observer: CampusRouteObserver = if (existing != null) {
            existing
        } else {
            val created = AndroidCampusRouteObserver(app, jobs)
            val adopted = synchronized(routeLock) {
                if (closed || !inForeground) {
                    null
                } else {
                    routeObserver ?: created.also { routeObserver = it }
                }
            }
            if (adopted !== created) {
                runCatching { created.close() }
            }
            adopted ?: return null
        }
        val liveSnap = runCatching { observer.capture() }.getOrNull()
        return observer to liveSnap
    }

    private fun applyResetRouteLocked(
        baseState: NativeState,
        prepared: Pair<CampusRouteObserver, CampusRouteSnapshot?>?,
    ): NativeState {
        synchronized(routeLock) {
            lastObservedRouteRevision = -1L
            observedObserverRevision = -1L
            lastBackgroundedRoute = null
            lastRealRouteChangeAtMs = 0L
        }
        if (prepared == null) return baseState
        val (observer, liveSnap) = prepared
        val nextState = if (liveSnap != null) {
            val transition = synchronized(routeLock) {
                observedObserverRevision = liveSnap.revision
                lastObservedRouteRevision = liveSnap.revision
                resolveRouteTransition(
                    prevRevision = -1L,
                    currentEnvironment = baseState.campusNetwork.environment,
                    snap = liveSnap,
                    initial = true,
                    forceRealChange = false,
                    inForeground = inForeground,
                )
            }
            baseState.copy(
                campusNetwork = baseState.campusNetwork.copy(
                    environment = transition.nextEnvironment,
                    route = liveSnap,
                    deferredSources = deferredStore.read(),
                    breakerOpenReasons = reloginBreaker.openReasons(),
                ),
            )
        } else {
            baseState
        }
        synchronized(routeLock) {
            if (!closed && inForeground && (routeObserver === observer || routeObserverForTests === observer)) {
                routeCollectJob?.cancel()
                routeCollectJob = jobs.launch {
                    observer.changes.collect { snap ->
                        handleRouteChanged(snap, initial = false)
                    }
                }
            }
        }
        return nextState
    }

    private fun handleRouteChanged(
        snap: CampusRouteSnapshot,
        initial: Boolean,
        forceRealChange: Boolean = false,
        preserveRouteOnNoOpResume: Boolean = false,
    ) {
        val shouldScheduleRecovery: Boolean
        val isRealRouteChange: Boolean
        synchronized(lock) {
            if (closed || state.value.preview) return
            var skipNoOpResume = false
            var keepInflightProbe = false
            val transition: RouteTransitionDecision
            synchronized(routeLock) {
                if (snap.revision <= observedObserverRevision) return
                observedObserverRevision = snap.revision
                val currentRoute = state.value.campusNetwork.route
                if (preserveRouteOnNoOpResume && currentRoute.revision > 0L) {
                    skipNoOpResume = true
                    transition = RouteTransitionDecision(
                        isRealRouteChange = false,
                        nextEnvironment = state.value.campusNetwork.environment,
                        shouldScheduleRecovery = false,
                    )
                } else {
                    val prevRev = lastObservedRouteRevision
                    lastObservedRouteRevision = snap.revision
                    transition = resolveRouteTransition(
                        prevRevision = prevRev,
                        currentEnvironment = state.value.campusNetwork.environment,
                        snap = snap,
                        initial = initial,
                        forceRealChange = forceRealChange,
                        inForeground = inForeground,
                    )
                    if (transition.isRealRouteChange) {
                        lastRealRouteChangeAtMs = clockMs()
                        if (probeJob != null && probeJob?.isActive == true && probeJobRevision == snap.revision) {
                            keepInflightProbe = true
                        } else {
                            probeJob?.cancel()
                            probeJob = null
                            probeJobRevision = -1L
                        }
                        routeRecoveryJob?.cancel()
                        routeRecoveryJob = null
                        activeAutoSyncJob?.cancel()
                        activeAutoSyncJob = null
                    }
                }
            }
            if (skipNoOpResume) return
            isRealRouteChange = transition.isRealRouteChange

            if (isRealRouteChange) {
                networkProbe.clearCooldowns()
                lastFailureCheckedRevision.clear()
            }

            val currentNet = state.value.campusNetwork
            mutableState.value = state.value.copy(
                campusNetwork = currentNet.copy(
                    environment = transition.nextEnvironment,
                    route = snap,
                    fakeIpSuspected = if (isRealRouteChange) false else currentNet.fakeIpSuspected,
                    campusIntranetReachable = if (isRealRouteChange) null else currentNet.campusIntranetReachable,
                    sources = if (isRealRouteChange) emptyMap() else currentNet.sources,
                    checkedAtMs = if (isRealRouteChange) 0L else currentNet.checkedAtMs,
                    probing = if (isRealRouteChange && !keepInflightProbe) false else currentNet.probing,
                    deferredSources = deferredStore.read(),
                    breakerOpenReasons = reloginBreaker.openReasons(),
                ),
            )
            shouldScheduleRecovery = transition.shouldScheduleRecovery
        }

        if (isRealRouteChange) {
            jobs.launch(Dispatchers.IO) {
                LocalSchoolHttp.onRouteRevisionChanged(snap.revision)
            }
        }

        if (shouldScheduleRecovery) {
            val expectedRevision = snap.revision
            synchronized(routeLock) {
                if (closed || !inForeground || lastObservedRouteRevision != expectedRevision) return
                routeRecoveryJob?.cancel()
                routeRecoveryJob = jobs.launch {
                    delay(ROUTE_RECOVERY_DEBOUNCE_MS)
                    runRouteRecoveryCatchUp(expectedRevision)
                }
            }
        }
    }

    private suspend fun runRouteRecoveryCatchUp(expectedRevision: Long) {
        val owner = try {
            session()
        } catch (_: NativeApiError) {
            return
        }
        val observer = synchronized(routeLock) {
            if (closed || !inForeground || state.value.preview) return
            routeObserver ?: routeObserverForTests
        } ?: return

        val liveRoute = runCatching { observer.capture() }.getOrNull() ?: return
        if (liveRoute.revision != expectedRevision || !liveRoute.isUsableForProbe) return

        val deferred = deferredStore.read()
        val hasBoundLocal = synchronized(lock) {
            stringSet(raw.optJSONArray("boundSources")).any { it in CampusDeferredSyncStore.SYNCABLE_SOURCES }
        }
        if (deferred.isEmpty() && !hasBoundLocal) return

        val existingNet = state.value.campusNetwork
        var environment: CampusEnvironment? = if (
            existingNet.route.revision == expectedRevision &&
            existingNet.checkedAtMs > 0L &&
            existingNet.environment in setOf(
                CampusEnvironment.CAMPUS_DIRECT,
                CampusEnvironment.OFF_CAMPUS_DIRECT,
            )
        ) {
            existingNet.environment
        } else {
            null
        }

        if (environment == null) {
            val inflightProbe = synchronized(routeLock) {
                probeJob?.takeIf { it.isActive && probeJobRevision == expectedRevision }
            }
            if (inflightProbe != null) {
                val inflightReport = try {
                    inflightProbe.await()
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    null
                } catch (_: Exception) {
                    null
                }
                if (inflightReport != null &&
                    inflightReport.route.revision == expectedRevision &&
                    inflightReport.environment in setOf(
                        CampusEnvironment.CAMPUS_DIRECT,
                        CampusEnvironment.OFF_CAMPUS_DIRECT,
                    )
                ) {
                    environment = inflightReport.environment
                }
            }
        }

        if (environment == null) {
            val recheckedRoute = runCatching { observer.capture() }.getOrNull() ?: return
            if (recheckedRoute.revision != expectedRevision || !recheckedRoute.isUsableForProbe) return
            // Share through launchCampusProbe so UI sees probing=true and manual taps deduplicate.
            val recoveryProbe = launchCampusProbe(
                force = true,
                targets = CampusNetworkProbe.ALL_SOURCES,
                expectedRevision = expectedRevision,
            ) ?: return
            val report = try {
                recoveryProbe.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                return
            } catch (_: Exception) {
                return
            } ?: return
            if (report.route.revision != expectedRevision) return
            environment = report.environment
        }

        if (environment in setOf(
                CampusEnvironment.OFFLINE,
                CampusEnvironment.CAMPUS_PRE_PORTAL,
                CampusEnvironment.PROXY_OR_VPN_INTERFERED,
                CampusEnvironment.LIMITED_OR_UNREACHABLE,
            )
        ) {
            return
        }

        val currentDeferred = deferredStore.read()
        if (currentDeferred.isEmpty() && !shouldSyncLocalSources()) return

        val syncJob = jobs.launch {
            try {
                refreshOwned(owner, how = "auto", expectedRouteRevision = expectedRevision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Route recovery stays calm and silent.
            }
        }
        synchronized(routeLock) {
            if (closed || lastObservedRouteRevision != expectedRevision) {
                syncJob.cancel()
            } else {
                activeAutoSyncJob = syncJob
            }
        }
    }

    private fun currentRouteAndGuard(expectedRevision: Long? = null): Pair<CampusRouteSnapshot, (() -> Unit)?> {
        val (observer, obsRev) = synchronized(routeLock) {
            (routeObserver ?: routeObserverForTests) to observedObserverRevision
        }
        if (observer != null) {
            val snap = runCatching { observer.capture() }.getOrElse { state.value.campusNetwork.route }
            val preservedRoute = state.value.campusNetwork.route
            val effectiveSnap = if (expectedRevision == null &&
                snap.revision == obsRev &&
                preservedRoute.revision > 0L &&
                sameRouteProperties(preservedRoute, snap)
            ) {
                snap.copy(revision = preservedRoute.revision)
            } else {
                snap
            }
            val pinnedRevision = expectedRevision ?: snap.revision
            return effectiveSnap to observer.guardFor(pinnedRevision)
        }
        val fallback = state.value.campusNetwork.route
        return fallback to null
    }

    private fun syncCampusMetadataToState(owner: NativeSession) {
        update(owner) { current ->
            current.copy(
                campusNetwork = current.campusNetwork.copy(
                    deferredSources = deferredStore.read(),
                    breakerOpenReasons = reloginBreaker.openReasons(),
                ),
            )
        }
    }

    internal fun deferredSources(): Set<String> = deferredStore.read()

    /** Public-only server request. Hard-blocked for any authenticated or non-public route. */
    suspend fun request(
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        auth: Boolean = false,
    ): JSONObject {
        if (auth) throw NativeApiError("blocked_non_public_route", 403, "纯本地模式禁止向服务器发送认证请求")
        return requestPublic(session(), path, method, body)
    }

    /** Generate a 5-minute single-use export code for `today` from a strictly PII-free local timetable snapshot. */
    suspend fun exportTodayTimetable(semester: String? = null): NativeTodayExportTicket = withContext(Dispatchers.IO) {
        requireOnlineBuild()
        val owner = session()
        val current = state.value
        if (current.preview || current.sample) {
            throw NativeApiError("no_timetable", 404, "当前还没有可导出的课表，请先同步或手动导入课表。")
        }
        val activeSource = current.activeTimetableSource ?: "manual"
        val campus = when (activeSource) {
            "jw" -> "main"
            "med" -> "med"
            "manual" -> when (current.manualSchool?.lowercase(Locale.ROOT)) {
                "med" -> "med"
                "main" -> "main"
                else -> "manual"
            }
            else -> current.timetable?.optString("campus").orEmpty().ifBlank { "manual" }
        }
        val sanitized = sanitizeTimetableForTodayExport(
            raw = current.timetable,
            campus = campus,
            semesterOverride = semester,
        ) ?: throw NativeApiError("no_timetable", 404, "当前还没有可导出的课表，请先同步或手动导入课表。")

        val response = requestPublic(owner, "/v1/public/export/today", "POST", sanitized)
        val code = response.optString("code").trim()
        val deepLink = response.optString("deep_link").trim()
        if (code.isBlank() || !isAllowedTodayDeepLink(deepLink)) {
            throw invalidResponse("导出响应缺少有效的导入码或跳转链接")
        }
        NativeTodayExportTicket(
            code = code,
            expiresIn = response.optInt("expires_in", 300),
            deepLink = deepLink,
            semester = response.optString("semester").trim(),
            campus = response.optString("campus").trim(),
            courseCount = response.optInt("course_count", 0),
        )
    }

    // -------------------------------------------------------------------------
    // Local Calendar Items (100% on-device encrypted, no login required)
    // -------------------------------------------------------------------------

    // Keep the disk key stable, but invalidate even already-dispatched edits on a
    // data reset. Every write validates this token under the same lock as the save.
    private fun calendarToken(): String = "$LOCAL_CALENDAR_KEY@$generation"

    private fun calendarKey(expectedAccount: String? = null): String {
        if (state.value.preview) throw NativeApiError("preview", 0, "体验模式不能保存真实事项")
        if (closed || (expectedAccount != null && expectedAccount != calendarToken())) {
            throw NativeApiError("account_changed", 0, "状态已切换，请重新打开")
        }
        return LOCAL_CALENDAR_KEY
    }

    // Viewing sample data should never require a keystore write. Use a fresh copy of
    // the same fixture for each read until the first real edit persists the document.
    // A saved empty list is a deliberate edit and should never get reseeded.
    private val previewCalendar by lazy {
        LocalPreviewData.calendar(previewAnchorDate).toString()
    }
    private fun calendarDocument(key: String): JSONObject? {
        val document = secure.readCache(key)
        if (document != null || !BuildConfig.LOCAL_PREVIEW) return document
        return JSONObject(previewCalendar)
    }

    suspend fun calendarItems(): List<JSONObject> = withContext(Dispatchers.IO) {
        synchronized(lock) { academicObjects(calendarDocument(calendarKey())?.optJSONArray("items")).map(::copy) }
    }

    /** One encrypted atomic batch; stable batch IDs prevent double-confirm duplicates. */
    suspend fun saveCalendar(batchId: String, drafts: List<JSONObject>, expectedAccount: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = calendarKey(expectedAccount)
            val document = calendarDocument(key) ?: JSONObject().put("items", JSONArray())
            val items = academicObjects(document.optJSONArray("items"))
            if (items.any { it.optString("batch") == batchId }) return@synchronized
            require(drafts.isNotEmpty() && drafts.size <= 8)
            val added = drafts.map { draft ->
                require(draft.optString("title").isNotBlank())
                JSONObject().put("id", UUID.randomUUID().toString()).put("batch", batchId)
                    .put("draft", copy(draft)).put("done", false).put("created_at", System.currentTimeMillis())
            }
            secure.writeCache(key, document.put("items", JSONArray(items + added)))
            mutableState.value = state.value.copy(
                calendarRevision = state.value.calendarRevision + 1,
                calendarLastBatch = batchId,
                calendarFocusDate = CalendarDrafts.date(drafts.first()),
            )
        }
    }

    fun calendarAccount(): String = synchronized(lock) {
        calendarKey()
        calendarToken()
    }

    internal fun queueCalendarWrite(onFinished: (Exception?) -> Unit, write: suspend (String) -> Unit) {
        val account = calendarToken()
        itemEdits.submit(onFinished) { write(account) }
    }

    private fun checkEditGeneration(expected: Long) {
        if (closed || generation != expected) throw NativeApiError("account_changed", 0, "状态已切换，请重新打开")
    }

    suspend fun toggleCalendar(id: String, expectedAccount: String) =
        updateCalendarDone(id, expectedAccount) { !it }

    internal suspend fun setCalendarDone(id: String, done: Boolean, expectedAccount: String) =
        updateCalendarDone(id, expectedAccount) { done }

    private suspend fun updateCalendarDone(id: String, expectedAccount: String, change: (Boolean) -> Boolean) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = calendarKey(expectedAccount)
            val document = calendarDocument(key) ?: return@synchronized
            val record = academicObjects(document.optJSONArray("items"))
                .firstOrNull { it.optString("id") == id } ?: return@synchronized
            val old = record.optBoolean("done")
            val next = change(old)
            if (old == next) return@synchronized
            record.put("done", next)
            secure.writeCache(key, document)
            mutableState.value = state.value.copy(calendarRevision = state.value.calendarRevision + 1)
        }
    }

    suspend fun removeCalendar(id: String, expectedAccount: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = calendarKey(expectedAccount)
            val document = calendarDocument(key) ?: return@synchronized
            if (!removeCalendarRecordFromDocument(document, id)) return@synchronized
            secure.writeCache(key, document)
            mutableState.value = state.value.copy(calendarRevision = state.value.calendarRevision + 1)
        }
    }

    suspend fun updateCalendarDraft(id: String, draft: JSONObject, expectedAccount: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = calendarKey(expectedAccount)
            require(id.isNotBlank() && draft.optString("title").isNotBlank())
            val document = calendarDocument(key) ?: return@synchronized
            val items = academicObjects(document.optJSONArray("items"))
            var updated = false
            val next = items.map { row ->
                if (row.optString("id") == id) {
                    updated = true
                    copy(row).put("draft", copy(draft))
                } else row
            }
            if (!updated) return@synchronized
            secure.writeCache(key, document.put("items", JSONArray(next)))
            mutableState.value = state.value.copy(calendarRevision = state.value.calendarRevision + 1)
        }
    }

    suspend fun upsertCalendarRecord(record: JSONObject, index: Int? = null, expectedAccount: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = calendarKey(expectedAccount)
            val id = record.optString("id")
            require(id.isNotBlank() && (record.optJSONObject("draft")?.optString("title")?.isNotBlank() == true))
            val document = calendarDocument(key) ?: JSONObject().put("items", JSONArray())
            val items = academicObjects(document.optJSONArray("items")).toMutableList()
            val existingIdx = items.indexOfFirst { it.optString("id") == id }
            val clean = copy(record)
            if (existingIdx >= 0) {
                items[existingIdx] = clean
            } else if (index != null) {
                items.add(index.coerceIn(0, items.size), clean)
            } else {
                items.add(clean)
            }
            secure.writeCache(key, document.put("items", JSONArray(items)))
            val focus = clean.optJSONObject("draft")?.let(CalendarDrafts::date) ?: state.value.calendarFocusDate
            mutableState.value = state.value.copy(
                calendarRevision = state.value.calendarRevision + 1,
                calendarFocusDate = focus,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Local Plans CRUD (100% on-device encrypted, replaces /v1/plan)
    // -------------------------------------------------------------------------

    suspend fun loadPlans(start: String? = null, end: String? = null): List<JSONObject> = withContext(Dispatchers.IO) {
        planMutex.withLock {
            synchronized(lock) {
                if (state.value.preview) return@synchronized emptyList()
                reconcileFromDiskLockedIfNeeded()
                val all = rows(raw, "plans")
                val summary = computeLocalPlanSummary(all)
                if (!BuildConfig.LOCAL_PREVIEW && raw.optJSONObject("planSummary")?.toString() != summary.toString()) {
                    val next = copyRawLocked().put("planSummary", summary)
                    commit(session(), next)
                }
                all.filter { row ->
                    val date = row.optString("date")
                    (start == null || date >= start) && (end == null || date <= end)
                }.map(::copy)
            }
        }
    }

    suspend fun createPlan(fields: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        planMutex.withLock {
            if (state.value.preview) throw NativeApiError("preview_read_only", 0, "体验模式不能保存个人计划")
            val title = fields.optString("title").trim()
            val date = fields.optString("date").trim()
            if (title.isBlank() || date.isBlank()) {
                throw NativeApiError("invalid_input", 400, "请填写计划标题和日期")
            }
            synchronized(lock) {
                val owner = session()
                reconcileFromDiskLockedIfNeeded()
                val existing = rows(raw, "plans")
                val nextSort = (existing.filter { it.optString("date") == date }
                    .maxOfOrNull { it.optInt("sort", 0) } ?: -1) + 1
                val row = normalizeLocalPlanRow(fields, defaultSort = nextSort)
                val updated = existing + row
                val next = copyRawLocked()
                    .put("plans", JSONArray(updated))
                    .put("planSummary", computeLocalPlanSummary(updated))
                commit(owner, next, error = null)
                copy(row)
            }
        }
    }

    suspend fun updatePlan(id: String, fields: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        planMutex.withLock {
            if (state.value.preview) throw NativeApiError("preview_read_only", 0, "体验模式不能保存个人计划")
            if (id.isBlank()) throw NativeApiError("invalid_input", 400, "计划标识无效")
            synchronized(lock) {
                val owner = session()
                reconcileFromDiskLockedIfNeeded()
                val existing = rows(raw, "plans")
                var updatedRow: JSONObject? = null
                val nextRows = existing.map { row ->
                    if (row.optString("id") == id) {
                        val merged = copy(row)
                        for (key in PLAN_MUTABLE_KEYS) {
                            if (fields.has(key)) merged.put(key, fields.get(key))
                        }
                        if (merged.optString("title").trim().isBlank()) {
                            throw NativeApiError("invalid_input", 400, "计划标题不能为空")
                        }
                        merged.put("updated_at", System.currentTimeMillis())
                        updatedRow = merged
                        merged
                    } else row
                }
                val result = updatedRow ?: throw NativeApiError("plan_not_found", 404, "这条计划已经不在了")
                val next = copyRawLocked()
                    .put("plans", JSONArray(nextRows))
                    .put("planSummary", computeLocalPlanSummary(nextRows))
                commit(owner, next, error = null)
                copy(result)
            }
        }
    }

    suspend fun togglePlan(id: String, done: Boolean) = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        planMutex.withLock {
            if (state.value.preview) throw NativeApiError("preview_read_only", 0, "体验模式不能保存个人计划")
            synchronized(lock) {
                val owner = session()
                reconcileFromDiskLockedIfNeeded()
                val existing = rows(raw, "plans")
                var found = false
                val nextRows = existing.map { row ->
                    if (row.optString("id") == id) {
                        found = true
                        copy(row).put("done", done).put("updated_at", System.currentTimeMillis())
                    } else row
                }
                if (!found) throw NativeApiError("plan_not_found", 404, "这条计划已经不在了")
                val next = copyRawLocked()
                    .put("plans", JSONArray(nextRows))
                    .put("planSummary", computeLocalPlanSummary(nextRows))
                commit(owner, next, error = null)
            }
        }
    }

    suspend fun removePlan(id: String) = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        planMutex.withLock {
            if (state.value.preview) throw NativeApiError("preview_read_only", 0, "体验模式不能保存个人计划")
            synchronized(lock) {
                val owner = session()
                reconcileFromDiskLockedIfNeeded()
                val existing = rows(raw, "plans")
                val nextRows = existing.filterNot { it.optString("id") == id }
                val next = copyRawLocked()
                    .put("plans", JSONArray(nextRows))
                    .put("planSummary", computeLocalPlanSummary(nextRows))
                commit(owner, next, error = null)
            }
        }
    }

    suspend fun reorderPlans(date: String, ids: List<String>) = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        planMutex.withLock {
            if (state.value.preview) throw NativeApiError("preview_read_only", 0, "体验模式不能保存个人计划")
            synchronized(lock) {
                val owner = session()
                reconcileFromDiskLockedIfNeeded()
                val order = ids.withIndex().associate { it.value to it.index }
                val nextRows = rows(raw, "plans").map { row ->
                    if (row.optString("date") == date && row.optString("id") in order) {
                        copy(row).put("sort", order.getValue(row.optString("id")))
                            .put("updated_at", System.currentTimeMillis())
                    } else row
                }
                val next = copyRawLocked()
                    .put("plans", JSONArray(nextRows))
                    .put("planSummary", computeLocalPlanSummary(nextRows))
                commit(owner, next, error = null)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Direct-to-School Local Campus Binding & Sync (JW + MySTU)
    // -------------------------------------------------------------------------

    suspend fun bindCampusLocal(
        studentId: String,
        password: String,
        remember: Boolean,
        services: List<String> = listOf("jw", "mystu"),
        onChallenge: SchoolChallengeHandler? = null,
    ): LocalCampusBindResult = withContext(Dispatchers.IO) {
        requireOnlineBuild()
        val cleanId = studentId.trim()
        if (cleanId.length < 3 || password.isEmpty()) {
            throw NativeApiError("invalid_authentication_input", 400, "请填写校园账号和学校统一认证密码。")
        }
        val targetServices = services.filter { it in setOf("jw", "mystu") }.distinct()
            .ifEmpty { listOf("jw", "mystu") }

        if (state.value.preview) exitPreview()
        awaitBackgroundCatchUpAndReload()
        refreshMutex.withLock {
            val owner = session()

            val boundNow = mutableListOf<String>()
            val errors = linkedMapOf<String, NativeApiError>()
            val (initialRoute, initialGuard) = currentRouteAndGuard()
            var activeRoute = initialRoute
            var activeGuard = initialGuard
            val dynamicGuard: () -> Unit = { activeGuard?.invoke() }
            val guardedChallenge = onChallenge?.let { delegate ->
                SchoolChallengeHandler { challenge ->
                    val answer = delegate.onChallenge(challenge)
                    if (answer != null) {
                        val (resumedRoute, resumedGuard) = currentRouteAndGuard()
                        if (sameRouteProperties(activeRoute, resumedRoute)) {
                            activeRoute = resumedRoute
                            activeGuard = resumedGuard
                        }
                    }
                    answer
                }
            }

            if ("jw" in targetServices) {
                try {
                    val loginRes = jwClient.login(cleanId, password, routeGuard = dynamicGuard, challengeHandler = guardedChallenge)
                    reloginBreaker.resetOnManualLogin("jw")
                    deferredStore.remove("jw")
                    updateCookieSession("jw", loginRes.sessionJson)
                    boundNow += "jw"
                    runCatching {
                        val sync = jwClient.syncAll(loginRes.sessionJson, routeGuard = dynamicGuard)
                        updateCookieSession("jw", sync.updatedSessionJson)
                        applyJwSyncResult(owner, sync)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (err is CampusRouteChangedException) {
                            deferredStore.add("jw")
                        } else {
                            val kind = resolveCampusFailureKind(err, LocalSchoolHttp.JW_HOST)
                            val st = stateFromError(err)
                            recordSourceStatus(owner, "jw", st, codeFromError(err), failureKind = kind.name, reachability = reachabilityForFailure(kind, st).name)
                            if (st == "maintenance") deferredStore.add("jw")
                        }
                    }
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    errors["jw"] = toApiError(err)
                }
            }

            if ("mystu" in targetServices) {
                try {
                    val loginRes = myStuClient.login(cleanId, password, routeGuard = dynamicGuard, challengeHandler = guardedChallenge)
                    reloginBreaker.resetOnManualLogin("mystu")
                    deferredStore.remove("mystu")
                    updateCookieSession("mystu", loginRes.sessionJson)
                    boundNow += "mystu"
                    runCatching {
                        val sync = myStuClient.fetchTasksAndCourses(loginRes.sessionJson, routeGuard = dynamicGuard)
                        updateCookieSession("mystu", sync.updatedSessionJson)
                        applyMyStuSyncResult(owner, sync)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (err is CampusRouteChangedException) {
                            deferredStore.add("mystu")
                        } else {
                            val kind = resolveCampusFailureKind(err, LocalSchoolHttp.MYSTU_HOST)
                            val st = stateFromError(err)
                            recordSourceStatus(owner, "mystu", st, codeFromError(err), failureKind = kind.name, reachability = reachabilityForFailure(kind, st).name)
                            if (st == "maintenance") deferredStore.add("mystu")
                        }
                    }
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    errors["mystu"] = toApiError(err)
                }
            }

            if (boundNow.isEmpty()) {
                val first = errors.values.firstOrNull() ?: NativeApiError("login_failed", 401, "未能连接学校系统，请检查学号和密码。")
                throw first
            }

            rememberSchool(cleanId, password, remember)
            synchronized(lock) {
                ensureCurrent(owner)
                val next = copyRawLocked()
                val boundSet = (stringSet(next.optJSONArray("boundSources")) + boundNow).toMutableSet()
                next.put("boundSources", JSONArray(boundSet.toList()))
                next.put("onboarded", true)
                // Binding can succeed even if the initial data pull failed.
                commit(owner, next, error = null, mode = "live")
            }
            syncCampusMetadataToState(owner)
            // Best-effort public notices fetch after connecting.
            jobs.launch { runCatching { refreshPublicNotices(owner) } }

            LocalCampusBindResult(bound = boundNow, errors = errors)
        }
    }

    // -------------------------------------------------------------------------
    // Direct-to-School Local Medical College JW (SUMC)
    // -------------------------------------------------------------------------

    fun medStatusLocal(): JSONObject = synchronized(lock) {
        if (BuildConfig.LOCAL_PREVIEW) return@synchronized JSONObject().put("linked", false)
        val saved = runCatching { secure.read(LOCAL_MED_SESSION_KEY) }.getOrNull()
        val token = saved?.optString("token")?.takeIf { it.isNotBlank() }
        if (token == null) {
            JSONObject().put("linked", false)
        } else {
            JSONObject()
                .put("linked", true)
                .put("username", saved.optString("username"))
                .put("name", saved.optString("name"))
                .put("mode", saved.optString("mode"))
        }
    }

    suspend fun fetchMedCaptchaLocal(): MedCaptcha = withContext(Dispatchers.IO) {
        requireOnlineBuild()
        try {
            medJwClient.fetchCaptcha()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            throw toApiError(err)
        }
    }

    suspend fun bindMedLocal(
        mode: String,
        username: String,
        password: String,
        verifyCode: String = "",
        yzmCode: String = "",
        semester: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        requireOnlineBuild()
        if (state.value.preview) exitPreview()
        awaitBackgroundCatchUpAndReload()
        refreshMutex.withLock {
            val owner = session()
            val cleanUser = username.trim()
            val (_, routeGuard) = currentRouteAndGuard()
            val result = try {
                if (mode == "local") {
                    medJwClient.loginLocal(cleanUser, password, verifyCode.trim(), yzmCode.trim(), routeGuard = routeGuard)
                } else {
                    medJwClient.loginCas(cleanUser, password, routeGuard = routeGuard)
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                throw toApiError(err)
            }
            val sessionObj = JSONObject()
                .put("token", result.token)
                .put("username", result.user.account.ifBlank { cleanUser })
                .put("name", result.user.name)
                .put("mode", mode)
                .put("savedAt", clockMs())
            secure.write(LOCAL_MED_SESSION_KEY, sessionObj)
            deferredStore.remove("med")
            reloginBreaker.resetOnManualLogin("med")
            synchronized(lock) {
                ensureCurrent(owner)
                val next = copyRawLocked()
                val boundSet = stringSet(next.optJSONArray("boundSources")) + "med"
                next.put("boundSources", JSONArray(boundSet.toList()))
                next.put("onboarded", true)
                commit(owner, next, error = null)
            }
            syncCampusMetadataToState(owner)
            val summary = if (semester.isNotBlank()) syncMedLocalInternal(semester = semester) else JSONObject().put("ok", true)
            JSONObject()
                .put("ok", true)
                .put("linked", true)
                .put("username", sessionObj.optString("username"))
                .put("name", sessionObj.optString("name"))
                .put("summary", summary)
        }
    }

    suspend fun syncMedLocal(semester: String = ""): JSONObject {
        requireOnlineBuild()
        awaitBackgroundCatchUpAndReload()
        return refreshMutex.withLock {
            syncMedLocalInternal(semester = semester, route = null, routeGuard = null)
        }
    }

    private suspend fun syncMedLocalInternal(
        semester: String = "",
        route: CampusRouteSnapshot? = null,
        routeGuard: (() -> Unit)? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (state.value.preview) throw NativeApiError("preview", 0, "请先退出示例模式再同步医学院教务。")
        val owner = session()
        val (activeRoute, activeGuard) = if (route != null) route to routeGuard else currentRouteAndGuard()
        activeGuard?.invoke()
        if (activeRoute.transport == CampusTransport.OFFLINE || activeRoute.blocked) {
            synchronized(lock) { lastFailureCheckedRevision["med"] = activeRoute.revision }
            recordSourceStatus(
                owner, "med", "maintenance", 2,
                failureKind = CampusFailureKind.OFFLINE.name,
                reachability = SourceReachability.UNREACHABLE.name,
            )
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw NativeApiError("offline", 0, "当前设备未联网，已缓存的课表仍可离线查看。")
        }
        if (activeRoute.captivePortal) {
            synchronized(lock) { lastFailureCheckedRevision["med"] = activeRoute.revision }
            recordSourceStatus(
                owner, "med", "maintenance", 2,
                failureKind = CampusFailureKind.CAPTIVE_PORTAL.name,
                reachability = SourceReachability.UNREACHABLE.name,
            )
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw NativeApiError("captive_portal", 0, "当前校园 Wi-Fi 尚未完成上网认证，请先完成入网认证。")
        }
        val saved = secure.read(LOCAL_MED_SESSION_KEY)
        val token = saved?.optString("token")?.takeIf { it.isNotBlank() }
            ?: throw NativeApiError("not_linked", 400, "还没连过医学院账号，先把账号密码填上。")
        val resolvedTerm = semester.trim().ifBlank {
            (AcademicCalendar.position()?.term ?: AcademicCalendar.currentOrNext(AcademicClock.moment().date)).id
        }
        val doc = try {
            medJwClient.fetchTimetable(token, resolvedTerm, routeGuard = activeGuard)
        } catch (err: CancellationException) {
            throw err
        } catch (err: CampusRouteChangedException) {
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw err
        } catch (err: Exception) {
            synchronized(lock) { lastFailureCheckedRevision["med"] = activeRoute.revision }
            val kind = resolveCampusFailureKind(err, LocalMedJwClient.MED_HOST)
            val mapped = toApiError(err)
            if (mapped.code == "med_expired" || kind == CampusFailureKind.LOGIN_EXPIRED) {
                recordSourceStatus(
                    owner, "med", "need_login", 3,
                    failureKind = CampusFailureKind.LOGIN_EXPIRED.name,
                    reachability = SourceReachability.REACHABLE.name,
                )
                deferredStore.remove("med")
            } else {
                val st = if (kind.isTransportFailure || kind == CampusFailureKind.UNAVAILABLE || kind == CampusFailureKind.RATE_LIMITED) {
                    "maintenance"
                } else {
                    "failed"
                }
                recordSourceStatus(
                    owner, "med", st, codeFromState(st),
                    failureKind = kind.name,
                    reachability = reachabilityForFailure(kind, st).name,
                )
                if (st == "maintenance") deferredStore.add("med")
            }
            syncCampusMetadataToState(owner)
            throw mapped
        }
        val gradesResult = try {
            medJwClient.fetchGrades(token, routeGuard = activeGuard)
        } catch (err: CancellationException) {
            throw err
        } catch (err: CampusRouteChangedException) {
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw err
        } catch (_: Exception) {
            null
        }
        val examsResult = try {
            medJwClient.fetchExams(token, routeGuard = activeGuard)
        } catch (err: CancellationException) {
            throw err
        } catch (err: CampusRouteChangedException) {
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw err
        } catch (_: Exception) {
            null
        }
        try {
            currentCoroutineContext().ensureActive()
            activeGuard?.invoke()
            assertBackgroundWriteAllowed()
        } catch (err: CampusRouteChangedException) {
            deferredStore.add("med")
            syncCampusMetadataToState(owner)
            throw err
        }
        deferredStore.remove("med")
        synchronized(lock) {
            lastFailureCheckedRevision.remove("med")
            reconcileFromDiskLockedIfNeeded()
            ensureCurrent(owner)
            val next = copyRawLocked()
            putSourceTimetable(next, "med", doc, prefer = true)
            gradesResult?.optJSONArray("rows")?.let { if (it.length() > 0) next.put("grades", it) }
            examsResult?.optJSONArray("rows")?.let { if (it.length() > 0) next.put("exams", it) }
            val boundSet = stringSet(next.optJSONArray("boundSources")) + "med"
            next.put("boundSources", JSONArray(boundSet.toList()))
            updateSourceEntry(next, "med", "ok", 0, failureKind = "", reachability = SourceReachability.REACHABLE.name)
            next.put("onboarded", true)
            next.put("syncedAt", clockMs())
            commit(owner, next, error = null, mode = "live")
        }
        syncCampusMetadataToState(owner)
        LocalMedJwClient.syncSummary(doc)
    }

    suspend fun unlinkMedLocal() = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        refreshMutex.withLock {
            val owner = session()
            secure.remove(LOCAL_MED_SESSION_KEY)
            deferredStore.remove("med")
            reloginBreaker.resetOnManualLogin("med")
            synchronized(lock) {
                ensureCurrent(owner)
                val next = copyRawLocked()
                val boundSet = stringSet(next.optJSONArray("boundSources")) - "med"
                next.put("boundSources", JSONArray(boundSet.toList()))
                val sources = rows(next, "sources").filterNot { it.optString("source") == "med" }
                next.put("sources", JSONArray(sources))
                commit(owner, next, error = null)
            }
            syncCampusMetadataToState(owner)
        }
    }

    // -------------------------------------------------------------------------
    // Offline Local Manual Timetable Importer
    // -------------------------------------------------------------------------

    fun importManualTextLocal(text: String, format: String = "paste", semester: String): JSONObject =
        LocalTimetableImporter.parseText(text, format = format, semester = semester)

    fun importManualCsvLocal(csv: String, semester: String): JSONObject =
        LocalTimetableImporter.parseCsv(csv, semester = semester)

    fun csvTemplateLocal(): String = LocalTimetableImporter.templateCsv()

    suspend fun saveManualTimetableLocal(
        doc: JSONObject,
        school: String?,
        note: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        if (state.value.preview) exitPreview()
        awaitBackgroundCatchUpAndReload()
        val owner = session()
        val campus = when (school?.lowercase(Locale.ROOT)) {
            "med" -> "med"
            "main" -> "main"
            else -> "manual"
        }
        val validated = LocalTimetableImporter.validateDoc(doc, campus = campus)
        if (!validated.optBoolean("ok")) {
            return@withContext validated
        }
        val canonicalDoc = validated.getJSONObject("doc")
        val resolvedSemester = canonicalDoc.optString("semester")
        synchronized(lock) {
            ensureCurrent(owner)
            val next = copyRawLocked()
            putSourceTimetable(next, "manual", canonicalDoc, prefer = true)
            next.put(
                "manualMeta",
                JSONObject()
                    .put("school", school ?: "other")
                    .put("semester", resolvedSemester)
                    .put("note", note.trim()),
            )
            val boundSet = stringSet(next.optJSONArray("boundSources")) + "manual"
            next.put("boundSources", JSONArray(boundSet.toList()))
            updateSourceEntry(next, "manual", "ok", 0)
            next.put("onboarded", true)
            next.put("syncedAt", clockMs())
            commit(owner, next, error = null, mode = "live")
        }
        JSONObject()
            .put("ok", true)
            .put("semester", resolvedSemester)
            .put("school", school ?: "other")
            .put("stats", validated.optJSONObject("stats") ?: JSONObject())
    }

    suspend fun clearManualTimetableLocal() = withContext(Dispatchers.IO) {
        awaitBackgroundCatchUpAndReload()
        val owner = session()
        synchronized(lock) {
            ensureCurrent(owner)
            val next = copyRawLocked()
            val map = next.optJSONObject("timetables")?.let(::copy) ?: JSONObject()
            map.remove("manual")
            next.put("timetables", map)
            next.remove("manualMeta")
            if (next.optString("preferredTimetableSource") == "manual") {
                next.remove("preferredTimetableSource")
            }
            val boundSet = stringSet(next.optJSONArray("boundSources")) - "manual"
            next.put("boundSources", JSONArray(boundSet.toList()))
            val sources = rows(next, "sources").filterNot { it.optString("source") == "manual" }
            next.put("sources", JSONArray(sources))
            commit(owner, next, error = null)
        }
    }

    fun selectTimetableSource(source: String) {
        if (source !in setOf("jw", "med", "manual")) return
        synchronized(lock) {
            if (closed || state.value.preview) return
            val owner = session()
            val next = copyRawLocked().put("preferredTimetableSource", source)
            commit(owner, next)
        }
    }

    // -------------------------------------------------------------------------
    // Onboarding, Preview, Appearance, Credentials, Reset
    // -------------------------------------------------------------------------

    fun completeOnboarding() {
        synchronized(lock) {
            if (closed || state.value.preview || state.value.onboarded) return
            val owner = session()
            val next = copyRawLocked().put("onboarded", true)
            commit(owner, next)
        }
    }

    fun enterPreview() {
        // The standalone preview uses a writable, app-private vault. The in-app demo
        // below intentionally remains read-only and must never replace that vault.
        if (BuildConfig.LOCAL_PREVIEW) return
        synchronized(lock) {
            if (closed) return
            synchronized(routeLock) {
                routeStartJob?.cancel()
                routeStartJob = null
                probeJob?.cancel()
                probeJob = null
                probeJobRevision = -1L
                routeRecoveryJob?.cancel()
                routeRecoveryJob = null
                activeAutoSyncJob?.cancel()
                activeAutoSyncJob = null
            }
            generation++
            val base = appearanceState(state.value.server).copy(
                preview = true,
                sample = true,
                mode = "preview",
                onboarded = true,
            )
            try {
                raw = previewData()
                raw.put("plans", JSONArray()).put("planSummary", emptySummary())
                mutableState.value = present(base, raw)
            } catch (error: Exception) {
                raw = JSONObject()
                mutableState.value = base.copy(error = message(error))
            }
        }
    }

    fun exitPreview() {
        val shouldPrepareRoute = synchronized(lock) {
            if (closed || !state.value.preview) return
            inForeground
        }
        val preparedRoute = if (shouldPrepareRoute) prepareRouteForStateReset() else null
        synchronized(lock) {
            if (closed || !state.value.preview) return
            generation++
            val loaded = loadLocalVault(state.value.server)
            mutableState.value = applyResetRouteLocked(loaded, preparedRoute)
        }
    }

    /** Fixture-only seam. Product instances always use the packaged service configuration. */
    internal fun setServer(server: String) {
        requireOnlineBuild()
        if (configuredServerForTests == null || !allowServerChangesForTests) {
            throw NativeApiError("server_fixed", 0, "服务地址由应用统一配置")
        }
        val normalized = try {
            val candidate = NativeApi.normalizeServer(server)
            if (candidate.isNotBlank()) candidate else NativeApi.normalizeServer(configuredServer())
        } catch (error: Exception) {
            setError(message(error))
            return
        }
        synchronized(lock) {
            if (closed || (normalized == state.value.server && !state.value.preview)) return
            if (!prefs.edit().putString("server", normalized).commit()) {
                setError("服务器地址未能保存")
                return
            }
            generation++
            mutableState.value = loadLocalVault(normalized)
        }
    }

    fun setAppearance(
        theme: String? = null,
        palette: String? = null,
        strength: Int? = null,
        style: String? = null,
    ) {
        synchronized(lock) {
            if (closed) return
            val nextTheme = theme?.takeIf { it in setOf("system", "light", "dark") } ?: state.value.theme
            val nextPalette = palette?.takeIf { it in NATIVE_PALETTE_KEYS } ?: state.value.palette
            val nextStyle = style?.takeIf { it in NATIVE_STYLE_KEYS } ?: state.value.style
            val nextStrength = strength?.coerceIn(0, 100) ?: state.value.hapticStrength
            if (nextTheme == state.value.theme &&
                nextPalette == state.value.palette &&
                nextStyle == state.value.style &&
                nextStrength == state.value.hapticStrength
            ) return
            prefs.edit()
                .putString("theme", nextTheme)
                .putString("palette", nextPalette)
                .putString("style", nextStyle)
                .putInt("strength", nextStrength)
                .apply()
            mutableState.value = state.value.copy(
                theme = nextTheme,
                palette = nextPalette,
                style = nextStyle,
                hapticStrength = nextStrength,
            )
        }
    }

    fun rememberSchool(id: String, password: String, remember: Boolean) {
        if (BuildConfig.LOCAL_PREVIEW) return
        synchronized(lock) {
            try {
                if (state.value.preview) throw NativeApiError("preview", 0, "体验模式不能保存凭据")
                val cleanId = id.trim()
                if (remember) {
                    if (cleanId.isBlank() || password.isEmpty()) {
                        throw NativeApiError("invalid_input", 400, "请填写学校账号和密码")
                    }
                    secure.write(
                        LOCAL_SCHOOL_KEY,
                        JSONObject().put("id", cleanId).put("password", password).put("remember", true),
                    )
                    reloginBreaker.resetAll()
                } else {
                    if (cleanId.isNotBlank()) {
                        secure.write(
                            LOCAL_SCHOOL_KEY,
                            JSONObject().put("id", cleanId).put("remember", false),
                        )
                    } else {
                        secure.remove(LOCAL_SCHOOL_KEY)
                    }
                    reloginBreaker.resetAll()
                }
                mutableState.value = state.value.copy(
                    schoolId = cleanId,
                    rememberSchool = remember,
                    campusNetwork = state.value.campusNetwork.copy(
                        breakerOpenReasons = reloginBreaker.openReasons(),
                    ),
                )
            } catch (error: Exception) {
                setError(message(error))
            }
        }
    }

    fun savedSchoolPassword(): String? = synchronized(lock) {
        val current = state.value
        if (BuildConfig.LOCAL_PREVIEW || current.preview || !current.rememberSchool) return@synchronized null
        try {
            secure.read(LOCAL_SCHOOL_KEY)?.optString("password")?.takeIf { it.isNotEmpty() }
        } catch (error: Exception) {
            setError(message(error))
            null
        }
    }

    fun getSavedSchoolPassword(): String? = savedSchoolPassword()

    /** Clears only the saved on-device campus password copy (keeps active cookies & timetables). */
    fun clearSchool() {
        synchronized(lock) {
            try {
                val existingId = state.value.schoolId
                if (existingId.isNotBlank()) {
                    secure.write(LOCAL_SCHOOL_KEY, JSONObject().put("id", existingId).put("remember", false))
                } else {
                    secure.remove(LOCAL_SCHOOL_KEY)
                }
                reloginBreaker.resetAll()
                mutableState.value = state.value.copy(
                    rememberSchool = false,
                    campusNetwork = state.value.campusNetwork.copy(
                        breakerOpenReasons = reloginBreaker.openReasons(),
                    ),
                )
            } catch (error: Exception) {
                setError(message(error))
            }
        }
    }

    /** Clears all on-device campus passwords, business cookies and MedJW session tokens while keeping cached timetables & items. */
    suspend fun clearCampusCredentials() = withContext(Dispatchers.IO) {
        synchronized(routeLock) {
            if (closed) return@withContext
            routeRecoveryJob?.cancel()
            routeRecoveryJob = null
            activeAutoSyncJob?.cancel()
            activeAutoSyncJob = null
        }
        awaitBackgroundCatchUpAndReload()
        refreshMutex.withLock {
            synchronized(lock) {
                if (closed) return@synchronized
                val owner = session()
                val ops = listOf<() -> Unit>(
                    { secure.remove(LOCAL_SCHOOL_KEY) },
                    { clearCookieSessionsLocked() },
                    { secure.remove(LOCAL_MED_SESSION_KEY) },
                    { reloginBreaker.resetAll() },
                    { deferredStore.clear() },
                    { CampusSyncScheduler.cancel(app) },
                    { secure.clearPrefix("school:") },
                    { secure.clearPrefix("session:") },
                )
                var problem: String? = null
                ops.forEach { op ->
                    try { op() } catch (err: Exception) { problem = "部分本机凭据未能清除：${message(err)}" }
                }
                val next = copyRawLocked()
                val keptSources = stringSet(next.optJSONArray("boundSources")).filter { it == "manual" }
                next.put("boundSources", JSONArray(keptSources))
                val sources = rows(next, "sources").filter { it.optString("source") in setOf("public", "manual") }
                next.put("sources", JSONArray(sources))
                commit(owner, next, error = problem)
                mutableState.value = withLocalCredentials(
                    mutableState.value.copy(
                        campusNetwork = mutableState.value.campusNetwork.copy(
                            deferredSources = deferredStore.read(),
                            breakerOpenReasons = reloginBreaker.openReasons(),
                        ),
                    ),
                )
            }
        }
    }

    /** Wipes every local encrypted record (timetables, items, plans, credentials, cookies, legacy caches). */
    suspend fun resetAllLocalData() = withContext(Dispatchers.IO) {
        synchronized(routeLock) {
            if (closed) return@withContext
            routeStartJob?.cancel()
            routeStartJob = null
            probeJob?.cancel()
            probeJob = null
            probeJobRevision = -1L
            routeRecoveryJob?.cancel()
            routeRecoveryJob = null
            activeAutoSyncJob?.cancel()
            activeAutoSyncJob = null
        }
        awaitBackgroundCatchUpAndReload()
        refreshMutex.withLock {
            planMutex.withLock {
                val preparedRoute = prepareRouteForStateReset()
                synchronized(lock) {
                    if (closed) return@synchronized
                    val server = state.value.server
                    var problem: String? = null
                    val ops = listOf<() -> Unit>(
                        { secure.remove(LOCAL_SCHOOL_KEY) },
                        { clearCookieSessionsLocked() },
                        { secure.remove(LOCAL_MED_SESSION_KEY) },
                        { reloginBreaker.resetAll() },
                        { deferredStore.clear() },
                        { CampusSyncScheduler.cancel(app) },
                        { secure.removeCache(LOCAL_DATA_SCOPE) },
                        { secure.removeCache(LOCAL_CALENDAR_KEY) },
                        { secure.clearPrefix("school:") },
                        { secure.clearPrefix("session:") },
                        { secure.clearPrefix("server-archive:") },
                        { secure.clearPrefix("legacy-retained:") },
                        { secure.remove("legacy.pending") },
                    )
                    ops.forEach { op ->
                        try { op() } catch (err: Exception) { problem = "部分本地数据未能完全清除：${message(err)}" }
                    }
                    generation++
                    lastFailureCheckedRevision.clear()
                    raw = JSONObject()
                    val resetState = if (BuildConfig.LOCAL_PREVIEW) {
                        val reloaded = loadLocalVault("")
                        reloaded.copy(calendarRevision = state.value.calendarRevision + 1, error = problem ?: reloaded.error)
                    } else appearanceState(server).copy(
                        user = localUserObject(emptySet()),
                        onboarded = false,
                        error = problem,
                    )
                    mutableState.value = applyResetRouteLocked(resetState, preparedRoute)
                }
            }
        }
    }

    fun toggleTask(id: String) = updateTaskDone(id) { !it }

    internal fun setTaskDone(id: String, done: Boolean) = updateTaskDone(id) { done }

    internal fun queueTaskDone(id: String, done: Boolean, onFinished: (Exception?) -> Unit) {
        val expected = generation
        itemEdits.submit(onFinished) { updateTaskDone(id, expected) { done } }
    }

    private fun updateTaskDone(id: String, queuedGeneration: Long? = null, change: (Boolean) -> Boolean) {
        synchronized(lock) {
            if (queuedGeneration != null) checkEditGeneration(queuedGeneration)
            if (closed || id.isBlank()) return
            reconcileFromDiskLockedIfNeeded()
            val wasDone = id in state.value.done
            val isDone = change(wasDone)
            if (isDone == wasDone) return
            val owner = session()
            val done = if (isDone) state.value.done + id else state.value.done - id
            val next = copyRawLocked().put("done", JSONArray(done.toList()))
            commit(owner, next, requirePersistence = queuedGeneration != null)
        }
    }

    // -------------------------------------------------------------------------
    // Refresh: Public notices (anonymous) + Direct-to-School Local Sync
    // -------------------------------------------------------------------------

    /**
     * - `read`: fetches public notices from `stu.oyishi.asia/v1/public/notices` only.
     * - `auto`: fetches public notices and locally refreshes stale (>30m) bound school sources.
     * - `sync`: fetches public notices and locally syncs bound sources (with 60s per-source cooldown).
     * - `force`: fetches public notices and forces immediate local sync of all bound sources.
     */
    suspend fun refresh(how: String = "read") {
        refreshOwned(session(), how)
    }

    fun reloadAfterMutation() {
        val owner = try { session() } catch (_: NativeApiError) { return }
        jobs.launch {
            try { refreshOwned(owner, "read") }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* Store already records any error. */ }
        }
    }

    private suspend fun refreshOwned(
        requestedOwner: NativeSession,
        how: String,
        expectedRouteRevision: Long? = null,
    ) {
        if (BuildConfig.LOCAL_PREVIEW) return
        withContext(Dispatchers.IO) {
            if (how !in setOf("read", "auto", "sync", "force")) {
                throw NativeApiError("invalid_input", 400, "未知刷新方式")
            }
            val quiet = how == "auto"
            if (quiet && expectedRouteRevision == null) {
                val pendingStart = synchronized(routeLock) { routeStartJob }
                pendingStart?.join()
            }
            awaitBackgroundCatchUpAndReload()
            refreshMutex.withLock {
                val owner = requestedOwner
                ensureCurrent(owner)
                if (state.value.preview) return@withLock
                // Keep silent resume refreshes calm: avoid flashing "读取中…" on top-right pills.
                if (!quiet) {
                    update(owner) {
                        it.copy(
                            loading = true,
                            error = null,
                        )
                    }
                }
                try {
                    val deferToRouteRecovery = quiet && expectedRouteRevision == null &&
                        synchronized(routeLock) { routeRecoveryJob?.isActive == true }
                    val syncDirect = when (how) {
                        "sync", "force" -> true
                        "auto" -> !deferToRouteRecovery && shouldSyncLocalSources()
                        else -> false
                    }
                    var firstFailure: Exception? = null
                    coroutineScope {
                        val publicJob = async {
                            try { refreshPublicNotices(owner) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { firstFailure = firstFailure ?: e }
                        }
                        val localJob = if (syncDirect) {
                            async {
                                update(owner) { it.copy(syncing = true) }
                                try {
                                    synchronizeLocalSources(
                                        owner = owner,
                                        force = how == "force",
                                        quiet = quiet,
                                        expectedRouteRevision = expectedRouteRevision,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: CampusRouteChangedException) {
                                    // Route changed mid-flight: drop stale work silently.
                                    if (!quiet) firstFailure = firstFailure ?: e
                                } catch (e: Exception) {
                                    firstFailure = firstFailure ?: e
                                }
                            }
                        } else null
                        publicJob.await()
                        localJob?.await()
                    }
                    val failure = firstFailure
                    if (failure != null && !quiet) {
                        if (failure !is CampusRouteChangedException) {
                            update(owner) { current -> current.copy(error = message(failure)) }
                        }
                        if (how == "sync" || how == "force") throw failure
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (!quiet && error !is CampusRouteChangedException) {
                        update(owner) { it.copy(error = message(error)) }
                    }
                    if (!quiet) throw error
                } finally {
                    update(owner) {
                        it.copy(
                            loading = if (quiet) it.loading else false,
                            syncing = false,
                        )
                    }
                }
            }
        }
    }

    private suspend fun refreshPublicNotices(owner: NativeSession) {
        if (owner.server.isBlank()) return
        val response = requestPublic(owner, "/v1/public/notices?limit=30")
        val items = response.optJSONArray("items") ?: throw invalidResponse("公开通知响应结构不完整")
        val flat = flattenFeed(items, notice = true)
        synchronized(lock) {
            ensureCurrent(owner)
            val next = copyRawLocked()
            next.put("notices", JSONArray(flat))
            updateSourceEntry(next, "public", "ok", 0, failureKind = "", reachability = SourceReachability.REACHABLE.name)
            // Public notices have their own timestamp, independent of account data.
            commit(owner, next, error = null, mode = "live")
        }
    }

    private suspend fun synchronizeLocalSources(
        owner: NativeSession,
        force: Boolean,
        quiet: Boolean = false,
        expectedRouteRevision: Long? = null,
        onlySources: Set<String>? = null,
    ) {
        val bound = synchronized(lock) { stringSet(raw.optJSONArray("boundSources")) }
        val nowMs = clockMs()
        val (route, routeGuard) = currentRouteAndGuard(expectedRouteRevision)
        var firstError: Exception? = null

        fun shouldRun(source: String): Boolean {
            if (source !in bound) return false
            if (onlySources != null && source !in onlySources) return false
            if (force) return true
            val failedOnCurrentRev = synchronized(lock) { lastFailureCheckedRevision[source] == route.revision }
            if (quiet && failedOnCurrentRev && sourceWasCheckedRecently(source, nowMs)) {
                return false
            }
            return sourceNeedsSync(source, nowMs)
        }

        if (shouldRun("jw")) {
            try {
                syncJwWithAutoRelogin(owner, route, routeGuard, force = force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CampusRouteChangedException) {
                throw e
            } catch (e: Exception) {
                firstError = firstError ?: toApiError(e)
            }
        }
        if (shouldRun("mystu")) {
            try {
                syncMyStuWithAutoRelogin(owner, route, routeGuard, force = force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CampusRouteChangedException) {
                throw e
            } catch (e: Exception) {
                firstError = firstError ?: toApiError(e)
            }
        }
        if (shouldRun("med")) {
            try {
                syncMedLocalInternal(route = route, routeGuard = routeGuard)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CampusRouteChangedException) {
                throw e
            } catch (e: Exception) {
                firstError = firstError ?: toApiError(e)
            }
        }

        val err = firstError
        if (err != null && !quiet) throw err
    }

    private fun isCoreVerifiedReachableOnRoute(
        net: CampusNetworkSnapshot,
        routeRevision: Long,
        source: String,
    ): Boolean {
        if (net.route.revision != routeRevision) return false
        if (net.environment != CampusEnvironment.CAMPUS_DIRECT &&
            net.environment != CampusEnvironment.OFF_CAMPUS_DIRECT
        ) {
            return false
        }
        val ssoOutcome = net.outcomeFor(CampusProbeReport.SOURCE_SSO)
        val sourceOutcome = net.outcomeFor(source)
        val ssoOk = ssoOutcome == null || ssoOutcome.reachability == SourceReachability.REACHABLE
        val sourceOk = sourceOutcome == null || sourceOutcome.reachability == SourceReachability.REACHABLE
        val anyVerified = ssoOutcome?.reachability == SourceReachability.REACHABLE ||
            sourceOutcome?.reachability == SourceReachability.REACHABLE
        return ssoOk && sourceOk && anyVerified
    }

    private fun freshKnownProbeOutcome(
        net: CampusNetworkSnapshot,
        source: String,
        force: Boolean,
    ): SourceProbeOutcome? {
        if (force) return null
        val outcome = net.outcomeFor(source) ?: return null
        if (outcome.checkedAtMs > 0L && clockMs() - outcome.checkedAtMs > KNOWN_PROBE_TTL_MS) {
            return null
        }
        return outcome
    }

    private suspend fun syncJwWithAutoRelogin(
        owner: NativeSession,
        route: CampusRouteSnapshot,
        routeGuard: (() -> Unit)?,
        force: Boolean = false,
    ) {
        val savedId = state.value.schoolId
        val savedPassword = savedSchoolPassword()
        val creds = if (savedId.isNotBlank() && savedPassword != null) savedId to savedPassword else null
        val net = state.value.campusNetwork
        val coreReachable = isCoreVerifiedReachableOnRoute(net, route.revision, "jw")
        val fakeIp = net.fakeIpSuspected ||
            CampusNetworkTransport.isFakeIpSuspected(LocalSchoolHttp.JW_HOST) ||
            CampusNetworkTransport.isFakeIpSuspected(LocalSchoolHttp.SSO_HOST)

        val outcome = executeBreakerGuardedSourceSync(
            source = "jw",
            host = LocalSchoolHttp.JW_HOST,
            route = route,
            routeGuard = routeGuard,
            breaker = reloginBreaker,
            fakeIpSuspected = fakeIp,
            coreReachableOnRoute = coreReachable,
            knownProbeOutcome = freshKnownProbeOutcome(net, "jw", force),
            initialSession = readCookieSession("jw"),
            savedCredentials = creds,
            probeSession = { sessionJson, guard -> jwClient.probeSession(sessionJson, routeGuard = guard) },
            login = { id, pw, guard -> jwClient.login(id, pw, routeGuard = guard, challengeHandler = null).sessionJson },
            sync = { sessionJson, guard ->
                val result = jwClient.syncAll(sessionJson, routeGuard = guard)
                result.updatedSessionJson to result
            },
            persistSession = { updated ->
                updateCookieSession("jw", updated)
            },
            onSynced = { result -> applyJwSyncResult(owner, result) },
            isExpiredError = { err -> err.code in setOf("login_expired", "needs_login", "session_invalid") },
        )
        applySourceSyncOutcome(owner, "jw", route.revision, outcome)
    }

    private suspend fun syncMyStuWithAutoRelogin(
        owner: NativeSession,
        route: CampusRouteSnapshot,
        routeGuard: (() -> Unit)?,
        force: Boolean = false,
    ) {
        val savedId = state.value.schoolId
        val savedPassword = savedSchoolPassword()
        val creds = if (savedId.isNotBlank() && savedPassword != null) savedId to savedPassword else null
        val net = state.value.campusNetwork
        val coreReachable = isCoreVerifiedReachableOnRoute(net, route.revision, "mystu")
        val fakeIp = net.fakeIpSuspected ||
            CampusNetworkTransport.isFakeIpSuspected(LocalSchoolHttp.MYSTU_HOST) ||
            CampusNetworkTransport.isFakeIpSuspected(LocalSchoolHttp.SSO_HOST)

        val outcome = executeBreakerGuardedSourceSync(
            source = "mystu",
            host = LocalSchoolHttp.MYSTU_HOST,
            route = route,
            routeGuard = routeGuard,
            breaker = reloginBreaker,
            fakeIpSuspected = fakeIp,
            coreReachableOnRoute = coreReachable,
            knownProbeOutcome = freshKnownProbeOutcome(net, "mystu", force),
            initialSession = readCookieSession("mystu"),
            savedCredentials = creds,
            probeSession = { sessionJson, guard -> myStuClient.probeSession(sessionJson, routeGuard = guard) },
            login = { id, pw, guard -> myStuClient.login(id, pw, routeGuard = guard, challengeHandler = null).sessionJson },
            sync = { sessionJson, guard ->
                val result = myStuClient.fetchTasksAndCourses(sessionJson, routeGuard = guard)
                result.updatedSessionJson to result
            },
            persistSession = { updated ->
                updateCookieSession("mystu", updated)
            },
            onSynced = { result -> applyMyStuSyncResult(owner, result) },
            isExpiredError = { err -> err.code in setOf("login_expired", "needs_login", "session_invalid", "access_denied") },
        )
        applySourceSyncOutcome(owner, "mystu", route.revision, outcome)
    }

    private fun applySourceSyncOutcome(
        owner: NativeSession,
        source: String,
        routeRevision: Long,
        outcome: SourceSyncExecutionOutcome,
    ) {
        if (outcome.routeChanged) {
            deferredStore.add(source)
            syncCampusMetadataToState(owner)
            throw CampusRouteChangedException()
        }
        if (outcome.synced) {
            synchronized(lock) { lastFailureCheckedRevision.remove(source) }
            deferredStore.remove(source)
            syncCampusMetadataToState(owner)
            return
        }
        synchronized(lock) { lastFailureCheckedRevision[source] = routeRevision }
        if (outcome.deferred) {
            deferredStore.add(source)
        } else {
            deferredStore.remove(source)
        }
        outcome.recordedState?.let { recordedState ->
            recordSourceStatus(
                owner = owner,
                source = source,
                state = recordedState,
                code = outcome.recordedCode,
                failureKind = outcome.failureKind.name,
                reachability = outcome.reachability.name,
            )
        }
        syncCampusMetadataToState(owner)
        outcome.error?.let { throw toApiError(it) }
    }

    private fun applyJwSyncResult(owner: NativeSession, sync: com.stuassistant.app.nativeapp.local.LocalJwSyncResult) {
        synchronized(lock) {
            reconcileFromDiskLockedIfNeeded()
            ensureCurrent(owner)
            val next = copyRawLocked()
            putSourceTimetable(next, "jw", sync.timetable, prefer = !next.has("preferredTimetableSource"))
            if (sync.grades.length() > 0 || !next.has("grades")) next.put("grades", sync.grades)
            if (sync.exams.length() > 0 || !next.has("exams")) next.put("exams", sync.exams)
            updateSourceEntry(next, "jw", "ok", 0, failureKind = "", reachability = SourceReachability.REACHABLE.name)
            next.put("syncedAt", clockMs())
            commit(owner, next, error = null, mode = "live")
        }
    }

    private fun applyMyStuSyncResult(owner: NativeSession, sync: com.stuassistant.app.nativeapp.local.LocalMyStuSyncResult) {
        synchronized(lock) {
            reconcileFromDiskLockedIfNeeded()
            ensureCurrent(owner)
            val next = copyRawLocked()
            next.put("tasks", sync.tasks)
            updateSourceEntry(next, "mystu", "ok", 0, failureKind = "", reachability = SourceReachability.REACHABLE.name)
            next.put("syncedAt", clockMs())
            commit(owner, next, error = null, mode = "live")
        }
    }

    private fun sourceNeedsSync(source: String, nowMs: Long): Boolean = synchronized(lock) {
        sourceNeedsSyncByTimestamps(raw, source, nowMs, deferredStore.read())
    }

    private fun sourceWasCheckedRecently(source: String, nowMs: Long): Boolean = synchronized(lock) {
        val entry = rows(raw, "sources").firstOrNull { it.optString("source") == source } ?: return@synchronized false
        val checkedAt = StatusSource.fromJson(entry).lastCheckedAt ?: return@synchronized false
        nowMs - (checkedAt * 1000.0).toLong() < 60_000L
    }

    private fun shouldSyncLocalSources(): Boolean = synchronized(lock) {
        shouldAutoSyncLocalSources(raw, clockMs(), deferredStore.read())
    }

    // -------------------------------------------------------------------------
    // Legacy Storage Migration (v1.1.11 + Capacitor WebView)
    // -------------------------------------------------------------------------

    fun legacyMigrationDone(): Boolean = BuildConfig.LOCAL_PREVIEW || prefs.getInt("legacyMigrationVersion", 0) >= 1

    /**
     * Imports settings, local task completion, and encrypted school password from the
     * previous Capacitor WebView origin without storing any server JWT.
     */
    fun importLegacy(values: JSONObject) {
        synchronized(lock) {
            if (legacyMigrationDone() || closed) return
            if (values.length() == 0) {
                // Fresh installs have no legacy settings. The constructor already loaded
                // the local vault. Avoid re-opening it and blocking first draw on a commit.
                prefs.edit().putInt("legacyMigrationVersion", 1).apply()
                return
            }
            val editor = prefs.edit()
            legacyValue(values, "stu.theme").takeIf { it in setOf("system", "light", "dark") }?.let { editor.putString("theme", it) }
            legacyValue(values, "stu.palette").takeIf { it in NATIVE_PALETTE_KEYS }?.let { editor.putString("palette", it) }
            val strength = legacyValue(values, "stu.haptics.strength").toIntOrNull()
                ?: if (legacyValue(values, "stu.haptics") == "off") 0 else null
            strength?.let { editor.putInt("strength", it.coerceIn(0, 100)) }
            legacyValue(values, "stu.update.skip").toLongOrNull()?.takeIf { it >= 0 }?.let { code ->
                if (!app.getSharedPreferences("native-updates", Context.MODE_PRIVATE).edit().putLong("skip", code).commit()) {
                    throw NativeApiError("storage_error", 0, "旧更新提醒设置未能保存，请重试")
                }
            }
            val token = legacyValue(values, "stu.token").takeIf { it.isNotBlank() && it != "null" }
            val uid = token?.let(::tokenSubject)
            val next = secure.readCache(LOCAL_DATA_SCOPE) ?: JSONObject()
            var migratedData = false
            val doneKeys = values.keys().asSequence().filter { it.startsWith("stu.done.v2:") }.toList()
            val mergedDone = stringSet(next.optJSONArray("done")).toMutableSet()
            if (uid != null) {
                legacyValue(values, "stu.done.v2:$uid").takeIf { it.isNotBlank() }?.let { rawDone ->
                    runCatching { mergedDone += stringSet(JSONArray(rawDone)) }
                }
            }
            doneKeys.forEach { k ->
                legacyValue(values, k).takeIf { it.isNotBlank() }?.let { rawDone ->
                    runCatching { mergedDone += stringSet(JSONArray(rawDone)) }
                }
            }
            if (mergedDone.isNotEmpty()) {
                next.put("done", JSONArray(mergedDone.toList()))
                migratedData = true
            }
            val account = legacyValue(values, "stu.account")
            val schoolKeyCandidate = values.keys().asSequence().firstOrNull { k ->
                k.startsWith("stu.school:") && (account.isBlank() || k.endsWith("|$account"))
            }
            if (schoolKeyCandidate != null && secure.read(LOCAL_SCHOOL_KEY) == null) {
                runCatching {
                    val saved = JSONObject(legacyValue(values, schoolKeyCandidate))
                    val id = saved.optString("account").trim()
                    val password = saved.optString("password")
                    if (id.isNotBlank() && password.isNotEmpty()) {
                        secure.write(
                            LOCAL_SCHOOL_KEY,
                            JSONObject().put("id", id).put("password", password).put("remember", true),
                        )
                        migratedData = true
                    }
                }
            }
            if (migratedData) {
                next.put("onboarded", true)
                secure.writeCache(LOCAL_DATA_SCOPE, next)
            }
            if (!editor.putInt("legacyMigrationVersion", 1).commit()) {
                throw NativeApiError("storage_error", 0, "旧设置迁移未能保存，请重试")
            }
            if (state.value.preview) {
                val migratedAppearance = appearanceState(state.value.server)
                mutableState.value = state.value.copy(
                    theme = migratedAppearance.theme,
                    palette = migratedAppearance.palette,
                    style = migratedAppearance.style,
                    hapticStrength = migratedAppearance.hapticStrength,
                )
            } else {
                generation++
                mutableState.value = loadLocalVault(state.value.server)
            }
        }
    }

    /**
     * One-time upgrade migration from v1.1.11 account-scoped encrypted storage into the
     * pure-local vault. Preserves calendar items, completion marks, cached timetable/tasks/
     * exams/grades/plans, and locally remembered campus password, while purging old server JWTs
     * so users never hit `token_revoked`.
     */
    private fun migrateV1ToLocalIfNeeded(configured: String, previous: String) {
        if (prefs.getInt("localMigrationVersion", 0) >= 1) return
        val candidateServers = linkedSetOf<String>().apply {
            if (configured.isNotBlank()) add(configured)
            if (previous.isNotBlank()) add(previous)
            legacyServer().takeIf { it.isNotBlank() }?.let { runCatching { NativeApi.normalizeServer(it) }.getOrNull()?.let(::add) }
        }
        val localDoc = runCatching { secure.readCache(LOCAL_DATA_SCOPE) }.getOrNull() ?: JSONObject()
        val localCalDoc = runCatching { secure.readCache(LOCAL_CALENDAR_KEY) }.getOrNull() ?: JSONObject().put("items", JSONArray())
        val calItems = academicObjects(localCalDoc.optJSONArray("items")).toMutableList()
        val calIds = calItems.map { it.optString("id") }.toMutableSet()
        val mergedDone = stringSet(localDoc.optJSONArray("done")).toMutableSet()
        var migratedAny = false

        for (srv in candidateServers) {
            val savedSession = runCatching { secure.read(sessionKey(srv)) }.getOrNull() ?: continue
            val token = savedSession.optString("token").takeIf { it.isNotBlank() }
            val user = savedSession.optJSONObject("user")
            val uid = user?.optString("id")?.takeIf { it.isNotBlank() } ?: token?.let(::tokenSubject)
            if (uid != null) {
                val scope = accountScope(srv, uid)
                val oldCache = runCatching { secure.readCache(scope) }.getOrNull()
                if (oldCache != null) {
                    mergedDone += stringSet(oldCache.optJSONArray("done"))
                    val oldTimetable = oldCache.optJSONObject("timetable")
                    if (oldTimetable != null && (oldTimetable.optJSONArray("courses")?.length() ?: 0) > 0) {
                        val oldSource = when {
                            oldTimetable.optJSONObject("coverage")?.optString("source") == "manual" -> "manual"
                            oldTimetable.optString("campus") == "med" -> "med"
                            else -> "jw"
                        }
                        val existingTts = localDoc.optJSONObject("timetables")
                        if (existingTts == null || existingTts.optJSONObject(oldSource) == null) {
                            putSourceTimetable(localDoc, oldSource, oldTimetable, prefer = true)
                        }
                        migratedAny = true
                    }
                    for (arrayKey in listOf("tasks", "exams", "grades", "notices", "plans")) {
                        val arr = oldCache.optJSONArray(arrayKey)
                        if (arr != null && arr.length() > 0 && (localDoc.optJSONArray(arrayKey)?.length() ?: 0) == 0) {
                            localDoc.put(arrayKey, JSONArray(arr.toString()))
                            migratedAny = true
                        }
                    }
                    if (!localDoc.has("syncedAt") && oldCache.has("syncedAt") && !oldCache.isNull("syncedAt")) {
                        localDoc.put("syncedAt", oldCache.optLong("syncedAt"))
                    }
                }
                val oldCal = runCatching { secure.readCache("calendar-v1:$scope") }.getOrNull()
                if (oldCal != null) {
                    academicObjects(oldCal.optJSONArray("items")).forEach { row ->
                        val id = row.optString("id")
                        if (id.isNotBlank() && calIds.add(id)) {
                            calItems.add(row)
                            migratedAny = true
                        }
                    }
                }
                val oldSchool = runCatching { secure.read(schoolKey(srv, uid)) }.getOrNull()
                if (oldSchool != null && runCatching { secure.read(LOCAL_SCHOOL_KEY) }.getOrNull() == null) {
                    val id = oldSchool.optString("id").trim()
                    val pw = oldSchool.optString("password")
                    val remember = oldSchool.optBoolean("remember") && pw.isNotEmpty()
                    if (id.isNotBlank()) {
                        val obj = JSONObject().put("id", id).put("remember", remember)
                        if (remember) obj.put("password", pw)
                        runCatching { secure.write(LOCAL_SCHOOL_KEY, obj) }
                        migratedAny = true
                    }
                }
            }
            // Purge obsolete server JWT session so users never encounter token_revoked.
            runCatching { secure.remove(sessionKey(srv)) }
        }
        runCatching { secure.clearPrefix("session:") }

        if (mergedDone.isNotEmpty()) {
            localDoc.put("done", JSONArray(mergedDone.toList()))
            migratedAny = true
        }
        if (migratedAny) {
            localDoc.put("onboarded", true)
            localDoc.put("planSummary", computeLocalPlanSummary(rows(localDoc, "plans")))
            runCatching { secure.writeCache(LOCAL_DATA_SCOPE, localDoc) }
            if (calItems.isNotEmpty()) {
                runCatching { secure.writeCache(LOCAL_CALENDAR_KEY, localCalDoc.put("items", JSONArray(calItems))) }
            }
        }
        prefs.edit().putInt("localMigrationVersion", 1).commit()
    }

    fun close() {
        val toClose: CampusRouteObserver? = synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            synchronized(routeLock) {
                inForeground = false
                if (countedForeground) {
                    countedForeground = false
                    activeForegroundCount.decrementAndGet()
                }
                routeStartJob?.cancel()
                routeStartJob = null
                routeRecoveryJob?.cancel()
                routeRecoveryJob = null
                routeCollectJob?.cancel()
                routeCollectJob = null
                activeAutoSyncJob?.cancel()
                activeAutoSyncJob = null
                probeJob?.cancel()
                probeJob = null
                probeJobRevision = -1L
                routeObserver.also { routeObserver = null }
            }
        }
        if (toClose != null) {
            cleanupScope.launch { runCatching { toClose.close() } }
        }
        updater.close()
        jobs.cancel()
        api.close()
    }

    // -------------------------------------------------------------------------
    // Internal State & Persistence Helpers
    // -------------------------------------------------------------------------

    private fun requireOnlineBuild() {
        if (BuildConfig.LOCAL_PREVIEW) {
            throw NativeApiError("preview_offline", 0, "本地预览版不连接校园账号或在线服务。")
        }
    }

    private suspend fun requestPublic(
        owner: NativeSession,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
    ): JSONObject {
        requireOnlineBuild()
        ensureCurrent(owner)
        return api.request(owner, path, method, body).also { ensureCurrent(owner) }
    }

    private fun configuredServer(): String = try {
        configuredServerForTests ?: app.assets.open("native-config.json").bufferedReader(Charsets.UTF_8)
            .use { JSONObject(it.readText()).optString("server") }
    } catch (_: Exception) { "" }

    private fun legacyServer(): String = try {
        legacyServerForTests ?: configuredServerForTests ?: app.assets.open("native-config.json").bufferedReader(Charsets.UTF_8)
            .use { JSONObject(it.readText()).optString("legacyServer") }
    } catch (_: Exception) { "" }

    private fun initialState(): NativeState {
        // Keep the preview off the live update channel and skip all account migrations.
        if (BuildConfig.LOCAL_PREVIEW) return loadLocalVault("")
        val configured = try {
            NativeApi.normalizeServer(configuredServer()).takeIf { it.isNotBlank() }
                ?: throw NativeApiError("server_required")
        } catch (_: Exception) {
            return appearanceState("").copy(
                user = localUserObject(emptySet()),
                error = "公共服务配置缺失，离线本地功能仍可正常使用",
            )
        }
        val previous = try { NativeApi.normalizeServer(prefs.getString("server", "").orEmpty()) }
            catch (_: Exception) { "" }
        if (previous != configured) {
            runCatching { prefs.edit().putString("server", configured).commit() }
        }
        migrateV1ToLocalIfNeeded(configured, previous)
        return loadLocalVault(configured)
    }

    private fun loadLocalVault(server: String): NativeState {
        raw = JSONObject()
        val base = appearanceState(server).copy(
            campusNetwork = CampusNetworkSnapshot(
                deferredSources = deferredStore.read(),
                breakerOpenReasons = reloginBreaker.openReasons(),
            ),
        )
        return try {
            val saved = secure.readCache(LOCAL_DATA_SCOPE)
            raw = if (BuildConfig.LOCAL_PREVIEW) {
                LocalPreviewData.document(saved, previewAnchorDate, ::readPreviewTemplate)
            } else saved ?: JSONObject()
            withLocalCredentials(present(base, raw))
        } catch (error: Exception) {
            base.copy(user = localUserObject(emptySet()), error = message(error), onboarded = BuildConfig.LOCAL_PREVIEW)
        }
    }

    private fun appearanceState(server: String) = NativeState(
        server = server,
        token = null,
        theme = prefs.getString("theme", "system")?.takeIf { it in setOf("system", "light", "dark") } ?: "system",
        palette = normalizeNativePalette(prefs.getString("palette", NATIVE_DEFAULT_PALETTE)),
        style = normalizeNativeStyle(prefs.getString("style", NATIVE_DEFAULT_STYLE)),
        hapticStrength = prefs.getInt("strength", 100).coerceIn(0, 100),
    )

    private fun withLocalCredentials(base: NativeState): NativeState {
        if (BuildConfig.LOCAL_PREVIEW) return base
        val savedSchool = runCatching { secure.read(LOCAL_SCHOOL_KEY) }.getOrNull()
        val savedMed = runCatching { secure.read(LOCAL_MED_SESSION_KEY) }.getOrNull()
        val medToken = savedMed?.optString("token")?.takeIf { it.isNotBlank() }
        return base.copy(
            schoolId = savedSchool?.optString("id").orEmpty(),
            rememberSchool = savedSchool?.optBoolean("remember") == true &&
                savedSchool.optString("password").isNotEmpty(),
            medLinked = medToken != null,
            medUsername = savedMed?.optString("username").orEmpty(),
            medName = savedMed?.optString("name").orEmpty(),
        )
    }

    private fun present(base: NativeState, data: JSONObject): NativeState {
        if (base.preview) {
            return base.copy(
                token = null,
                user = null,
                sample = true,
                onboarded = true,
                timetable = data.optJSONObject("timetable"),
                tasks = rows(data, "tasks"),
                exams = rows(data, "exams"),
                grades = rows(data, "grades"),
                notices = rows(data, "notices"),
                plans = rows(data, "plans"),
                planSummary = data.optJSONObject("planSummary") ?: emptySummary(),
                sources = rows(data, "sources"),
                done = stringSet(data.optJSONArray("done")),
                syncedAt = null,
            )
        }
        val (activeSource, activeTimetable, availableSources) = selectActiveTimetable(data)
        val boundSources = stringSet(data.optJSONArray("boundSources")).toMutableSet()
        if (availableSources.contains("manual")) boundSources += "manual"
        val plans = rows(data, "plans")
        val planSummary = computeLocalPlanSummary(plans)
        val manualMeta = data.optJSONObject("manualMeta")
        val ownTimetable = (activeTimetable?.optJSONArray("courses")?.length() ?: 0) > 0
        val onboarded = data.optBoolean("onboarded", false) || ownTimetable || boundSources.isNotEmpty()
        return base.copy(
            token = null,
            user = localUserObject(boundSources),
            sample = false,
            onboarded = onboarded,
            boundSources = boundSources,
            availableTimetableSources = availableSources,
            activeTimetableSource = activeSource,
            timetable = activeTimetable,
            tasks = rows(data, "tasks"),
            exams = rows(data, "exams"),
            grades = rows(data, "grades"),
            notices = rows(data, "notices"),
            plans = plans,
            planSummary = planSummary,
            sources = rows(data, "sources"),
            done = stringSet(data.optJSONArray("done")),
            manualSchool = manualMeta?.optString("school")?.takeIf { it.isNotBlank() },
            manualSemester = manualMeta?.optString("semester")?.takeIf { it.isNotBlank() },
            syncedAt = if (data.has("syncedAt") && !data.isNull("syncedAt")) data.optLong("syncedAt") else null,
        )
    }

    private fun readPreviewTemplate(): JSONObject = try {
        app.assets.open("native-preview.json").bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    } catch (_: Exception) {
        throw NativeApiError("preview_unavailable", 0, "示例数据未能读取，请重新打开应用后再试。")
    }

    private fun previewData(): JSONObject {
        val data = readPreviewTemplate()
        val zone = ZoneId.of("Asia/Shanghai")
        val generated = data.optLong("generatedAt", System.currentTimeMillis())
        val shift = ChronoUnit.DAYS.between(Instant.ofEpochMilli(generated).atZone(zone).toLocalDate(), LocalDate.now(zone))
        if (shift != 0L) {
            for ((key, field) in listOf("tasks" to "due_at", "notices" to "published_at")) {
                for (row in rows(data, key)) {
                    val value = row.optString(field)
                    if (value.length >= 10) try {
                        row.put(field, LocalDate.parse(value.take(10)).plusDays(shift).toString() + value.drop(10))
                    } catch (_: Exception) {
                        /* Keep unparseable text intact. */
                    }
                    if (key == "tasks" && !row.isNull("dueMs") && row.has("dueMs")) {
                        row.put("dueMs", row.optLong("dueMs") + shift * 86_400_000)
                    }
                }
            }
        }
        return data
    }

    private fun commit(
        owner: NativeSession,
        next: JSONObject,
        error: String? = state.value.error,
        mode: String = state.value.mode,
        requirePersistence: Boolean = false,
    ) {
        ensureCurrent(owner)
        if (next.toString() == raw.toString() && error == state.value.error && mode == state.value.mode) return
        var problem = error
        if (!state.value.preview) {
            assertBackgroundWriteAllowed()
            try {
                secure.writeCache(LOCAL_DATA_SCOPE, next)
                markBackgroundStorageMutation()
            } catch (failure: Exception) {
                // A queued edit has a visible failure callback. Keep the last durable
                // state so a retry is not mistaken for an already completed task.
                if (requirePersistence) throw failure
                problem = "本机加密数据未能保存：${message(failure)}"
            }
        }
        raw = next
        mutableState.value = withLocalCredentials(present(state.value.copy(mode = mode, error = problem), raw))
    }

    private fun putSourceTimetable(doc: JSONObject, source: String, timetable: JSONObject, prefer: Boolean) {
        val map = doc.optJSONObject("timetables")?.let(::copy) ?: JSONObject()
        map.put(source, copy(timetable))
        doc.put("timetables", map)
        val times = doc.optJSONObject("timetableUpdatedAt")?.let(::copy) ?: JSONObject()
        times.put(source, System.currentTimeMillis())
        doc.put("timetableUpdatedAt", times)
        if (prefer || !doc.has("preferredTimetableSource")) {
            doc.put("preferredTimetableSource", source)
        }
    }

    private fun updateSourceEntry(
        doc: JSONObject,
        source: String,
        state: String,
        code: Int,
        failureKind: String = "",
        reachability: String = "",
    ) {
        upsertSourceStatusEntry(
            doc = doc,
            source = source,
            state = state,
            code = code,
            nowSec = clockMs() / 1000.0,
            failureKind = failureKind,
            reachability = reachability,
        )
    }

    private fun recordSourceStatus(
        owner: NativeSession,
        source: String,
        state: String,
        code: Int,
        failureKind: String = "",
        reachability: String = "",
    ) {
        synchronized(lock) {
            if (!isCurrent(owner)) return
            val next = copyRawLocked()
            updateSourceEntry(next, source, state, code, failureKind = failureKind, reachability = reachability)
            commit(owner, next)
        }
    }

    private fun guardedPersistence(key: String): CampusJsonPersistence {
        val base = SecureStorageJsonPersistence(secure, key)
        if (!isBackgroundWorker) return base
        return object : CampusJsonPersistence {
            override fun read(): JSONObject? = base.read()
            override fun write(value: JSONObject) {
                assertBackgroundWriteAllowed()
                base.write(value)
                markBackgroundStorageMutation()
            }
            override fun remove() {
                assertBackgroundWriteAllowed()
                base.remove()
                markBackgroundStorageMutation()
            }
        }
    }

    private fun assertBackgroundWriteAllowed() {
        if (isBackgroundWorker && activeForegroundCount.get() > 0) {
            throw CancellationException("Foreground active; aborting background storage write")
        }
    }

    private fun markBackgroundStorageMutation() {
        if (isBackgroundWorker) {
            storageMutationEpoch.incrementAndGet()
        }
    }

    private fun readCookieSessionsLocked(): JSONObject =
        runCatching { secure.read(LOCAL_COOKIES_KEY) }.getOrNull() ?: JSONObject()

    private fun readCookieSession(service: String): JSONObject? = synchronized(cookieSessionsLock) {
        readCookieSessionsLocked().optJSONObject(service)?.let(::copy)
    }

    private fun updateCookieSession(service: String, sessionJson: JSONObject) = synchronized(cookieSessionsLock) {
        assertBackgroundWriteAllowed()
        val current = readCookieSessionsLocked()
        current.put(service, copy(sessionJson))
        secure.write(LOCAL_COOKIES_KEY, current)
        markBackgroundStorageMutation()
    }

    private fun clearCookieSessionsLocked() = synchronized(cookieSessionsLock) {
        secure.remove(LOCAL_COOKIES_KEY)
    }

    private fun session(): NativeSession = synchronized(lock) {
        if (closed) throw NativeApiError("store_closed", 0, "页面已经关闭")
        NativeSession(state.value.server, generation)
    }

    private fun isCurrent(owner: NativeSession) =
        !closed && owner.generation == generation && owner.server == state.value.server

    private fun ensureCurrent(owner: NativeSession) = synchronized(lock) {
        if (!isCurrent(owner)) throw NativeApiError("session_changed", 0, "状态已切换，请重试")
    }

    private fun update(owner: NativeSession, transform: (NativeState) -> NativeState) = synchronized(lock) {
        if (isCurrent(owner)) mutableState.value = transform(state.value)
    }

    private fun setError(error: String) {
        synchronized(lock) { mutableState.value = state.value.copy(error = error) }
    }

    private fun flattenFeed(items: JSONArray, notice: Boolean): List<JSONObject> = (0 until items.length()).map { index ->
        val item = items.optJSONObject(index) ?: throw invalidResponse("通知响应包含无效记录")
        val detail = item.optJSONObject("detail") ?: JSONObject()
        copy(detail)
            .put("id", item.opt("id")?.toString() ?: "")
            .put("title", item.optString("title"))
            .put("source", item.optString("source").ifBlank { "public" })
            .also { row ->
                if (notice) {
                    val seen = item.optDouble("updated_at", Double.NaN)
                    row.put("seenMs", if (seen.isFinite()) seen * 1000 else JSONObject.NULL)
                }
            }
    }

    private fun toApiError(error: Throwable): NativeApiError = when (error) {
        is NativeApiError -> error
        is CampusRouteChangedException -> NativeApiError(
            code = "route_changed",
            status = 0,
            detail = "网络刚刚切换，已安全中止旧连接，请稍后重试。",
            failureKind = CampusFailureKind.UNKNOWN,
            cause = error,
        )
        is LocalSchoolError -> NativeApiError(
            code = error.code,
            status = error.httpStatus,
            detail = error.detail,
            failureKind = error.failureKind,
            cause = error,
        )
        else -> NativeApiError(
            code = "network",
            status = 0,
            detail = formatLocalError(error),
            failureKind = CampusNetworkTransport.inferFailureKind("", 0, error),
            cause = error,
        )
    }

    private fun stateFromError(error: Throwable): String {
        if (error is LocalSchoolError &&
            error.failureKind != CampusFailureKind.UNKNOWN &&
            error.failureKind != CampusFailureKind.NONE
        ) {
            return stateForFailureKind(error.failureKind, error.code)
        }
        return when ((error as? LocalSchoolError)?.code ?: (error as? NativeApiError)?.code) {
            "login_expired", "needs_login", "session_invalid", "med_expired",
            "invalid_credentials", "bad_credentials", "login_rejected",
            "captcha_required", "totp_required", "interaction_required", "cas_captcha",
            "circuit_open", "authentication_identity_mismatch" -> "need_login"
            "source_unavailable", "request_timeout", "request_deadline",
            "network_error", "network", "timeout", "med_unreachable",
            "offline", "captive_portal", "fake_ip_proxy", "dns_error", "tls_error", "rate_limited" -> "maintenance"
            else -> "failed"
        }
    }

    private fun codeFromError(error: Throwable): Int = codeFromState(stateFromError(error))

    private fun codeFromState(state: String): Int = when (state) {
        "need_login" -> 3
        "maintenance" -> 2
        else -> 1
    }

    private fun localUserObject(bound: Set<String>): JSONObject = JSONObject()
        .put("id", "local")
        .put("local", true)
        .put("bound", JSONArray(bound.toList()))

    private fun tokenSubject(token: String): String? = try {
        JSONObject(String(Base64.decode(token.split('.')[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8))
            .optString("sub").takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun legacyValue(values: JSONObject, key: String): String = values.opt(key) as? String ?: ""
    private fun sessionKey(server: String) = "session:${hash(server)}"
    private fun schoolKey(server: String, uid: String) = "school:${hash(accountScope(server, uid))}"
    private fun accountScope(server: String, uid: String) = "$server\n$uid"
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun rows(data: JSONObject, key: String): List<JSONObject> = data.optJSONArray(key)?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } } ?: emptyList()
    private fun stringSet(array: JSONArray?) = if (array == null) emptySet() else (0 until array.length()).mapNotNull { array.optString(it).takeIf { value -> value.isNotBlank() } }.toSet()
    private fun copy(value: JSONObject) = JSONObject(value.toString())
    private fun message(error: Throwable) = formatLocalError(error)
    private fun invalidResponse(detail: String) = NativeApiError("invalid_response", 0, detail)
    private fun emptySummary() = JSONObject().put("today_total", 0).put("today_done", 0).put("today_open", 0).put("overdue", 0).put("upcoming", JSONArray())

    companion object {
        const val DIRECT_PROXY_RULE = "DOMAIN-SUFFIX,stu.edu.cn,DIRECT"
        const val WEBVPN_URL = "https://webvpn.stu.edu.cn/"

        internal const val LOCAL_DATA_SCOPE = "local-v1:data"
        internal const val LOCAL_CALENDAR_KEY = "calendar-v1:local"
        internal const val LOCAL_SCHOOL_KEY = "local:school"
        internal const val LOCAL_COOKIES_KEY = "local:cookies"
        internal const val LOCAL_MED_SESSION_KEY = "local:med"
        private const val ROUTE_RECOVERY_DEBOUNCE_MS = 2_000L
        private const val KNOWN_PROBE_TTL_MS = 120_000L
        private val PLAN_MUTABLE_KEYS = listOf("date", "title", "note", "start", "end", "done", "priority", "sort")
        private val activeForegroundCount = AtomicInteger(0)
        private val backgroundSyncLock = Mutex()
        private val backgroundCatchUpJob = AtomicReference<Job?>(null)
        private val storageMutationEpoch = AtomicLong(0L)
        private val cookieSessionsLock = Any()
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun currentStorageMutationEpoch(): Long = storageMutationEpoch.get()
        internal fun notifyExternalStorageMutation(): Long = storageMutationEpoch.incrementAndGet()

        internal fun sameRouteProperties(a: CampusRouteSnapshot, b: CampusRouteSnapshot): Boolean =
            a.transport == b.transport &&
                a.networkHandle == b.networkHandle &&
                a.captivePortal == b.captivePortal &&
                a.blocked == b.blocked &&
                a.hasHttpProxy == b.hasHttpProxy &&
                a.privateDnsActive == b.privateDnsActive

        internal data class RouteTransitionDecision(
            val isRealRouteChange: Boolean,
            val nextEnvironment: CampusEnvironment,
            val shouldScheduleRecovery: Boolean,
        )

        internal fun resolveRouteTransition(
            prevRevision: Long,
            currentEnvironment: CampusEnvironment,
            snap: CampusRouteSnapshot,
            initial: Boolean,
            forceRealChange: Boolean,
            inForeground: Boolean,
        ): RouteTransitionDecision {
            val isRealChange = forceRealChange || (prevRevision >= 0L && !initial)
            val nextEnv = when {
                snap.transport == CampusTransport.OFFLINE || snap.blocked -> CampusEnvironment.OFFLINE
                snap.captivePortal -> CampusEnvironment.CAMPUS_PRE_PORTAL
                isRealChange -> CampusEnvironment.UNKNOWN
                else -> currentEnvironment
            }
            return RouteTransitionDecision(
                isRealRouteChange = isRealChange,
                nextEnvironment = nextEnv,
                shouldScheduleRecovery = isRealChange && inForeground && snap.isUsableForProbe,
            )
        }

        /**
         * Bounded, zero-notification opportunistic catch-up invoked by [CampusSyncJobService].
         *
         * Coordinates with any live foreground [NativeStore] via [activeForegroundCount],
         * [backgroundSyncLock], [backgroundCatchUpJob], and [storageMutationEpoch] so foreground
         * resume cancels in-flight background work and reloads any persisted mutations before writing.
         */
        suspend fun runBackgroundCatchUp(context: Context): Boolean = withContext(Dispatchers.IO) {
            if (BuildConfig.LOCAL_PREVIEW || activeForegroundCount.get() > 0) return@withContext false
            val currentJob = currentCoroutineContext()[Job]
            backgroundSyncLock.withLock {
                if (activeForegroundCount.get() > 0) return@withLock false
                backgroundCatchUpJob.set(currentJob)
                val app = context.applicationContext
                val store = NativeStore(app, autoStartInitRefresh = false, isBackgroundWorker = true)
                val observer = AndroidCampusRouteObserver(app)
                try {
                    currentCoroutineContext().ensureActive()
                    val deferred = store.deferredSources()
                    if (deferred.isEmpty()) {
                        CampusSyncScheduler.cancel(app)
                        return@withLock false
                    }
                    val eligible = CampusSyncScheduler.filterSourcesForBackgroundCatchUp(deferred, store.clockMs())
                    if (eligible.isEmpty()) return@withLock false

                    val route = observer.capture()
                    if (!route.isUsableForProbe) return@withLock false
                    LocalSchoolHttp.onRouteRevisionChanged(route.revision)

                    val probeTargets = eligible.mapTo(linkedSetOf()) { src ->
                        if (src == "med") CampusProbeReport.SOURCE_MED_JW else src
                    }
                    val report = try {
                        store.networkProbe.probe(observer, force = false, targets = probeTargets)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: CampusRouteChangedException) {
                        return@withLock false
                    } catch (_: Exception) {
                        return@withLock false
                    }

                    currentCoroutineContext().ensureActive()
                    if (activeForegroundCount.get() > 0) return@withLock false

                    if (report.environment in setOf(
                            CampusEnvironment.OFFLINE,
                            CampusEnvironment.CAMPUS_PRE_PORTAL,
                            CampusEnvironment.PROXY_OR_VPN_INTERFERED,
                            CampusEnvironment.LIMITED_OR_UNREACHABLE,
                        )
                    ) {
                        return@withLock false
                    }

                    val reachableTargets = eligible.filterTo(linkedSetOf()) { src ->
                        val reach = report.outcomeFor(src)?.reachability
                        reach == null || reach == SourceReachability.REACHABLE || reach == SourceReachability.UNKNOWN
                    }
                    if (reachableTargets.isEmpty()) return@withLock false

                    val effectiveRevision = report.route.revision
                    LocalSchoolHttp.onRouteRevisionChanged(effectiveRevision)
                    val owner = store.session()
                    store.applyProbeReport(owner, report)
                    synchronized(store.routeLock) {
                        store.routeObserver = observer
                        store.observedObserverRevision = effectiveRevision
                    }
                    val beforeDeferred = store.deferredSources()
                    try {
                        currentCoroutineContext().ensureActive()
                        if (activeForegroundCount.get() > 0) return@withLock false
                        store.synchronizeLocalSources(
                            owner = owner,
                            force = false,
                            quiet = true,
                            expectedRouteRevision = effectiveRevision,
                            onlySources = reachableTargets,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: CampusRouteChangedException) {
                        return@withLock false
                    } catch (_: Exception) {
                        // Silent background catch-up swallows transient errors cleanly.
                    } finally {
                        synchronized(store.routeLock) {
                            if (store.routeObserver === observer) store.routeObserver = null
                        }
                    }
                    val afterDeferred = store.deferredSources()
                    if (afterDeferred.isEmpty()) {
                        CampusSyncScheduler.cancel(app)
                    }
                    afterDeferred.size < beforeDeferred.size
                } finally {
                    backgroundCatchUpJob.compareAndSet(currentJob, null)
                    runCatching { observer.close() }
                    store.close()
                }
            }
        }
    }
}

/** Pure helper: merges a finished [CampusProbeReport] unless superseded by a newer route revision. */
internal fun applyProbeReportToSnapshot(
    current: CampusNetworkSnapshot,
    report: CampusProbeReport,
    lastObservedRouteRevision: Long,
    newerProbeActive: Boolean,
    deferredSources: Set<String>,
    breakerOpenReasons: Map<String, String>,
): CampusNetworkSnapshot {
    if (report.route.revision < lastObservedRouteRevision) {
        return current
    }
    return current.copy(
        environment = report.environment,
        route = report.route,
        fakeIpSuspected = report.fakeIpSuspected,
        campusIntranetReachable = report.campusIntranetReachable,
        sources = report.sources,
        checkedAtMs = report.checkedAtMs,
        probing = newerProbeActive,
        deferredSources = deferredSources,
        breakerOpenReasons = breakerOpenReasons,
    )
}

/** Pure helper: updates a `sources[]` entry while preserving `lastSuccessAt` (and `at`) across failures. */
internal fun upsertSourceStatusEntry(
    doc: JSONObject,
    source: String,
    state: String,
    code: Int,
    nowSec: Double = System.currentTimeMillis() / 1000.0,
    failureKind: String = "",
    reachability: String = "",
) {
    val existingRows = doc.optJSONArray("sources")?.let { arr ->
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    } ?: emptyList()
    val previous = existingRows.firstOrNull { it.optString("source") == source }
    val prevSuccessAt = previous?.let { prev ->
        val explicit = prev.optDouble("lastSuccessAt", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        if (explicit != null) {
            explicit
        } else if (prev.optInt("code", -1) == 0 || prev.optString("state") == "ok") {
            prev.optDouble("at", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        } else {
            null
        }
    }
    val nextSuccessAt = if (code == 0) nowSec else prevSuccessAt
    val resolvedFailureKind = if (code == 0) "" else failureKind
    val resolvedReachability = when {
        reachability.isNotBlank() -> reachability
        code == 0 -> SourceReachability.REACHABLE.name
        state == "need_login" -> SourceReachability.REACHABLE.name
        resolvedFailureKind == CampusFailureKind.UNAVAILABLE.name -> SourceReachability.MAINTENANCE.name
        resolvedFailureKind in setOf(
            CampusFailureKind.OFFLINE.name,
            CampusFailureKind.CAPTIVE_PORTAL.name,
            CampusFailureKind.FAKE_IP_PROXY.name,
            CampusFailureKind.DNS.name,
            CampusFailureKind.TLS.name,
            CampusFailureKind.CONNECTION.name,
            CampusFailureKind.TIMEOUT.name,
        ) -> SourceReachability.UNREACHABLE.name
        else -> previous?.optString("reachability", "").orEmpty()
    }
    val updated = StatusSource(
        source = source,
        state = state,
        code = code,
        at = nextSuccessAt,
        lastSuccessAt = nextSuccessAt,
        lastCheckedAt = nowSec,
        failureKind = resolvedFailureKind,
        reachability = resolvedReachability,
    ).toJson()

    val kept = existingRows.filterNot { it.optString("source") == source }.toMutableList()
    kept.add(updated)
    doc.put("sources", JSONArray(kept))
}

/** Pure helper: determines whether [source] needs syncing based on `lastSuccessAt` and deferred queue. */
internal fun sourceNeedsSyncByTimestamps(
    doc: JSONObject,
    source: String,
    nowMs: Long,
    deferredSources: Set<String> = emptySet(),
    minSuccessAgeMs: Long = 60_000L,
): Boolean {
    if (source in deferredSources) return true
    val entry = doc.optJSONArray("sources")?.let { arr ->
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .firstOrNull { it.optString("source") == source }
    } ?: return true
    val successSec = StatusSource.fromJson(entry).lastSuccessAt ?: return true
    return nowMs - (successSec * 1000.0).toLong() > minSuccessAgeMs
}

/** Pure helper: determines whether automatic resume sync should touch bound local school sources. */
internal fun shouldAutoSyncLocalSources(
    doc: JSONObject,
    nowMs: Long,
    deferredSources: Set<String> = emptySet(),
    staleThresholdMs: Long = 30 * 60_000L,
): Boolean {
    val boundArr = doc.optJSONArray("boundSources")
    val bound = if (boundArr == null) {
        emptyList()
    } else {
        (0 until boundArr.length())
            .mapNotNull { boundArr.optString(it).takeIf { s -> s.isNotBlank() } }
            .filter { it in CampusDeferredSyncStore.SYNCABLE_SOURCES }
    }
    if (bound.isEmpty()) return false
    if (bound.any { it in deferredSources }) return true
    val timetables = doc.optJSONObject("timetables")
    if ("jw" in bound && (timetables?.optJSONObject("jw")?.optJSONArray("courses")?.length() ?: 0) == 0) {
        return true
    }
    val bySource = (doc.optJSONArray("sources")?.let { arr ->
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    } ?: emptyList()).associateBy { it.optString("source") }
    return bound.any { src ->
        val entry = bySource[src] ?: return@any true
        val successSec = StatusSource.fromJson(entry).lastSuccessAt
        successSec == null || nowMs - (successSec * 1000.0).toLong() > staleThresholdMs
    }
}

/** Outcome of executing a single breaker-guarded local source sync (`jw` or `mystu`). */
internal data class SourceSyncExecutionOutcome(
    val synced: Boolean,
    val deferred: Boolean,
    val routeChanged: Boolean = false,
    val recordedState: String? = null,
    val recordedCode: Int = 0,
    val failureKind: CampusFailureKind = CampusFailureKind.NONE,
    val reachability: SourceReachability = SourceReachability.UNKNOWN,
    val error: Exception? = null,
)

/**
 * Pure coordination logic shared by `NativeStore.syncJwWithAutoRelogin` and
 * `NativeStore.syncMyStuWithAutoRelogin`:
 * - Short-circuits immediately on `OFFLINE` / `blocked` / `captivePortal` routes.
 * - Short-circuits immediately when `probeSession` returns [SessionProbeStatus.MAINTENANCE]
 *   (no double-hit into full sync and no auto-relogin).
 * - Guards auto-relogin with [CampusAutoReloginBreaker].
 * - Discards stale work cleanly when [CampusRouteChangedException] is thrown mid-flight without
 *   overwriting local state or tripping the circuit breaker.
 */
internal suspend fun <T> executeBreakerGuardedSourceSync(
    source: String,
    host: String,
    route: CampusRouteSnapshot,
    routeGuard: (() -> Unit)?,
    breaker: CampusAutoReloginBreaker,
    fakeIpSuspected: Boolean,
    knownProbeOutcome: SourceProbeOutcome?,
    initialSession: JSONObject?,
    savedCredentials: Pair<String, String>?,
    probeSession: suspend (JSONObject, (() -> Unit)?) -> SessionProbeStatus,
    login: suspend (String, String, (() -> Unit)?) -> JSONObject,
    sync: suspend (JSONObject, (() -> Unit)?) -> Pair<JSONObject, T>,
    persistSession: (JSONObject) -> Unit,
    onSynced: (T) -> Unit,
    isExpiredError: (LocalSchoolError) -> Boolean,
    coreReachableOnRoute: Boolean = false,
): SourceSyncExecutionOutcome {
    try {
        routeGuard?.invoke()
    } catch (_: CampusRouteChangedException) {
        return SourceSyncExecutionOutcome(synced = false, deferred = true, routeChanged = true)
    }

    if (route.transport == CampusTransport.OFFLINE || route.blocked) {
        val detail = if (route.blocked) "当前系统网络受限，稍后自动重试。" else "当前设备未联网，已缓存的课表仍可离线查看。"
        return SourceSyncExecutionOutcome(
            synced = false,
            deferred = true,
            recordedState = "maintenance",
            recordedCode = 2,
            failureKind = CampusFailureKind.OFFLINE,
            reachability = SourceReachability.UNREACHABLE,
            error = LocalSchoolError("offline", detail, source, failureKind = CampusFailureKind.OFFLINE),
        )
    }
    if (route.captivePortal) {
        return SourceSyncExecutionOutcome(
            synced = false,
            deferred = true,
            recordedState = "maintenance",
            recordedCode = 2,
            failureKind = CampusFailureKind.CAPTIVE_PORTAL,
            reachability = SourceReachability.UNREACHABLE,
            error = LocalSchoolError(
                "captive_portal",
                "当前校园 Wi-Fi 尚未完成上网认证，请先完成入网认证。",
                source,
                failureKind = CampusFailureKind.CAPTIVE_PORTAL,
            ),
        )
    }

    // Short-circuit immediately when an anonymous probe on the exact same route revision already
    // observed this source in MAINTENANCE (e.g. JW `test.htmlx` closure), avoiding unnecessary
    // session probes, auto-relogin attempts, or breaker trips.
    if (knownProbeOutcome != null &&
        knownProbeOutcome.routeRevision == route.revision &&
        knownProbeOutcome.reachability == SourceReachability.MAINTENANCE
    ) {
        val kind = knownProbeOutcome.failureKind.takeIf { it != CampusFailureKind.NONE }
            ?: CampusFailureKind.UNAVAILABLE
        val detail = knownProbeOutcome.detail.takeIf { it.isNotBlank() }
            ?: "学校系统暂时维护中，已缓存的数据仍可离线查看。"
        return SourceSyncExecutionOutcome(
            synced = false,
            deferred = true,
            recordedState = "maintenance",
            recordedCode = 2,
            failureKind = kind,
            reachability = SourceReachability.MAINTENANCE,
            error = LocalSchoolError(errorCodeForFailureKind(kind), detail, source, failureKind = kind),
        )
    }

    suspend fun attemptRelogin(): Pair<JSONObject?, SourceSyncExecutionOutcome?> {
        if (savedCredentials == null || savedCredentials.first.isBlank() || savedCredentials.second.isEmpty()) {
            val label = if (source == "jw") "教务" else "MySTU"
            return null to SourceSyncExecutionOutcome(
                synced = false,
                deferred = false,
                recordedState = "need_login",
                recordedCode = 3,
                failureKind = CampusFailureKind.LOGIN_EXPIRED,
                reachability = SourceReachability.REACHABLE,
                error = NativeApiError("login_expired", 401, "${label}本机登录会话已过期，请重新连接。"),
            )
        }
        val decision = breaker.canAttempt(
            source = source,
            route = route,
            fakeIpSuspected = fakeIpSuspected,
            coreReachableOnRoute = coreReachableOnRoute,
        )
        if (!decision.allowed) {
            return null to blockedReloginOutcome(source, decision, breaker.stateOf(source))
        }
        breaker.recordAttempt(source, route.revision)
        return try {
            val freshSession = login(savedCredentials.first, savedCredentials.second, routeGuard)
            currentCoroutineContext().ensureActive()
            routeGuard?.invoke()
            breaker.recordSuccess(source)
            persistSession(freshSession)
            freshSession to null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CampusRouteChangedException) {
            null to SourceSyncExecutionOutcome(synced = false, deferred = true, routeChanged = true)
        } catch (err: Exception) {
            val kind = resolveCampusFailureKind(err, host, fakeIpSuspected)
            val errCode = (err as? LocalSchoolError)?.code ?: (err as? NativeApiError)?.code ?: ""
            breaker.recordFailure(source, route.revision, kind, errCode)
            val isNeedLogin = kind == CampusFailureKind.LOGIN_EXPIRED ||
                CampusAutoReloginBreaker.shouldTripOpen(kind, errCode)
            val st = if (isNeedLogin) "need_login" else stateForFailureKind(kind, errCode)
            val deferred = !isNeedLogin &&
                (kind.isTransportFailure || kind == CampusFailureKind.UNAVAILABLE || kind == CampusFailureKind.RATE_LIMITED)
            null to SourceSyncExecutionOutcome(
                synced = false,
                deferred = deferred,
                recordedState = st,
                recordedCode = when (st) { "need_login" -> 3; "maintenance" -> 2; else -> 1 },
                failureKind = kind,
                reachability = reachabilityForFailure(kind, st),
                error = err,
            )
        }
    }

    var activeSession = initialSession
    var reloggedIn = false
    val probeStatus = if (activeSession == null) {
        SessionProbeStatus.EXPIRED
    } else {
        try {
            probeSession(activeSession, routeGuard)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CampusRouteChangedException) {
            return SourceSyncExecutionOutcome(synced = false, deferred = true, routeChanged = true)
        }
    }

    // Critical: when probeSession sees MAINTENANCE / transport unavailability, short-circuit
    // immediately without falling through to full sync or attempting auto-relogin.
    if (probeStatus == SessionProbeStatus.MAINTENANCE) {
        val kind = when {
            knownProbeOutcome != null &&
                knownProbeOutcome.routeRevision == route.revision &&
                knownProbeOutcome.reachability == SourceReachability.MAINTENANCE ->
                knownProbeOutcome.failureKind.takeIf { it != CampusFailureKind.NONE } ?: CampusFailureKind.UNAVAILABLE
            !coreReachableOnRoute && (fakeIpSuspected || CampusNetworkTransport.isFakeIpSuspected(host)) ->
                CampusFailureKind.FAKE_IP_PROXY
            knownProbeOutcome != null &&
                knownProbeOutcome.routeRevision == route.revision &&
                knownProbeOutcome.failureKind != CampusFailureKind.NONE ->
                knownProbeOutcome.failureKind
            else -> CampusFailureKind.UNAVAILABLE
        }
        val reach = if (kind == CampusFailureKind.UNAVAILABLE) {
            SourceReachability.MAINTENANCE
        } else {
            SourceReachability.UNREACHABLE
        }
        val errCode = errorCodeForFailureKind(kind)
        val detail = knownProbeOutcome?.detail?.takeIf { it.isNotBlank() }
            ?: "学校系统暂时不可达，已缓存的数据仍可离线查看。"
        return SourceSyncExecutionOutcome(
            synced = false,
            deferred = true,
            recordedState = "maintenance",
            recordedCode = 2,
            failureKind = kind,
            reachability = reach,
            error = LocalSchoolError(errCode, detail, source, failureKind = kind),
        )
    }

    if (probeStatus == SessionProbeStatus.EXPIRED) {
        val (fresh, failure) = attemptRelogin()
        if (failure != null) return failure
        activeSession = fresh
        reloggedIn = true
    }

    suspend fun runSyncOnce(sessionToUse: JSONObject): SourceSyncExecutionOutcome {
        val (updatedSession, payload) = sync(sessionToUse, routeGuard)
        currentCoroutineContext().ensureActive()
        routeGuard?.invoke()
        persistSession(updatedSession)
        onSynced(payload)
        breaker.recordSuccess(source)
        return SourceSyncExecutionOutcome(
            synced = true,
            deferred = false,
            recordedState = "ok",
            recordedCode = 0,
            failureKind = CampusFailureKind.NONE,
            reachability = SourceReachability.REACHABLE,
        )
    }

    val initialForSync = activeSession ?: return SourceSyncExecutionOutcome(
        synced = false,
        deferred = false,
        recordedState = "need_login",
        recordedCode = 3,
        failureKind = CampusFailureKind.LOGIN_EXPIRED,
        reachability = SourceReachability.REACHABLE,
    )

    return try {
        runSyncOnce(initialForSync)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: CampusRouteChangedException) {
        SourceSyncExecutionOutcome(synced = false, deferred = true, routeChanged = true)
    } catch (err: LocalSchoolError) {
        if (!reloggedIn && isExpiredError(err)) {
            val (fresh, failure) = attemptRelogin()
            if (failure != null) return failure
            val reloggedSession = fresh ?: return SourceSyncExecutionOutcome(
                synced = false,
                deferred = false,
                recordedState = "need_login",
                recordedCode = 3,
                failureKind = CampusFailureKind.LOGIN_EXPIRED,
                reachability = SourceReachability.REACHABLE,
            )
            try {
                runSyncOnce(reloggedSession)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: CampusRouteChangedException) {
                SourceSyncExecutionOutcome(synced = false, deferred = true, routeChanged = true)
            } catch (retryErr: Exception) {
                failureOutcomeFromException(source, host, fakeIpSuspected, retryErr)
            }
        } else {
            failureOutcomeFromException(source, host, fakeIpSuspected, err)
        }
    } catch (err: Exception) {
        failureOutcomeFromException(source, host, fakeIpSuspected, err)
    }
}

private fun blockedReloginOutcome(
    source: String,
    decision: CampusAutoReloginBreaker.Decision,
    circuitState: CampusAutoReloginBreaker.SourceCircuitState,
): SourceSyncExecutionOutcome = when (decision.blockReason) {
    CampusAutoReloginBreaker.BlockReason.CIRCUIT_OPEN -> {
        val kind = runCatching { CampusFailureKind.valueOf(circuitState.lastFailureKind) }
            .getOrDefault(CampusFailureKind.LOGIN_REJECTED)
        SourceSyncExecutionOutcome(
            synced = false,
            deferred = false,
            recordedState = "need_login",
            recordedCode = 3,
            failureKind = kind,
            reachability = SourceReachability.REACHABLE,
            error = LocalSchoolError("circuit_open", decision.detail, source, failureKind = kind),
        )
    }
    CampusAutoReloginBreaker.BlockReason.OFFLINE,
    CampusAutoReloginBreaker.BlockReason.ROUTE_BLOCKED,
    -> SourceSyncExecutionOutcome(
        synced = false,
        deferred = true,
        recordedState = "maintenance",
        recordedCode = 2,
        failureKind = CampusFailureKind.OFFLINE,
        reachability = SourceReachability.UNREACHABLE,
        error = LocalSchoolError("offline", decision.detail, source, failureKind = CampusFailureKind.OFFLINE),
    )
    CampusAutoReloginBreaker.BlockReason.CAPTIVE_PORTAL -> SourceSyncExecutionOutcome(
        synced = false,
        deferred = true,
        recordedState = "maintenance",
        recordedCode = 2,
        failureKind = CampusFailureKind.CAPTIVE_PORTAL,
        reachability = SourceReachability.UNREACHABLE,
        error = LocalSchoolError("captive_portal", decision.detail, source, failureKind = CampusFailureKind.CAPTIVE_PORTAL),
    )
    CampusAutoReloginBreaker.BlockReason.FAKE_IP_SUSPECTED -> SourceSyncExecutionOutcome(
        synced = false,
        deferred = true,
        recordedState = "maintenance",
        recordedCode = 2,
        failureKind = CampusFailureKind.FAKE_IP_PROXY,
        reachability = SourceReachability.UNREACHABLE,
        error = LocalSchoolError("fake_ip_proxy", decision.detail, source, failureKind = CampusFailureKind.FAKE_IP_PROXY),
    )
    else -> SourceSyncExecutionOutcome(
        synced = false,
        deferred = true,
        recordedState = "maintenance",
        recordedCode = 2,
        failureKind = CampusFailureKind.UNAVAILABLE,
        reachability = SourceReachability.UNKNOWN,
        error = LocalSchoolError("source_unavailable", decision.detail, source, failureKind = CampusFailureKind.UNAVAILABLE),
    )
}

private fun failureOutcomeFromException(
    source: String,
    host: String,
    fakeIpSuspected: Boolean,
    err: Exception,
): SourceSyncExecutionOutcome {
    val kind = resolveCampusFailureKind(err, host, fakeIpSuspected)
    val code = (err as? LocalSchoolError)?.code ?: (err as? NativeApiError)?.code ?: ""
    val st = stateForFailureKind(kind, code)
    val deferred = st == "maintenance" ||
        kind.isTransportFailure ||
        kind == CampusFailureKind.UNAVAILABLE ||
        kind == CampusFailureKind.RATE_LIMITED
    return SourceSyncExecutionOutcome(
        synced = false,
        deferred = deferred,
        recordedState = st,
        recordedCode = when (st) { "need_login" -> 3; "maintenance" -> 2; else -> 1 },
        failureKind = kind,
        reachability = reachabilityForFailure(kind, st),
        error = err,
    )
}

private fun resolveCampusFailureKind(
    error: Throwable,
    host: String = "",
    fakeIpSuspected: Boolean = false,
): CampusFailureKind {
    val raw = when (error) {
        is LocalSchoolError -> error.failureKind
        is NativeApiError -> CampusNetworkTransport.inferFailureKind(error.code, error.status, error.cause)
        else -> CampusNetworkTransport.inferFailureKind("", 0, error)
    }
    val fakeIp = fakeIpSuspected || (host.isNotBlank() && CampusNetworkTransport.isFakeIpSuspected(host))
    return if (fakeIp && raw.isTransportFailure) CampusFailureKind.FAKE_IP_PROXY else raw
}

private fun stateForFailureKind(kind: CampusFailureKind, code: String): String = when {
    kind == CampusFailureKind.LOGIN_EXPIRED ||
        kind == CampusFailureKind.LOGIN_REJECTED ||
        kind == CampusFailureKind.INTERACTION_REQUIRED ||
        code in setOf("circuit_open", "authentication_identity_mismatch", "identity_mismatch") -> "need_login"
    kind.isTransportFailure ||
        kind == CampusFailureKind.UNAVAILABLE ||
        kind == CampusFailureKind.RATE_LIMITED -> "maintenance"
    else -> "failed"
}

private fun reachabilityForFailure(kind: CampusFailureKind, state: String): SourceReachability = when {
    state == "need_login" -> SourceReachability.REACHABLE
    kind == CampusFailureKind.UNAVAILABLE -> SourceReachability.MAINTENANCE
    kind.isTransportFailure -> SourceReachability.UNREACHABLE
    else -> SourceReachability.UNKNOWN
}

private fun errorCodeForFailureKind(kind: CampusFailureKind): String = when (kind) {
    CampusFailureKind.OFFLINE -> "offline"
    CampusFailureKind.CAPTIVE_PORTAL -> "captive_portal"
    CampusFailureKind.FAKE_IP_PROXY -> "fake_ip_proxy"
    CampusFailureKind.DNS -> "dns_error"
    CampusFailureKind.TLS -> "tls_error"
    CampusFailureKind.TIMEOUT -> "request_timeout"
    CampusFailureKind.CONNECTION -> "network_error"
    CampusFailureKind.RATE_LIMITED -> "rate_limited"
    else -> "source_unavailable"
}

/** Pure helper: selects the active timetable from multi-source local vault (`manual`, `med`, `jw`). */
internal fun selectActiveTimetable(data: JSONObject): Triple<String?, JSONObject?, List<String>> {
    val map = data.optJSONObject("timetables")
    val ordered = listOf("jw", "med", "manual")
    val available = mutableListOf<String>()
    if (map != null) {
        for (src in ordered) {
            val doc = map.optJSONObject(src)
            if (doc != null && (doc.optJSONArray("courses")?.length() ?: 0) > 0) {
                available += src
            }
        }
    }
    if (available.isEmpty()) {
        val fallback = data.optJSONObject("timetable")
        if (fallback != null && (fallback.optJSONArray("courses")?.length() ?: 0) > 0) {
            return Triple("jw", fallback, listOf("jw"))
        }
        return Triple(null, null, emptyList())
    }
    val preferred = data.optString("preferredTimetableSource").takeIf { it in available }
    val chosen = preferred ?: run {
        val times = data.optJSONObject("timetableUpdatedAt")
        available.maxWithOrNull(
            compareBy<String> { times?.optLong(it, 0L) ?: 0L }
                .thenBy { when (it) { "manual" -> 3; "med" -> 2; else -> 1 } },
        ) ?: available.first()
    }
    return Triple(chosen, map?.optJSONObject(chosen), available)
}

/** Pure helper: creates a canonical local personal plan row with UUID and timestamps. */
internal fun normalizeLocalPlanRow(fields: JSONObject, defaultSort: Int = 0): JSONObject {
    val now = System.currentTimeMillis()
    val id = fields.optString("id").trim().ifBlank { "plan-${UUID.randomUUID()}" }
    return JSONObject()
        .put("id", id)
        .put("date", fields.optString("date").trim())
        .put("title", fields.optString("title").trim())
        .put("note", fields.optString("note").trim())
        .put("start", if (fields.has("start") && !fields.isNull("start")) fields.optString("start").trim() else JSONObject.NULL)
        .put("end", if (fields.has("end") && !fields.isNull("end")) fields.optString("end").trim() else JSONObject.NULL)
        .put("done", fields.optBoolean("done", false))
        .put("priority", fields.optInt("priority", 0).coerceIn(0, 2))
        .put("sort", if (fields.has("sort")) fields.optInt("sort", defaultSort) else defaultSort)
        .put("created_at", now)
        .put("updated_at", now)
}

/** Pure helper: computes today/overdue/upcoming plan counters locally without any backend round-trip. */
internal fun computeLocalPlanSummary(
    plans: List<JSONObject>,
    today: String = AcademicClock.moment().date,
): JSONObject {
    val todayRows = plans.filter { it.optString("date") == today }
    val todayDone = todayRows.count { it.optBoolean("done") }
    val overdue = plans.count { row ->
        val d = row.optString("date")
        !row.optBoolean("done") && d.isNotBlank() && d < today
    }
    val upcoming = plans.filter { row ->
        val d = row.optString("date")
        !row.optBoolean("done") && d.isNotBlank() && d > today
    }.sortedWith(compareBy<JSONObject> { it.optString("date") }.thenBy { it.optInt("sort", 0) })
        .take(5)
        .map { JSONObject(it.toString()) }
    return JSONObject()
        .put("today_total", todayRows.size)
        .put("today_done", todayDone)
        .put("today_open", todayRows.size - todayDone)
        .put("overdue", overdue)
        .put("upcoming", JSONArray(upcoming))
}

/**
 * Pure helper: builds a strictly whitelisted, zero-PII timetable snapshot for `POST /v1/public/export/today`.
 * Strips all non-timetable keys (student_id, email, name, tokens, cookies, etc.) and enforces size bounds.
 */
internal fun sanitizeTimetableForTodayExport(
    raw: JSONObject?,
    campus: String,
    semesterOverride: String? = null,
): JSONObject? {
    val doc = AcademicTimetable.normalize(raw) ?: return null
    val resolvedSemester = semesterOverride?.trim()?.takeIf { it.isNotBlank() } ?: doc.semester
    val resolvedCampus = when (campus.trim().lowercase(Locale.ROOT)) {
        "main", "jw" -> "main"
        "med" -> "med"
        else -> "manual"
    }
    val courses = JSONArray()
    for (course in doc.courses.take(80)) {
        val meetings = JSONArray()
        for (meeting in course.meetings.take(30)) {
            if (meeting.weekday !in 1..7 || meeting.weeks.isEmpty() || meeting.periods.isEmpty()) continue
            val m = JSONObject()
                .put("id", meeting.id)
                .put("weekday", meeting.weekday)
                .put("weeks", JSONArray(meeting.weeks))
                .put("periods", JSONArray(meeting.periods))
                .put("location", meeting.location)
                .put("teacher", meeting.teacher)
                .put("raw_time", meeting.rawTime)
            meetings.put(m)
        }
        if (meetings.length() == 0) continue
        courses.put(
            JSONObject()
                .put("id", course.id)
                .put("title", course.title)
                .put("course_code", course.code)
                .put("class_name", course.className)
                .put("teacher", course.teacher)
                .put("meetings", meetings),
        )
    }
    if (courses.length() == 0) return null
    return JSONObject().apply {
        put("semester", resolvedSemester)
        put("campus", resolvedCampus)
        if (!doc.checkedAt.isNullOrBlank()) put("checked_at", doc.checkedAt)
        put("courses", courses)
    }
}

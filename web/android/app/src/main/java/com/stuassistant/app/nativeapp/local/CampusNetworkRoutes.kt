package com.stuassistant.app.nativeapp.local

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.compose.runtime.Immutable
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Coarse transport class of the OS default route for this app. */
enum class CampusTransport {
    OFFLINE,
    WIFI,
    CELLULAR,
    VPN,
    ETHERNET,
    OTHER,
}

/**
 * Immutable snapshot of the OS default network route seen by this app.
 *
 * [revision] strictly increases process-wide whenever a routing-relevant property changes
 * (active network, transport, captive portal flag, routing link properties / proxy / private DNS,
 * or blocked state). [validated] is recorded only as an informational hint and NEVER triggers
 * revision bumps or gates intranet probes.
 */
@Immutable
data class CampusRouteSnapshot(
    val revision: Long,
    val transport: CampusTransport,
    val captivePortal: Boolean = false,
    val blocked: Boolean = false,
    val hasHttpProxy: Boolean = false,
    val privateDnsActive: Boolean = false,
    val validated: Boolean = false,
    val networkHandle: Long = 0L,
) {
    val isUsableForProbe: Boolean
        get() = transport != CampusTransport.OFFLINE && !blocked && !captivePortal
}

/** Thrown when the OS default route changes mid-flight so stale responses are discarded. */
class CampusRouteChangedException(
    message: String = "网络已切换，本次校园请求已取消。",
) : IOException(message)

/** Observes the OS default network for this app without ever binding a physical transport. */
interface CampusRouteObserver : AutoCloseable {
    val changes: StateFlow<CampusRouteSnapshot>
    fun capture(): CampusRouteSnapshot

    /** Returns a route guard bound to [expectedRevision] that throws [CampusRouteChangedException] on drift. */
    fun guardFor(expectedRevision: Long = capture().revision): () -> Unit = {
        if (changes.value.revision != expectedRevision || capture().revision != expectedRevision) {
            throw CampusRouteChangedException()
        }
    }
}

/** Normalized routing-impacting link key; ignores IPv6 SLAAC/DHCP/MTU churn. */
internal data class NormalizedLinkKey(
    val httpProxy: String?,
    val privateDnsActive: Boolean,
    val interfaceName: String?,
    val dnsServers: List<String>,
)

internal fun normalizeLinkKey(
    httpProxy: String?,
    privateDnsActive: Boolean,
    interfaceName: String?,
    dnsServers: List<String>,
): NormalizedLinkKey = NormalizedLinkKey(
    httpProxy = httpProxy?.takeIf { it.isNotBlank() },
    privateDnsActive = privateDnsActive,
    interfaceName = interfaceName?.takeIf { it.isNotBlank() },
    dnsServers = dnsServers.filter { it.isNotBlank() },
)

/**
 * Pure-Kotlin route fingerprint used by [CampusRouteTracker] so revision/stamp logic is JVM-testable.
 *
 * [validated] is intentionally excluded from [equals] and [hashCode]: it is kept informational on
 * [CampusRouteSnapshot] and must never trigger a route revision bump or probe cancellation when
 * Android flips `NET_CAPABILITY_VALIDATED` ~200-800ms after Wi-Fi/cellular attach.
 */
internal data class CampusRouteFingerprint(
    val networkKey: Any?,
    val transport: CampusTransport,
    val linkKey: Any?,
    val captivePortal: Boolean,
    val blocked: Boolean,
    val hasHttpProxy: Boolean,
    val privateDnsActive: Boolean,
    val validated: Boolean = false,
    val networkHandle: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CampusRouteFingerprint) return false
        return networkKey == other.networkKey &&
            transport == other.transport &&
            linkKey == other.linkKey &&
            captivePortal == other.captivePortal &&
            blocked == other.blocked &&
            hasHttpProxy == other.hasHttpProxy &&
            privateDnsActive == other.privateDnsActive &&
            networkHandle == other.networkHandle
    }

    override fun hashCode(): Int {
        var result = networkKey?.hashCode() ?: 0
        result = 31 * result + transport.hashCode()
        result = 31 * result + (linkKey?.hashCode() ?: 0)
        result = 31 * result + captivePortal.hashCode()
        result = 31 * result + blocked.hashCode()
        result = 31 * result + hasHttpProxy.hashCode()
        result = 31 * result + privateDnsActive.hashCode()
        result = 31 * result + networkHandle.hashCode()
        return result
    }
}

internal const val DEFAULT_LOST_OFFLINE_GRACE_MS = 300L

/**
 * Absorbs brief transient `onLost` gaps during Wi-Fi <-> Cellular handoff without delaying
 * [CampusRouteTracker.breakStamp] for in-flight HTTP guards.
 */
internal class CampusLostGraceController(
    private val scope: CoroutineScope,
    private val tracker: CampusRouteTracker,
    private val readRoute: () -> CampusRouteFingerprint,
    private val graceMs: Long = DEFAULT_LOST_OFFLINE_GRACE_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val lock = Any()
    private var pendingLostJob: Job? = null

    fun onLost(matchesCurrent: Boolean) {
        if (tracker.isClosed) return
        if (matchesCurrent) {
            tracker.breakStamp()
        }
        synchronized(lock) {
            if (tracker.isClosed) return
            pendingLostJob?.cancel()
            pendingLostJob = scope.launch {
                delayFn(graceMs)
                if (!tracker.isClosed) {
                    tracker.capture(readRoute)
                }
            }
        }
    }

    fun onImmediateChange(breakStamp: Boolean) {
        if (tracker.isClosed) return
        if (breakStamp) {
            tracker.breakStamp()
        }
        synchronized(lock) {
            pendingLostJob?.cancel()
            pendingLostJob = null
        }
        if (!tracker.isClosed) {
            scope.launch { tracker.capture(readRoute) }
        }
    }

    fun cancel() {
        synchronized(lock) {
            pendingLostJob?.cancel()
            pendingLostJob = null
        }
    }
}

/**
 * Thread-safe route revision & stamp state machine shared by [AndroidCampusRouteObserver] and JVM tests.
 *
 * - Revisions are allocated from a process-wide monotonic [AtomicLong] so recreating an observer
 *   across `onStop()` -> `onStart()` NEVER reuses an older revision number.
 * - [breakStamp] bumps [stampRevision] immediately without mutating [changes], so in-flight
 *   [guardFor] checks abort immediately while observers never receive a transient snapshot with
 *   stale transport / captivePortal flags.
 */
internal class CampusRouteTracker(
    private val onRouteChanged: (CampusRouteSnapshot) -> Unit = {},
) {
    private val lock = Any()
    private var closed = false
    private var current: CampusRouteFingerprint? = null
    private var lastNotifiedRevision: Long = 0L
    private val stampRevision = AtomicLong(0L)
    private val state = MutableStateFlow(CampusRouteSnapshot(revision = 0L, transport = CampusTransport.OTHER))
    val changes: StateFlow<CampusRouteSnapshot> = state.asStateFlow()

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun currentFingerprint(): CampusRouteFingerprint? = synchronized(lock) { current }

    fun currentStampRevision(): Long = stampRevision.get()

    /** Immediately invalidates any in-flight guard without publishing a stale snapshot onto [changes]. */
    fun breakStamp(): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        current = null
        stampRevision.set(allocateRevision())
        true
    }

    /** Captures the latest route fingerprint, publishing to [changes] and [onRouteChanged] only on delta. */
    fun capture(readRoute: () -> CampusRouteFingerprint): CampusRouteSnapshot {
        var toNotify: CampusRouteSnapshot? = null
        val published = synchronized(lock) {
            if (closed) return@synchronized state.value
            val next = readRoute()
            if (next != current) {
                current = next
                val nextRevision = allocateRevision()
                stampRevision.set(nextRevision)
                val snap = CampusRouteSnapshot(
                    revision = nextRevision,
                    transport = next.transport,
                    captivePortal = next.captivePortal,
                    blocked = next.blocked,
                    hasHttpProxy = next.hasHttpProxy,
                    privateDnsActive = next.privateDnsActive,
                    validated = next.validated,
                    networkHandle = next.networkHandle,
                )
                state.value = snap
            }
            val latest = state.value
            if (latest.revision > lastNotifiedRevision) {
                lastNotifiedRevision = latest.revision
                toNotify = latest
            }
            latest
        }
        toNotify?.let { snap ->
            runCatching { onRouteChanged(snap) }
        }
        return published
    }

    /** Throws [CampusRouteChangedException] immediately if [breakStamp], [close], or a new route occurred. */
    fun guardFor(
        expectedRevision: Long,
        readRoute: () -> CampusRouteFingerprint,
    ): () -> Unit = {
        if (isClosed ||
            stampRevision.get() != expectedRevision ||
            state.value.revision != expectedRevision ||
            capture(readRoute).revision != expectedRevision
        ) {
            throw CampusRouteChangedException()
        }
    }

    fun close(): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        closed = true
        current = null
        stampRevision.set(allocateRevision())
        true
    }

    companion object {
        private val processNextRevision = AtomicLong(0L)

        internal fun allocateRevision(): Long = processNextRevision.incrementAndGet()
    }
}

/**
 * Android [ConnectivityManager] implementation of [CampusRouteObserver].
 *
 * Generalizes the race-safe `registerDefaultNetworkCallback` pattern:
 * - Platform callbacks immediately bump an internal process-wide monotonic stamp revision so any
 *   in-flight [CampusRouteGuard] check aborts without waiting for asynchronous re-reads, and
 *   without emitting transient stale snapshots to [changes].
 * - Actual [ConnectivityManager] queries run outside the OS callback on [scope].
 * - Never calls `bindProcessToNetwork`, never guesses campus status from SSID/location/private IP,
 *   and degrades gracefully if `ACCESS_NETWORK_STATE` is absent (e.g. standalone probe builds).
 */
class AndroidCampusRouteObserver private constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val ownsScope: Boolean,
    onRouteChanged: (CampusRouteSnapshot) -> Unit,
) : CampusRouteObserver {

    constructor(
        context: Context,
        onRouteChanged: (CampusRouteSnapshot) -> Unit = {},
    ) : this(
        context = context,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ownsScope = true,
        onRouteChanged = onRouteChanged,
    )

    constructor(
        context: Context,
        scope: CoroutineScope,
        onRouteChanged: (CampusRouteSnapshot) -> Unit = {},
    ) : this(
        context = context,
        scope = scope,
        ownsScope = false,
        onRouteChanged = onRouteChanged,
    )

    private val manager: ConnectivityManager? = try {
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    } catch (_: RuntimeException) {
        null
    }

    private val callbackLock = Any()

    @Volatile
    private var blockedNetwork: Network? = null
    private val tracker = CampusRouteTracker(onRouteChanged = onRouteChanged)
    private val graceController = CampusLostGraceController(
        scope = scope,
        tracker = tracker,
        readRoute = ::readRoute,
    )
    override val changes: StateFlow<CampusRouteSnapshot> = tracker.changes

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val shouldBreak = synchronized(callbackLock) {
                if (tracker.isClosed) return
                tracker.currentFingerprint()?.networkKey != network
            }
            graceController.onImmediateChange(breakStamp = shouldBreak)
        }

        override fun onLost(network: Network) {
            val matchesCurrent: Boolean
            val shouldSchedule: Boolean
            synchronized(callbackLock) {
                if (tracker.isClosed) return
                if (blockedNetwork == network) blockedNetwork = null
                val previous = tracker.currentFingerprint()
                matchesCurrent = previous?.networkKey == network
                shouldSchedule = previous == null || matchesCurrent
            }
            if (shouldSchedule) {
                graceController.onLost(matchesCurrent = matchesCurrent)
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            var changed = false
            var shouldBreak = false
            synchronized(callbackLock) {
                if (tracker.isClosed) return
                val previous = tracker.currentFingerprint()
                if (previous != null && previous.networkKey == network) {
                    val nextTransport = classifyTransport(capabilities)
                    val nextPortal = isCaptivePortal(capabilities)
                    if (previous.transport != nextTransport ||
                        previous.captivePortal != nextPortal
                    ) {
                        shouldBreak = true
                        changed = true
                    }
                } else {
                    changed = true
                }
            }
            if (changed) graceController.onImmediateChange(breakStamp = shouldBreak)
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            var changed = false
            var shouldBreak = false
            val nextLinkKey = normalizeLinkProperties(properties)
            synchronized(callbackLock) {
                if (tracker.isClosed) return
                val previous = tracker.currentFingerprint()
                if (previous == null || (previous.networkKey == network && previous.linkKey != nextLinkKey)) {
                    shouldBreak = previous != null
                    changed = true
                }
            }
            if (changed) graceController.onImmediateChange(breakStamp = shouldBreak)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            var changed = false
            var shouldBreak = false
            synchronized(callbackLock) {
                if (tracker.isClosed) return
                if (blocked) {
                    blockedNetwork = network
                } else if (blockedNetwork == network) {
                    blockedNetwork = null
                }
                val previous = tracker.currentFingerprint()
                if (previous == null || (previous.networkKey == network && previous.blocked != blocked)) {
                    shouldBreak = previous != null
                    changed = true
                }
            }
            if (changed) graceController.onImmediateChange(breakStamp = shouldBreak)
        }
    }

    private val registered: Boolean = registerDefaultCallback()

    init {
        invalidate()
    }

    // Standalone probe builds strip ACCESS_NETWORK_STATE; SecurityException is caught safely.
    @SuppressLint("MissingPermission")
    private fun registerDefaultCallback(): Boolean {
        val cm = manager ?: return false
        return try {
            cm.registerDefaultNetworkCallback(callback)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun invalidate() {
        if (tracker.isClosed) return
        scope.launch { capture() }
    }

    override fun capture(): CampusRouteSnapshot = tracker.capture(::readRoute)

    override fun guardFor(expectedRevision: Long): () -> Unit =
        tracker.guardFor(expectedRevision, ::readRoute)

    @SuppressLint("MissingPermission")
    private fun readRoute(): CampusRouteFingerprint {
        val cm = manager ?: return fallbackFingerprint()
        return try {
            val network = cm.activeNetwork
                ?: return CampusRouteFingerprint(
                    networkKey = null,
                    transport = CampusTransport.OFFLINE,
                    linkKey = null,
                    captivePortal = false,
                    blocked = false,
                    hasHttpProxy = false,
                    privateDnsActive = false,
                    validated = false,
                )
            val capabilities = cm.getNetworkCapabilities(network)
            val link = cm.getLinkProperties(network)
            CampusRouteFingerprint(
                networkKey = network,
                transport = classifyTransport(capabilities),
                linkKey = normalizeLinkProperties(link),
                captivePortal = isCaptivePortal(capabilities),
                blocked = blockedNetwork == network,
                hasHttpProxy = link?.httpProxy != null,
                privateDnsActive = isPrivateDnsActive(link),
                validated = isValidated(capabilities),
                networkHandle = networkHandleOf(network),
            )
        } catch (_: SecurityException) {
            fallbackFingerprint()
        } catch (_: RuntimeException) {
            fallbackFingerprint()
        }
    }

    private fun fallbackFingerprint(): CampusRouteFingerprint = CampusRouteFingerprint(
        networkKey = null,
        transport = CampusTransport.OTHER,
        linkKey = null,
        captivePortal = false,
        blocked = false,
        hasHttpProxy = false,
        privateDnsActive = false,
        validated = false,
    )

    override fun close() {
        graceController.cancel()
        if (!tracker.close()) return
        if (registered) {
            runCatching { manager?.unregisterNetworkCallback(callback) }
        }
        if (ownsScope) {
            scope.cancel()
        }
    }

    companion object {
        internal fun allocateRevision(): Long = CampusRouteTracker.allocateRevision()

        internal fun classifyTransport(capabilities: NetworkCapabilities?): CampusTransport = when {
            capabilities == null -> CampusTransport.OTHER
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> CampusTransport.VPN
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> CampusTransport.ETHERNET
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> CampusTransport.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> CampusTransport.CELLULAR
            else -> CampusTransport.OTHER
        }

        private fun isCaptivePortal(capabilities: NetworkCapabilities?): Boolean =
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true

        private fun isValidated(capabilities: NetworkCapabilities?): Boolean =
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

        private fun isPrivateDnsActive(properties: LinkProperties?): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && properties?.isPrivateDnsActive == true

        private fun normalizeLinkProperties(properties: LinkProperties?): NormalizedLinkKey? {
            if (properties == null) return null
            val proxyKey = properties.httpProxy?.let { proxy ->
                "${proxy.host.orEmpty()}:${proxy.port}:${proxy.pacFileUrl?.toString().orEmpty()}"
            }
            val dnsList = runCatching {
                properties.dnsServers.mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())
            return normalizeLinkKey(
                httpProxy = proxyKey,
                privateDnsActive = isPrivateDnsActive(properties),
                interfaceName = properties.interfaceName,
                dnsServers = dnsList,
            )
        }

        private fun networkHandleOf(network: Network): Long =
            runCatching { network.networkHandle }.getOrDefault(0L)
    }
}

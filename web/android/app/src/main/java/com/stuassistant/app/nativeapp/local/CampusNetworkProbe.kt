package com.stuassistant.app.nativeapp.local

import androidx.compose.runtime.Immutable
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Classified campus/network operating environment from anonymous HTTPS probing. */
enum class CampusEnvironment {
    UNKNOWN,
    OFFLINE,
    CAMPUS_PRE_PORTAL,
    CAMPUS_DIRECT,
    OFF_CAMPUS_DIRECT,
    PROXY_OR_VPN_INTERFERED,
    LIMITED_OR_UNREACHABLE,
}

/** Reachability of a single school service endpoint. */
enum class SourceReachability {
    UNKNOWN,
    REACHABLE,
    UNREACHABLE,
    MAINTENANCE,
}

/** Result of an anonymous reachability probe for one school source. */
@Immutable
data class SourceProbeOutcome(
    val source: String,
    val reachability: SourceReachability,
    val failureKind: CampusFailureKind = CampusFailureKind.NONE,
    val detail: String = "",
    val fakeIpSuspected: Boolean = false,
    val checkedAtMs: Long = System.currentTimeMillis(),
    val routeRevision: Long = 0L,
)

/** Combined anonymous reachability report across core school services and campus intranet. */
data class CampusProbeReport(
    val environment: CampusEnvironment,
    val route: CampusRouteSnapshot,
    val fakeIpSuspected: Boolean,
    val campusIntranetReachable: Boolean?,
    val sources: Map<String, SourceProbeOutcome>,
    val checkedAtMs: Long,
) {
    /** Looks up a source outcome by canonical key (`sso`, `jw`, `mystu`, `med_jw`, or alias `med`). */
    fun outcomeFor(source: String): SourceProbeOutcome? {
        val key = if (source == "med") SOURCE_MED_JW else source
        return sources[key]
    }

    companion object {
        const val SOURCE_SSO = "sso"
        const val SOURCE_JW = "jw"
        const val SOURCE_MYSTU = "mystu"
        const val SOURCE_MED_JW = "med_jw"
    }
}

/**
 * Zero-credential, bounded-timeout HTTPS prober for STU campus and school service reachability.
 *
 * Strictly obeys:
 * - Zero cookies (`CookieJar.NO_COOKIES`), zero credentials, zero redirects followed.
 * - HTTPS only (never probes HTTP `oa`/`power`, self-signed `a.stu.edu.cn`, or `1.1.1.2`).
 * - `Proxy.NO_PROXY` + IPv4-first [CampusDns] with `198.18.0.0/15` fake-IP detection.
 * - Route-revision guarded via [CampusRouteGuard]; throws [CampusRouteChangedException] on drift.
 * - 15s per-origin failure cooldown unless `force = true` or route revision advances.
 */
class CampusNetworkProbe(
    private val baseClient: OkHttpClient? = null,
    private val campusDns: CampusDns = (baseClient?.dns as? CampusDns) ?: CampusNetworkTransport.sharedDns,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val cooldownMs: Long = DEFAULT_FAILURE_COOLDOWN_MS,
) {
    private val probeClient: OkHttpClient by lazy {
        (baseClient ?: LocalSchoolHttp.defaultClient()).newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(campusDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(okhttp3.Authenticator.NONE)
            .proxyAuthenticator(okhttp3.Authenticator.NONE)
            .connectTimeout(PROBE_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(PROBE_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(PROBE_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(PROBE_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .apply {
                if (networkInterceptors().none { it is CampusRouteGuard }) {
                    addNetworkInterceptor(CampusNetworkTransport.sharedRouteGuard)
                }
            }
            .build()
    }

    private data class CachedSourceFailure(
        val routeRevision: Long,
        val checkedAtMs: Long,
        val outcome: SourceProbeOutcome,
    )

    private data class IntranetProbeResult(
        val reachable: Boolean,
        val captivePortal: Boolean = false,
        val fakeIpSuspected: Boolean = false,
        val failureKind: CampusFailureKind = CampusFailureKind.NONE,
    )

    private data class CachedIntranetFailure(
        val routeRevision: Long,
        val checkedAtMs: Long,
        val result: IntranetProbeResult,
    )

    private val sourceFailureCache = ConcurrentHashMap<String, CachedSourceFailure>()
    private val intranetFailureCache = ConcurrentHashMap<String, CachedIntranetFailure>()

    /** Clears per-origin failure cooldown entries (e.g. after route switch or manual retry). */
    fun clearCooldowns() {
        sourceFailureCache.clear()
        intranetFailureCache.clear()
    }

    /** Probes core school services and campus intranet using the live [routeObserver]. */
    suspend fun probe(
        routeObserver: CampusRouteObserver,
        force: Boolean = false,
        targets: Set<String> = ALL_SOURCES,
    ): CampusProbeReport {
        val route = routeObserver.capture()
        return probe(
            route = route,
            force = force,
            targets = targets,
            routeGuard = routeObserver.guardFor(route.revision),
        )
    }

    /** Probes [targets] and campus intranet (`repair.stu.edu.cn` / `dorm.stu.edu.cn`) in parallel. */
    suspend fun probe(
        route: CampusRouteSnapshot,
        force: Boolean = false,
        targets: Set<String> = ALL_SOURCES,
        routeGuard: (() -> Unit)? = null,
    ): CampusProbeReport = withContext(Dispatchers.IO) {
        val now = clockMs()
        val normalizedTargets = targets.map { normalizeSourceKey(it) }.filter { it in ALL_SOURCES }.toSet()

        if (route.transport == CampusTransport.OFFLINE || route.blocked) {
            val detail = if (route.blocked) "当前系统网络限制了访问。" else "当前设备未联网，仍可离线查看本地缓存。"
            val outcomes = normalizedTargets.associateWith { src ->
                SourceProbeOutcome(
                    source = src,
                    reachability = SourceReachability.UNREACHABLE,
                    failureKind = CampusFailureKind.OFFLINE,
                    detail = detail,
                    fakeIpSuspected = false,
                    checkedAtMs = now,
                    routeRevision = route.revision,
                )
            }
            return@withContext CampusProbeReport(
                environment = CampusEnvironment.OFFLINE,
                route = route,
                fakeIpSuspected = false,
                campusIntranetReachable = false,
                sources = outcomes,
                checkedAtMs = now,
            )
        }

        if (route.captivePortal) {
            val outcomes = normalizedTargets.associateWith { src ->
                SourceProbeOutcome(
                    source = src,
                    reachability = SourceReachability.UNREACHABLE,
                    failureKind = CampusFailureKind.CAPTIVE_PORTAL,
                    detail = "当前 Wi-Fi 尚未完成校园上网认证，请先完成入网认证。",
                    fakeIpSuspected = false,
                    checkedAtMs = now,
                    routeRevision = route.revision,
                )
            }
            return@withContext CampusProbeReport(
                environment = CampusEnvironment.CAMPUS_PRE_PORTAL,
                route = route,
                fakeIpSuspected = false,
                campusIntranetReachable = false,
                sources = outcomes,
                checkedAtMs = now,
            )
        }

        routeGuard?.invoke()

        coroutineScope {
            val sourceJobs = normalizedTargets.associateWith { src ->
                async { probeSource(src, route, force = force, routeGuard = routeGuard) }
            }
            val intranetJob = async { probeCampusIntranet(route, force = force, routeGuard = routeGuard) }

            val outcomes = linkedMapOf<String, SourceProbeOutcome>()
            for ((src, deferred) in sourceJobs) {
                outcomes[src] = deferred.await()
            }
            val intranet = intranetJob.await()

            routeGuard?.invoke()

            val fakeIpDetected = intranet.fakeIpSuspected ||
                outcomes.values.any { it.fakeIpSuspected || it.failureKind == CampusFailureKind.FAKE_IP_PROXY } ||
                campusDns.anyFakeIpSuspected(PROBED_HOSTS)

            val environment = classifyEnvironment(
                route = route,
                outcomes = outcomes,
                campusIntranetReachable = intranet.reachable,
                intranetCaptivePortal = intranet.captivePortal,
                fakeIpSuspected = fakeIpDetected,
            )

            CampusProbeReport(
                environment = environment,
                route = route,
                fakeIpSuspected = fakeIpDetected,
                campusIntranetReachable = intranet.reachable,
                sources = outcomes,
                checkedAtMs = clockMs(),
            )
        }
    }

    /** Probes a single school source (`sso`, `jw`, `mystu`, `med_jw` / `med`) anonymously over HTTPS. */
    suspend fun probeSource(
        source: String,
        route: CampusRouteSnapshot,
        force: Boolean = false,
        routeGuard: (() -> Unit)? = null,
    ): SourceProbeOutcome = withContext(Dispatchers.IO) {
        val canonical = normalizeSourceKey(source)
        val now = clockMs()

        if (route.transport == CampusTransport.OFFLINE || route.blocked) {
            return@withContext SourceProbeOutcome(
                source = canonical,
                reachability = SourceReachability.UNREACHABLE,
                failureKind = CampusFailureKind.OFFLINE,
                detail = if (route.blocked) "当前系统网络限制了访问。" else "当前设备未联网。",
                checkedAtMs = now,
                routeRevision = route.revision,
            )
        }
        if (route.captivePortal) {
            return@withContext SourceProbeOutcome(
                source = canonical,
                reachability = SourceReachability.UNREACHABLE,
                failureKind = CampusFailureKind.CAPTIVE_PORTAL,
                detail = "请先完成当前网络的上网认证。",
                checkedAtMs = now,
                routeRevision = route.revision,
            )
        }

        if (!force) {
            val cached = sourceFailureCache[canonical]
            if (cached != null &&
                cached.routeRevision == route.revision &&
                now - cached.checkedAtMs < cooldownMs
            ) {
                return@withContext cached.outcome
            }
        }

        val outcome = when (canonical) {
            SOURCE_SSO -> executeProbe(SOURCE_SSO, SSO_PROBE_URL, route, routeGuard, ::evaluateSsoResponse)
            SOURCE_JW -> executeProbe(SOURCE_JW, JW_PROBE_URL, route, routeGuard, ::evaluateJwResponse)
            SOURCE_MYSTU -> executeProbe(SOURCE_MYSTU, MYSTU_PROBE_URL, route, routeGuard, ::evaluateMyStuResponse)
            SOURCE_MED_JW -> executeProbe(
                SOURCE_MED_JW,
                MED_JW_PROBE_URL,
                route,
                routeGuard,
                ::evaluateMedJwResponse,
                extraHeaders = mapOf(
                    "Accept" to "application/json",
                    "Origin" to LocalMedJwClient.BASE,
                    "Referer" to LocalMedJwClient.CAS_SERVICE,
                ),
            )
            else -> SourceProbeOutcome(
                source = canonical,
                reachability = SourceReachability.UNKNOWN,
                failureKind = CampusFailureKind.UNKNOWN,
                detail = "未知的校园来源：$canonical",
                checkedAtMs = now,
                routeRevision = route.revision,
            )
        }

        if (outcome.reachability == SourceReachability.UNREACHABLE) {
            sourceFailureCache[canonical] = CachedSourceFailure(route.revision, outcome.checkedAtMs, outcome)
        } else {
            sourceFailureCache.remove(canonical)
        }
        outcome
    }

    private suspend fun probeCampusIntranet(
        route: CampusRouteSnapshot,
        force: Boolean,
        routeGuard: (() -> Unit)?,
    ): IntranetProbeResult {
        val now = clockMs()
        if (!force) {
            val cached = intranetFailureCache[INTRANET_CACHE_KEY]
            if (cached != null &&
                cached.routeRevision == route.revision &&
                now - cached.checkedAtMs < cooldownMs
            ) {
                return cached.result
            }
        }

        val (primary, fallback) = coroutineScope {
            val repairJob = async { executeIntranetProbe(REPAIR_PROBE_URL, route, routeGuard) }
            val dormJob = async { executeIntranetProbe(DORM_PROBE_URL, route, routeGuard) }
            repairJob.await() to dormJob.await()
        }
        val reachable = primary.reachable || fallback.reachable
        val captivePortal = !reachable && (primary.captivePortal || fallback.captivePortal)
        val combined = IntranetProbeResult(
            reachable = reachable,
            captivePortal = captivePortal,
            fakeIpSuspected = primary.fakeIpSuspected || fallback.fakeIpSuspected,
            failureKind = when {
                reachable -> CampusFailureKind.NONE
                captivePortal -> CampusFailureKind.CAPTIVE_PORTAL
                primary.failureKind != CampusFailureKind.NONE -> primary.failureKind
                else -> fallback.failureKind
            },
        )
        if (combined.reachable) {
            intranetFailureCache.remove(INTRANET_CACHE_KEY)
        } else {
            intranetFailureCache[INTRANET_CACHE_KEY] = CachedIntranetFailure(route.revision, clockMs(), combined)
        }
        return combined
    }

    private suspend fun executeIntranetProbe(
        url: String,
        route: CampusRouteSnapshot,
        routeGuard: (() -> Unit)?,
    ): IntranetProbeResult {
        val parsed = url.toHttpUrlOrNull() ?: return IntranetProbeResult(reachable = false, failureKind = CampusFailureKind.UNSAFE_ROUTE)
        val reqBuilder = Request.Builder()
            .url(parsed)
            .header("User-Agent", LocalSchoolHttp.AUTH_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Cache-Control", "no-store")
            .get()
        if (routeGuard != null) {
            reqBuilder.tag(RouteCheckTag::class.java, RouteCheckTag(routeGuard))
        }
        val deadlineAt = System.currentTimeMillis() + PROBE_DEADLINE_MS
        return try {
            val resp = LocalSchoolHttp.executeBounded(
                client = probeClient,
                request = reqBuilder.build(),
                source = "campus_intranet",
                maxBytes = PROBE_MAX_BYTES,
                deadlineAtMs = deadlineAt,
                credentialPost = false,
                routeGuard = routeGuard,
            )
            val fakeIp = campusDns.isFakeIpSuspected(parsed.host)
            if (isCaptivePortalResponse(resp)) {
                IntranetProbeResult(
                    reachable = false,
                    captivePortal = true,
                    fakeIpSuspected = fakeIp,
                    failureKind = CampusFailureKind.CAPTIVE_PORTAL,
                )
            } else if (resp.isRedirect) {
                val loc = resp.header("Location").orEmpty()
                val dest = loc.takeIf { it.isNotBlank() }?.let { runCatching { LocalSchoolHttp.resolveUrl(resp.url, it) }.getOrNull() }?.toHttpUrlOrNull()
                if (dest != null && isAllowedStuHost(dest.host) && !isPortalHost(dest.host)) {
                    IntranetProbeResult(reachable = true, fakeIpSuspected = fakeIp)
                } else {
                    IntranetProbeResult(
                        reachable = false,
                        captivePortal = dest != null && isPortalHost(dest.host),
                        fakeIpSuspected = fakeIp,
                        failureKind = if (dest != null && isPortalHost(dest.host)) CampusFailureKind.CAPTIVE_PORTAL else CampusFailureKind.UNSAFE_ROUTE,
                    )
                }
            } else if (resp.statusCode in setOf(200, 204, 401, 403, 404, 405)) {
                IntranetProbeResult(reachable = true, fakeIpSuspected = fakeIp)
            } else {
                IntranetProbeResult(
                    reachable = false,
                    fakeIpSuspected = fakeIp,
                    failureKind = if (resp.statusCode >= 500) CampusFailureKind.UNAVAILABLE else CampusFailureKind.UNKNOWN,
                )
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: CampusRouteChangedException) {
            throw err
        } catch (err: LocalSchoolError) {
            val fakeIp = err.failureKind == CampusFailureKind.FAKE_IP_PROXY || campusDns.isFakeIpSuspected(parsed.host)
            IntranetProbeResult(
                reachable = false,
                captivePortal = err.failureKind == CampusFailureKind.CAPTIVE_PORTAL,
                fakeIpSuspected = fakeIp,
                failureKind = if (fakeIp && err.failureKind.isTransportFailure) CampusFailureKind.FAKE_IP_PROXY else err.failureKind,
            )
        }
    }

    private suspend fun executeProbe(
        source: String,
        url: String,
        route: CampusRouteSnapshot,
        routeGuard: (() -> Unit)?,
        evaluator: (LocalHttpResponse, Boolean, Long, Long) -> SourceProbeOutcome,
        extraHeaders: Map<String, String> = emptyMap(),
    ): SourceProbeOutcome {
        val parsed = url.toHttpUrlOrNull()
            ?: return SourceProbeOutcome(
                source = source,
                reachability = SourceReachability.UNREACHABLE,
                failureKind = CampusFailureKind.UNSAFE_ROUTE,
                detail = "探测地址无效。",
                checkedAtMs = clockMs(),
                routeRevision = route.revision,
            )
        val reqBuilder = Request.Builder()
            .url(parsed)
            .header("User-Agent", LocalSchoolHttp.AUTH_USER_AGENT)
            .header("Accept", "text/html,application/json,*/*")
            .header("Cache-Control", "no-store")
            .get()
        for ((k, v) in extraHeaders) {
            reqBuilder.header(k, v)
        }
        if (routeGuard != null) {
            reqBuilder.tag(RouteCheckTag::class.java, RouteCheckTag(routeGuard))
        }

        val deadlineAt = System.currentTimeMillis() + PROBE_DEADLINE_MS
        return try {
            val resp = LocalSchoolHttp.executeBounded(
                client = probeClient,
                request = reqBuilder.build(),
                source = source,
                maxBytes = PROBE_MAX_BYTES,
                deadlineAtMs = deadlineAt,
                credentialPost = false,
                routeGuard = routeGuard,
            )
            val now = clockMs()
            val fakeIp = campusDns.isFakeIpSuspected(parsed.host)
            evaluator(resp, fakeIp, now, route.revision)
        } catch (err: CancellationException) {
            throw err
        } catch (err: CampusRouteChangedException) {
            throw err
        } catch (err: LocalSchoolError) {
            val now = clockMs()
            val fakeIp = err.failureKind == CampusFailureKind.FAKE_IP_PROXY || campusDns.isFakeIpSuspected(parsed.host)
            val kind = if (fakeIp && err.failureKind.isTransportFailure) CampusFailureKind.FAKE_IP_PROXY else err.failureKind
            SourceProbeOutcome(
                source = source,
                reachability = if (kind == CampusFailureKind.UNAVAILABLE) SourceReachability.MAINTENANCE else SourceReachability.UNREACHABLE,
                failureKind = kind,
                detail = err.detail,
                fakeIpSuspected = fakeIp,
                checkedAtMs = now,
                routeRevision = route.revision,
            )
        }
    }

    companion object {
        const val SOURCE_SSO = CampusProbeReport.SOURCE_SSO
        const val SOURCE_JW = CampusProbeReport.SOURCE_JW
        const val SOURCE_MYSTU = CampusProbeReport.SOURCE_MYSTU
        const val SOURCE_MED_JW = CampusProbeReport.SOURCE_MED_JW

        const val SSO_PROBE_URL = "https://sso.stu.edu.cn/login"
        const val JW_PROBE_URL = "https://jw.stu.edu.cn/jsxsd/"
        const val MYSTU_PROBE_URL = "https://my.stu.edu.cn/"
        const val MED_JW_PROBE_URL = "${LocalMedJwClient.API}/getIstoken"
        const val REPAIR_PROBE_URL = "https://repair.stu.edu.cn/"
        const val DORM_PROBE_URL = "https://dorm.stu.edu.cn/"

        val ALL_SOURCES: Set<String> = linkedSetOf(SOURCE_SSO, SOURCE_JW, SOURCE_MYSTU, SOURCE_MED_JW)
        private val PROBED_HOSTS: List<String> = listOf(
            "sso.stu.edu.cn",
            "jw.stu.edu.cn",
            "my.stu.edu.cn",
            "jwgl.med.stu.edu.cn",
            "repair.stu.edu.cn",
            "dorm.stu.edu.cn",
        )

        const val DEFAULT_FAILURE_COOLDOWN_MS = 15_000L
        private const val PROBE_CONNECT_TIMEOUT_SEC = 3L
        private const val PROBE_READ_TIMEOUT_SEC = 4L
        private const val PROBE_WRITE_TIMEOUT_SEC = 4L
        private const val PROBE_CALL_TIMEOUT_SEC = 6L
        private const val PROBE_DEADLINE_MS = 6_000L
        private const val PROBE_MAX_BYTES = 256 * 1024
        private const val INTRANET_CACHE_KEY = "campus_intranet"

        private val PORTAL_HOST_SET = setOf("a.stu.edu.cn", "1.1.1.2")
        private val IPV4_LITERAL_RE = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val CAPTIVE_MARKERS = listOf(
            "eportal", "drcom", "wlanuserip", "a.stu.edu.cn", "1.1.1.2", "上网认证", "校园网认证",
        )

        internal fun normalizeSourceKey(source: String): String = when (source.trim().lowercase(Locale.ROOT)) {
            "med", "med_jw" -> SOURCE_MED_JW
            "jw" -> SOURCE_JW
            "mystu" -> SOURCE_MYSTU
            "sso" -> SOURCE_SSO
            else -> source.trim().lowercase(Locale.ROOT)
        }

        internal fun evaluateSsoResponse(
            resp: LocalHttpResponse,
            fakeIp: Boolean,
            checkedAtMs: Long,
            routeRevision: Long,
        ): SourceProbeOutcome {
            if (isCaptivePortalResponse(resp)) {
                return portalOutcome(SOURCE_SSO, fakeIp, checkedAtMs, routeRevision)
            }
            return when {
                resp.statusCode == 429 -> SourceProbeOutcome(
                    SOURCE_SSO, SourceReachability.UNREACHABLE, CampusFailureKind.RATE_LIMITED,
                    "统一认证请求过于频繁，请稍后再试。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.statusCode >= 500 -> SourceProbeOutcome(
                    SOURCE_SSO, SourceReachability.MAINTENANCE, CampusFailureKind.UNAVAILABLE,
                    "统一认证暂时不可用（HTTP ${resp.statusCode}）。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.isRedirect -> {
                    val dest = resolvedRedirectHost(resp)
                    if (dest != null && isAllowedStuHost(dest) && !isPortalHost(dest)) {
                        SourceProbeOutcome(
                            SOURCE_SSO, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                            "统一认证可达。", fakeIp, checkedAtMs, routeRevision,
                        )
                    } else {
                        SourceProbeOutcome(
                            SOURCE_SSO, SourceReachability.UNREACHABLE,
                            if (dest != null && isPortalHost(dest)) CampusFailureKind.CAPTIVE_PORTAL else CampusFailureKind.UNSAFE_ROUTE,
                            "统一认证返回了异常跳转。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                resp.statusCode == 200 -> {
                    val body = resp.bodyText
                    val looksLikeSso = body.contains("username", ignoreCase = true) ||
                        body.contains("password", ignoreCase = true) ||
                        body.contains("统一身份认证") ||
                        body.contains("cas", ignoreCase = true)
                    if (looksLikeSso) {
                        SourceProbeOutcome(
                            SOURCE_SSO, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                            "统一认证可达。", fakeIp, checkedAtMs, routeRevision,
                        )
                    } else {
                        SourceProbeOutcome(
                            SOURCE_SSO, SourceReachability.UNREACHABLE, CampusFailureKind.SCHEMA_CHANGED,
                            "统一认证返回页面结构异常。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                else -> SourceProbeOutcome(
                    SOURCE_SSO, SourceReachability.UNREACHABLE, CampusFailureKind.UNKNOWN,
                    "统一认证返回 HTTP ${resp.statusCode}。", fakeIp, checkedAtMs, routeRevision,
                )
            }
        }

        internal fun evaluateJwResponse(
            resp: LocalHttpResponse,
            fakeIp: Boolean,
            checkedAtMs: Long,
            routeRevision: Long,
        ): SourceProbeOutcome {
            if (isCaptivePortalResponse(resp)) {
                return portalOutcome(SOURCE_JW, fakeIp, checkedAtMs, routeRevision)
            }
            val location = resp.header("Location").orEmpty()
            val body = resp.bodyText
            // JW redirects or serves `test.htmlx` during scheduled maintenance / closure windows.
            if (location.contains("test.htmlx", ignoreCase = true) ||
                body.contains("test.htmlx", ignoreCase = true)
            ) {
                return SourceProbeOutcome(
                    SOURCE_JW, SourceReachability.MAINTENANCE, CampusFailureKind.UNAVAILABLE,
                    "教务系统当前关闭或正在维护中。", fakeIp, checkedAtMs, routeRevision,
                )
            }
            return when {
                resp.statusCode == 429 -> SourceProbeOutcome(
                    SOURCE_JW, SourceReachability.UNREACHABLE, CampusFailureKind.RATE_LIMITED,
                    "教务请求过于频繁，请稍后再试。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.statusCode >= 500 -> SourceProbeOutcome(
                    SOURCE_JW, SourceReachability.MAINTENANCE, CampusFailureKind.UNAVAILABLE,
                    "教务系统暂时维护中（HTTP ${resp.statusCode}）。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.isRedirect -> {
                    val dest = resolvedRedirectHost(resp)
                    if (dest != null && isAllowedStuHost(dest) && !isPortalHost(dest)) {
                        SourceProbeOutcome(
                            SOURCE_JW, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                            "教务入口可达。", fakeIp, checkedAtMs, routeRevision,
                        )
                    } else {
                        SourceProbeOutcome(
                            SOURCE_JW, SourceReachability.UNREACHABLE,
                            if (dest != null && isPortalHost(dest)) CampusFailureKind.CAPTIVE_PORTAL else CampusFailureKind.UNSAFE_ROUTE,
                            "教务返回了异常跳转。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                resp.statusCode == 200 -> SourceProbeOutcome(
                    SOURCE_JW, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                    "教务入口可达。", fakeIp, checkedAtMs, routeRevision,
                )
                else -> SourceProbeOutcome(
                    SOURCE_JW, SourceReachability.UNREACHABLE, CampusFailureKind.UNKNOWN,
                    "教务返回 HTTP ${resp.statusCode}。", fakeIp, checkedAtMs, routeRevision,
                )
            }
        }

        internal fun evaluateMyStuResponse(
            resp: LocalHttpResponse,
            fakeIp: Boolean,
            checkedAtMs: Long,
            routeRevision: Long,
        ): SourceProbeOutcome {
            if (isCaptivePortalResponse(resp)) {
                return portalOutcome(SOURCE_MYSTU, fakeIp, checkedAtMs, routeRevision)
            }
            return when {
                resp.statusCode == 429 -> SourceProbeOutcome(
                    SOURCE_MYSTU, SourceReachability.UNREACHABLE, CampusFailureKind.RATE_LIMITED,
                    "MySTU 请求过于频繁，请稍后再试。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.statusCode >= 500 -> SourceProbeOutcome(
                    SOURCE_MYSTU, SourceReachability.MAINTENANCE, CampusFailureKind.UNAVAILABLE,
                    "MySTU 暂时维护中（HTTP ${resp.statusCode}）。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.isRedirect -> {
                    val dest = resolvedRedirectHost(resp)
                    if (dest != null && isAllowedStuHost(dest) && !isPortalHost(dest)) {
                        SourceProbeOutcome(
                            SOURCE_MYSTU, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                            "MySTU 入口可达。", fakeIp, checkedAtMs, routeRevision,
                        )
                    } else {
                        SourceProbeOutcome(
                            SOURCE_MYSTU, SourceReachability.UNREACHABLE,
                            if (dest != null && isPortalHost(dest)) CampusFailureKind.CAPTIVE_PORTAL else CampusFailureKind.UNSAFE_ROUTE,
                            "MySTU 返回了异常跳转。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                resp.statusCode == 200 -> SourceProbeOutcome(
                    SOURCE_MYSTU, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                    "MySTU 入口可达。", fakeIp, checkedAtMs, routeRevision,
                )
                else -> SourceProbeOutcome(
                    SOURCE_MYSTU, SourceReachability.UNREACHABLE, CampusFailureKind.UNKNOWN,
                    "MySTU 返回 HTTP ${resp.statusCode}。", fakeIp, checkedAtMs, routeRevision,
                )
            }
        }

        internal fun evaluateMedJwResponse(
            resp: LocalHttpResponse,
            fakeIp: Boolean,
            checkedAtMs: Long,
            routeRevision: Long,
        ): SourceProbeOutcome {
            if (isCaptivePortalResponse(resp)) {
                return portalOutcome(SOURCE_MED_JW, fakeIp, checkedAtMs, routeRevision)
            }
            return when {
                resp.statusCode == 429 -> SourceProbeOutcome(
                    SOURCE_MED_JW, SourceReachability.UNREACHABLE, CampusFailureKind.RATE_LIMITED,
                    "医学院教务请求过于频繁，请稍后再试。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.statusCode >= 500 -> SourceProbeOutcome(
                    SOURCE_MED_JW, SourceReachability.MAINTENANCE, CampusFailureKind.UNAVAILABLE,
                    "医学院教务暂时维护中（HTTP ${resp.statusCode}）。", fakeIp, checkedAtMs, routeRevision,
                )
                resp.isRedirect -> {
                    val dest = resolvedRedirectHost(resp)
                    if (dest != null && isPortalHost(dest)) {
                        portalOutcome(SOURCE_MED_JW, fakeIp, checkedAtMs, routeRevision)
                    } else {
                        SourceProbeOutcome(
                            SOURCE_MED_JW, SourceReachability.UNREACHABLE, CampusFailureKind.UNSAFE_ROUTE,
                            "医学院教务返回了异常跳转。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                resp.statusCode == 200 -> {
                    val trimmed = resp.bodyText.trimStart('\uFEFF').trim()
                    val json = runCatching {
                        if (trimmed.startsWith("{")) JSONObject(trimmed) else null
                    }.getOrNull()
                    if (json == null) {
                        return SourceProbeOutcome(
                            SOURCE_MED_JW, SourceReachability.UNREACHABLE, CampusFailureKind.SCHEMA_CHANGED,
                            "医学院教务未返回预期的 JSON 探活响应。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                    val code = json.optInt("code", -1)
                    val dataStr = json.optString("data", "")
                    val schoolKey = json.optString("schoolKey", "")
                    val verifiedSumc = (code == 401 || code == 200) &&
                        (dataStr.contains("SUMC_") || schoolKey.contains("SUMC_"))
                    if (verifiedSumc) {
                        SourceProbeOutcome(
                            SOURCE_MED_JW, SourceReachability.REACHABLE, CampusFailureKind.NONE,
                            "医学院教务入口可达。", fakeIp, checkedAtMs, routeRevision,
                        )
                    } else {
                        SourceProbeOutcome(
                            SOURCE_MED_JW, SourceReachability.UNREACHABLE, CampusFailureKind.SCHEMA_CHANGED,
                            "医学院教务探活返回标识不匹配。", fakeIp, checkedAtMs, routeRevision,
                        )
                    }
                }
                else -> SourceProbeOutcome(
                    SOURCE_MED_JW, SourceReachability.UNREACHABLE, CampusFailureKind.UNKNOWN,
                    "医学院教务返回 HTTP ${resp.statusCode}。", fakeIp, checkedAtMs, routeRevision,
                )
            }
        }

        /** Classifies overall [CampusEnvironment] from route metadata, intranet probe, and core outcomes. */
        internal fun classifyEnvironment(
            route: CampusRouteSnapshot,
            outcomes: Map<String, SourceProbeOutcome>,
            campusIntranetReachable: Boolean?,
            intranetCaptivePortal: Boolean,
            fakeIpSuspected: Boolean,
        ): CampusEnvironment {
            if (route.transport == CampusTransport.OFFLINE || route.blocked) {
                return CampusEnvironment.OFFLINE
            }
            if (route.captivePortal ||
                intranetCaptivePortal ||
                outcomes.values.any { it.failureKind == CampusFailureKind.CAPTIVE_PORTAL }
            ) {
                return CampusEnvironment.CAMPUS_PRE_PORTAL
            }

            val core = outcomes.values.toList()
            val anyCoreOnline = core.any {
                it.reachability == SourceReachability.REACHABLE || it.reachability == SourceReachability.MAINTENANCE
            }
            val anyCoreTransportFailure = core.any {
                it.reachability == SourceReachability.UNREACHABLE && it.failureKind.isTransportFailure
            }

            if (fakeIpSuspected && (anyCoreTransportFailure || !anyCoreOnline)) {
                return CampusEnvironment.PROXY_OR_VPN_INTERFERED
            }
            if (route.transport == CampusTransport.VPN && (anyCoreTransportFailure || !anyCoreOnline)) {
                return CampusEnvironment.PROXY_OR_VPN_INTERFERED
            }
            if (campusIntranetReachable == true && (anyCoreOnline || core.isEmpty())) {
                return CampusEnvironment.CAMPUS_DIRECT
            }
            if (anyCoreOnline) {
                return CampusEnvironment.OFF_CAMPUS_DIRECT
            }
            if (core.isEmpty() && campusIntranetReachable == null) {
                return CampusEnvironment.UNKNOWN
            }
            return CampusEnvironment.LIMITED_OR_UNREACHABLE
        }

        private fun portalOutcome(
            source: String,
            fakeIp: Boolean,
            checkedAtMs: Long,
            routeRevision: Long,
        ): SourceProbeOutcome = SourceProbeOutcome(
            source = source,
            reachability = SourceReachability.UNREACHABLE,
            failureKind = CampusFailureKind.CAPTIVE_PORTAL,
            detail = "检测到校园网上网认证拦截，请先完成入网认证。",
            fakeIpSuspected = fakeIp,
            checkedAtMs = checkedAtMs,
            routeRevision = routeRevision,
        )

        private fun isCaptivePortalResponse(resp: LocalHttpResponse): Boolean {
            if (resp.isRedirect) {
                val dest = resolvedRedirectHost(resp)
                if (dest != null && (isPortalHost(dest) || !isAllowedStuHost(dest))) {
                    return isPortalHost(dest)
                }
            }
            if (resp.statusCode == 200) {
                val sample = resp.bodyText.take(4096)
                val trimmed = sample.trimStart()
                if (trimmed.startsWith("<")) {
                    val lower = sample.lowercase(Locale.ROOT)
                    if (CAPTIVE_MARKERS.any { it in lower } && !lower.contains("sso.stu.edu.cn/login")) {
                        return true
                    }
                }
            }
            return false
        }

        private fun resolvedRedirectHost(resp: LocalHttpResponse): String? {
            val loc = resp.header("Location")?.takeIf { it.isNotBlank() } ?: return null
            val resolved = runCatching { LocalSchoolHttp.resolveUrl(resp.url, loc) }.getOrNull() ?: return null
            return resolved.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        }

        private fun isAllowedStuHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h == "stu.edu.cn" || h.endsWith(".stu.edu.cn")
        }

        private fun isPortalHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h in PORTAL_HOST_SET || IPV4_LITERAL_RE.matches(h)
        }
    }
}

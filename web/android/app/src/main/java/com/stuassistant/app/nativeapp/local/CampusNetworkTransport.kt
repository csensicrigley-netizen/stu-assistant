package com.stuassistant.app.nativeapp.local

import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/** Structured failure taxonomy for campus direct connections, probes, and auth circuit breakers. */
enum class CampusFailureKind {
    NONE,
    OFFLINE,
    CAPTIVE_PORTAL,
    FAKE_IP_PROXY,
    DNS,
    TLS,
    CONNECTION,
    TIMEOUT,
    RATE_LIMITED,
    UNAVAILABLE,
    LOGIN_EXPIRED,
    INTERACTION_REQUIRED,
    LOGIN_REJECTED,
    AUTH_OUTCOME_UNKNOWN,
    SCHEMA_CHANGED,
    UNSAFE_ROUTE,
    UNKNOWN,
    ;

    /** True when the failure stems from network / campus transport rather than user credentials. */
    val isTransportFailure: Boolean
        get() = this == OFFLINE ||
            this == CAPTIVE_PORTAL ||
            this == FAKE_IP_PROXY ||
            this == DNS ||
            this == TLS ||
            this == CONNECTION ||
            this == TIMEOUT

    /** True when auto-relogin MUST immediately stop and require explicit user action. */
    val tripsAutoReloginBreaker: Boolean
        get() = this == LOGIN_REJECTED ||
            this == INTERACTION_REQUIRED ||
            this == AUTH_OUTCOME_UNKNOWN ||
            this == SCHEMA_CHANGED ||
            this == UNSAFE_ROUTE
}

/**
 * OkHttp request tag carrying a synchronous route-revision assertion invoked right before bytes
 * leave the socket in [CampusRouteGuard].
 */
class RouteCheckTag(val check: () -> Unit)

/**
 * OkHttp network interceptor enforcing route-revision continuity right before socket transmission.
 *
 * When a request carries a [RouteCheckTag], [RouteCheckTag.check] runs immediately before
 * `chain.proceed`; throwing [CampusRouteChangedException] aborts transmission cleanly.
 */
class CampusRouteGuard(
    private val fallbackCheck: (() -> Unit)? = null,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val tagCheck = request.tag(RouteCheckTag::class.java)?.check
        if (tagCheck != null) {
            tagCheck.invoke()
        } else {
            fallbackCheck?.invoke()
        }
        return chain.proceed(request)
    }
}

/**
 * IPv4-first OkHttp [Dns] wrapper with Clash/TUN fake-IP (`198.18.0.0/15`) detection.
 *
 * - Stably orders [Inet4Address] before [Inet6Address] to avoid dual-stack campus IPv6 blackholes,
 *   while preserving IPv6 addresses so IPv6-only cellular networks continue to work.
 * - Tracks per-host fake-IP observations (`198.18.0.0`–`198.19.255.255`) so callers can diagnose
 *   proxy TUN interception when campus hosts fail or time out.
 */
class CampusDns(
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    private val fakeIpByHost = ConcurrentHashMap<String, Boolean>()

    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        observeResolved(hostname, resolved)
        val ipv4 = resolved.filterIsInstance<Inet4Address>()
        val others = resolved.filterNot { it is Inet4Address }
        return if (ipv4.isEmpty() || others.isEmpty()) resolved else ipv4 + others
    }

    internal fun observeResolved(hostname: String, resolved: List<InetAddress>) {
        val key = normalizeHost(hostname)
        if (key.isNotEmpty()) {
            fakeIpByHost[key] = resolved.any(::isFakeIp)
        }
    }

    fun isFakeIpSuspected(hostname: String): Boolean {
        val key = normalizeHost(hostname)
        return key.isNotEmpty() && fakeIpByHost[key] == true
    }

    fun anyFakeIpSuspected(hosts: Collection<String> = emptyList()): Boolean {
        if (hosts.isEmpty()) return fakeIpByHost.values.any { it }
        return hosts.any { isFakeIpSuspected(it) }
    }

    fun clearObservations() {
        fakeIpByHost.clear()
    }

    companion object {
        /** Returns true if [address] is an IPv4 address in RFC 2544 / Clash fake-IP range `198.18.0.0/15`. */
        fun isFakeIp(address: InetAddress): Boolean {
            if (address !is Inet4Address) return false
            val bytes = address.address
            if (bytes.size != 4) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return b0 == 198 && (b1 and 0xFE) == 18
        }

        private fun normalizeHost(hostname: String): String =
            hostname.trim().lowercase(Locale.ROOT).trimEnd('.')
    }
}

/**
 * Shared managed transport resources for all direct-to-school OkHttp clients.
 *
 * Uses platform default TLS verification only (never overrides trust/hostname verification),
 * bypasses stale Wi-Fi HTTP proxies via [Proxy.NO_PROXY], resolves IPv4-first via [sharedDns],
 * and evicts all pooled sockets whenever the OS default route revision advances.
 */
object CampusNetworkTransport {
    const val DEFAULT_CONNECT_TIMEOUT_SEC = 12L
    const val DEFAULT_READ_TIMEOUT_SEC = 18L
    const val DEFAULT_WRITE_TIMEOUT_SEC = 18L
    const val DEFAULT_CALL_TIMEOUT_SEC = 30L

    val sharedConnectionPool: ConnectionPool = ConnectionPool(5, 30, TimeUnit.SECONDS)
    val sharedDns: CampusDns = CampusDns()
    val sharedRouteGuard: CampusRouteGuard = CampusRouteGuard()

    @Volatile
    private var lastObservedRevision: Long = -1L

    /** Builds a hardened direct-to-school OkHttpClient using platform TLS verification. */
    fun newHardenedClientBuilder(
        dns: Dns = sharedDns,
        connectionPool: ConnectionPool = sharedConnectionPool,
        routeGuard: Interceptor = sharedRouteGuard,
    ): OkHttpClient.Builder = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns(dns)
        .connectionPool(connectionPool)
        .addNetworkInterceptor(routeGuard)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(DEFAULT_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(DEFAULT_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
        .callTimeout(DEFAULT_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)

    /** Evicts all idle sockets and clears cached fake-IP DNS observations. */
    fun evictAllConnections() {
        sharedConnectionPool.evictAll()
        sharedDns.clearObservations()
    }

    /** Evicts pooled connections whenever [routeRevision] advances to a new OS route generation. */
    fun onRouteRevisionChanged(routeRevision: Long) {
        val shouldEvict = synchronized(this) {
            if (routeRevision != lastObservedRevision) {
                lastObservedRevision = routeRevision
                true
            } else {
                false
            }
        }
        if (shouldEvict) {
            evictAllConnections()
        }
    }

    fun isFakeIpSuspected(hostname: String): Boolean = sharedDns.isFakeIpSuspected(hostname)

    /** Infers [CampusFailureKind] from legacy error code, HTTP status, and optional throwable cause. */
    fun inferFailureKind(
        code: String,
        httpStatus: Int = 0,
        cause: Throwable? = null,
    ): CampusFailureKind = when (code) {
        "offline" -> CampusFailureKind.OFFLINE
        "captive_portal" -> CampusFailureKind.CAPTIVE_PORTAL
        "fake_ip_proxy" -> CampusFailureKind.FAKE_IP_PROXY
        "dns_error" -> CampusFailureKind.DNS
        "tls_error" -> CampusFailureKind.TLS
        "request_timeout", "request_deadline", "timeout", "authentication_budget" -> CampusFailureKind.TIMEOUT
        "rate_limited" -> CampusFailureKind.RATE_LIMITED
        "source_unavailable" -> when (cause) {
            is ConnectException, is NoRouteToHostException -> CampusFailureKind.CONNECTION
            is SocketTimeoutException -> CampusFailureKind.TIMEOUT
            is UnknownHostException -> CampusFailureKind.DNS
            is SSLException -> CampusFailureKind.TLS
            else -> CampusFailureKind.UNAVAILABLE
        }
        "login_expired", "needs_login", "session_invalid", "med_expired" -> CampusFailureKind.LOGIN_EXPIRED
        "captcha_required", "totp_required", "interaction_required", "cas_captcha",
        "captcha_rejected", "totp_rejected", "bad_captcha", "weak_pass", "activity_password_required",
        -> CampusFailureKind.INTERACTION_REQUIRED
        "invalid_credentials", "bad_credentials", "login_rejected",
        "invalid_authentication_input", "too_many_attempts", "authentication_identity_mismatch",
        -> CampusFailureKind.LOGIN_REJECTED
        "authentication_outcome_unknown" -> CampusFailureKind.AUTH_OUTCOME_UNKNOWN
        "schema_changed", "authentication_schema_changed", "response_too_large",
        "authentication_response_limit", "authentication_unconfirmed",
        -> CampusFailureKind.SCHEMA_CHANGED
        "unsafe_url", "unsafe_redirect", "unsafe_cookie_scope", "unsafe_policy",
        "insecure_transport", "insecure_password_form", "insecure_authentication_route",
        "unsafe_authentication_request", "redirect_limit", "blocked_write_path",
        -> CampusFailureKind.UNSAFE_ROUTE
        "network_error", "med_unreachable" -> when {
            cause is LocalSchoolError && cause.failureKind != CampusFailureKind.UNKNOWN -> cause.failureKind
            cause is UnknownHostException -> CampusFailureKind.DNS
            cause is SSLException -> CampusFailureKind.TLS
            cause is SocketTimeoutException -> CampusFailureKind.TIMEOUT
            cause is ConnectException || cause is NoRouteToHostException -> CampusFailureKind.CONNECTION
            else -> CampusFailureKind.CONNECTION
        }
        else -> when {
            cause is LocalSchoolError && cause.failureKind != CampusFailureKind.UNKNOWN -> cause.failureKind
            httpStatus == 401 -> CampusFailureKind.LOGIN_EXPIRED
            httpStatus == 429 -> CampusFailureKind.RATE_LIMITED
            httpStatus >= 500 -> CampusFailureKind.UNAVAILABLE
            cause is UnknownHostException -> CampusFailureKind.DNS
            cause is SSLException -> CampusFailureKind.TLS
            cause is SocketTimeoutException -> CampusFailureKind.TIMEOUT
            cause is ConnectException || cause is NoRouteToHostException -> CampusFailureKind.CONNECTION
            else -> CampusFailureKind.UNKNOWN
        }
    }
}

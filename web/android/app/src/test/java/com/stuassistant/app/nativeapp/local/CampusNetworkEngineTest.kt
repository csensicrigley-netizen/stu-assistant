package com.stuassistant.app.nativeapp.local

import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CampusNetworkEngineTest {

    @After
    fun tearDown() {
        LocalSchoolHttp.testTransport = null
        CampusNetworkTransport.evictAllConnections()
    }

    // =========================================================================
    // 1. CampusDns: IPv4-first sorting & 198.18.0.0/15 fake-IP detection
    // =========================================================================

    @Test
    fun campusDns_sortsIpv4BeforeIpv6StablyAndPreservesIpv6Only() {
        val v6a = InetAddress.getByName("240e:1234::1")
        val v4a = InetAddress.getByName("202.192.155.10")
        val v6b = InetAddress.getByName("240e:1234::2")
        val v4b = InetAddress.getByName("202.192.155.11")

        val dualStackDns = CampusDns(
            delegate = dnsOf { host ->
                when (host) {
                    "jw.stu.edu.cn" -> listOf(v6a, v4a, v6b, v4b)
                    "ipv6only.stu.edu.cn" -> listOf(v6a, v6b)
                    else -> emptyList()
                }
            },
        )

        val sorted = dualStackDns.lookup("jw.stu.edu.cn")
        assertEquals(listOf(v4a, v4b, v6a, v6b), sorted)
        assertTrue(sorted[0] is Inet4Address && sorted[1] is Inet4Address)
        assertTrue(sorted[2] is Inet6Address && sorted[3] is Inet6Address)
        assertFalse(dualStackDns.isFakeIpSuspected("jw.stu.edu.cn"))

        val v6Only = dualStackDns.lookup("ipv6only.stu.edu.cn")
        assertEquals(listOf(v6a, v6b), v6Only)
        assertFalse(dualStackDns.isFakeIpSuspected("ipv6only.stu.edu.cn"))
    }

    @Test
    fun campusDns_detectsExact19818CidrBoundariesAndClearsOnRecovery() {
        // Exact boundary checks for 198.18.0.0/15 (198.18.0.0 .. 198.19.255.255)
        assertFalse(CampusDns.isFakeIp(InetAddress.getByName("198.17.255.255")))
        assertTrue(CampusDns.isFakeIp(InetAddress.getByName("198.18.0.0")))
        assertTrue(CampusDns.isFakeIp(InetAddress.getByName("198.18.0.1")))
        assertTrue(CampusDns.isFakeIp(InetAddress.getByName("198.19.0.1")))
        assertTrue(CampusDns.isFakeIp(InetAddress.getByName("198.19.255.254")))
        assertTrue(CampusDns.isFakeIp(InetAddress.getByName("198.19.255.255")))
        assertFalse(CampusDns.isFakeIp(InetAddress.getByName("198.20.0.0")))
        assertFalse(CampusDns.isFakeIp(InetAddress.getByName("198.20.0.1")))
        assertFalse(CampusDns.isFakeIp(InetAddress.getByName("10.0.0.1")))
        assertFalse(CampusDns.isFakeIp(InetAddress.getByName("240e::198:18:0:1")))

        var returnFakeIp = true
        val dns = CampusDns(
            delegate = dnsOf {
                if (returnFakeIp) {
                    listOf(InetAddress.getByName("198.18.0.42"))
                } else {
                    listOf(InetAddress.getByName("202.192.155.10"))
                }
            },
        )

        dns.lookup("JW.STU.EDU.CN.")
        assertTrue(dns.isFakeIpSuspected("jw.stu.edu.cn"))
        assertTrue(dns.anyFakeIpSuspected(listOf("jw.stu.edu.cn", "my.stu.edu.cn")))
        assertFalse(dns.anyFakeIpSuspected(listOf("my.stu.edu.cn")))

        // Recovery after user disables Clash fake-IP clears host flag on next lookup
        returnFakeIp = false
        dns.lookup("jw.stu.edu.cn")
        assertFalse(dns.isFakeIpSuspected("jw.stu.edu.cn"))
        assertFalse(dns.anyFakeIpSuspected())

        returnFakeIp = true
        dns.lookup("repair.stu.edu.cn")
        assertTrue(dns.anyFakeIpSuspected())
        dns.clearObservations()
        assertFalse(dns.anyFakeIpSuspected())
    }

    // =========================================================================
    // 2. Hardened Client Builder & Route-Guard Mid-Flight Abort
    // =========================================================================

    @Test
    fun defaultClient_usesNoProxyCampusDnsRouteGuardAndHardenedTimeouts() {
        val client = LocalSchoolHttp.defaultClient()
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertTrue(client.dns is CampusDns)
        assertTrue(client.networkInterceptors.any { it is CampusRouteGuard })
        assertEquals(12_000, client.connectTimeoutMillis)
        assertEquals(18_000, client.readTimeoutMillis)
        assertEquals(18_000, client.writeTimeoutMillis)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
    }

    @Test
    fun campusRouteGuard_abortsInterceptorBeforeProceedWhenRevisionChanges() {
        val revision = AtomicLong(1L)
        val expected = 1L
        val guard = CampusRouteGuard()
        val proceeded = AtomicInteger(0)

        fun runChain(req: Request): Response = guard.intercept(
            FakeChain(req) {
                proceeded.incrementAndGet()
                textResp(req, 200, "ok")
            },
        )

        val taggedReq = Request.Builder()
            .url("https://my.stu.edu.cn/")
            .tag(
                RouteCheckTag::class.java,
                RouteCheckTag {
                    if (revision.get() != expected) throw CampusRouteChangedException()
                },
            )
            .build()

        // Same revision succeeds
        assertEquals(200, runChain(taggedReq).code)
        assertEquals(1, proceeded.get())

        // Revision advances -> interceptor throws before chain.proceed()
        revision.set(2L)
        assertThrows(CampusRouteChangedException::class.java) {
            runChain(taggedReq)
        }
        assertEquals("chain.proceed must not be called after route change", 1, proceeded.get())
    }

    @Test
    fun routeGuard_abortsCasLoginMidFlightBeforeCredentialPost() = runBlocking {
        val routes = FakeRouteObserver(CampusRouteSnapshot(revision = 1L, transport = CampusTransport.WIFI))
        val posts = AtomicInteger(0)

        LocalSchoolHttp.testTransport = { _, req ->
            when {
                req.method == "POST" -> {
                    posts.incrementAndGet()
                    textResp(req, 500, "must not post")
                }
                req.url.host == LocalSchoolHttp.MYSTU_HOST -> {
                    // Simulate Wi-Fi -> Cellular switch during initial redirect
                    routes.advance(CampusTransport.CELLULAR)
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                        .header(
                            "Location",
                            "${LocalSchoolHttp.SSO_LOGIN_URL}?service=${LocalSchoolHttp.urlEncode(LocalSchoolHttp.MYSTU_ENTRY_URL)}",
                        )
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                else -> textResp(req, 200, "unexpected")
            }
        }

        val guard = routes.guardFor(1L)
        val thrown = runCatching {
            LocalSchoolHttp.loginCas("mystu", "20240001", "secret", routeGuard = guard)
        }.exceptionOrNull()

        assertTrue("Expected CampusRouteChangedException but got $thrown", thrown is CampusRouteChangedException)
        assertEquals("Credential POST must never run after route change", 0, posts.get())
    }

    // =========================================================================
    // 3. CampusNetworkProbe Classification Across All 6 CampusEnvironment States
    // =========================================================================

    @Test
    fun probe_offlineAndBlockedShortCircuitWithoutNetworkCalls() = runBlocking {
        val calls = AtomicInteger(0)
        LocalSchoolHttp.testTransport = { _, req ->
            calls.incrementAndGet()
            textResp(req, 200, "should not run")
        }

        val probe = CampusNetworkProbe()
        val offlineReport = probe.probe(CampusRouteSnapshot(revision = 1L, transport = CampusTransport.OFFLINE))
        assertEquals(CampusEnvironment.OFFLINE, offlineReport.environment)
        assertEquals(false, offlineReport.campusIntranetReachable)
        assertTrue(offlineReport.sources.values.all { it.failureKind == CampusFailureKind.OFFLINE })
        assertEquals(0, calls.get())

        val blockedReport = probe.probe(CampusRouteSnapshot(revision = 2L, transport = CampusTransport.WIFI, blocked = true))
        assertEquals(CampusEnvironment.OFFLINE, blockedReport.environment)
        assertEquals(0, calls.get())
    }

    @Test
    fun probe_campusPrePortalDetectedByRouteFlagAndByPortalRedirectOrHtml() = runBlocking {
        val calls = AtomicInteger(0)
        LocalSchoolHttp.testTransport = { _, req ->
            calls.incrementAndGet()
            textResp(req, 200, "should not run")
        }

        val probe = CampusNetworkProbe()
        val osPortalReport = probe.probe(
            CampusRouteSnapshot(revision = 1L, transport = CampusTransport.WIFI, captivePortal = true),
        )
        assertEquals(CampusEnvironment.CAMPUS_PRE_PORTAL, osPortalReport.environment)
        assertEquals(false, osPortalReport.campusIntranetReachable)
        assertTrue(osPortalReport.sources.values.all { it.failureKind == CampusFailureKind.CAPTIVE_PORTAL })
        assertEquals(0, calls.get())

        // Captive portal intercepting HTTPS probes via redirect to a.stu.edu.cn / HTML eportal page
        LocalSchoolHttp.testTransport = { _, req ->
            if (req.url.host == "repair.stu.edu.cn") {
                Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                    .header("Location", "http://a.stu.edu.cn/eportal/index.jsp")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            } else {
                htmlResp(req, 200, "<html><title>校园网认证</title><script>location='http://1.1.1.2/eportal'</script></html>")
            }
        }
        val interceptedReport = probe.probe(
            CampusRouteSnapshot(revision = 2L, transport = CampusTransport.WIFI, validated = false),
            force = true,
        )
        assertEquals(CampusEnvironment.CAMPUS_PRE_PORTAL, interceptedReport.environment)
        assertEquals(false, interceptedReport.campusIntranetReachable)
        assertEquals(CampusFailureKind.CAPTIVE_PORTAL, interceptedReport.outcomeFor("jw")?.failureKind)
    }

    @Test
    fun probe_campusDirectWithRepairAndDormFallbackAndJwMaintenanceTestHtmlx() = runBlocking {
        var repairUp = true
        var jwClosedByRedirect = false
        var jwClosedByBody = false

        LocalSchoolHttp.testTransport = { _, req ->
            when (req.url.host) {
                "repair.stu.edu.cn" -> if (repairUp) htmlResp(req, 200, "<html>报修平台</html>") else throw ConnectException("refused")
                "dorm.stu.edu.cn" -> htmlResp(req, 200, "<html>宿舍服务</html>")
                "sso.stu.edu.cn" -> htmlResp(req, 200, "<html><form><input name='username'><input name='password'></form></html>")
                "my.stu.edu.cn" -> redirectResp(req, "https://sso.stu.edu.cn/login?service=https%3A%2F%2Fmy.stu.edu.cn%2F")
                "jwgl.med.stu.edu.cn" -> jsonResp(req, 200, """{"msg":"请先登录！","code":401,"data":"SUMC_"}""")
                "jw.stu.edu.cn" -> when {
                    jwClosedByRedirect -> redirectResp(req, "https://jw.stu.edu.cn/jsxsd/test.htmlx")
                    jwClosedByBody -> htmlResp(req, 200, "<html><script>location.href='/jsxsd/test.htmlx'</script></html>")
                    else -> redirectResp(req, "https://sso.stu.edu.cn/login?service=http%3A%2F%2Fjw.stu.edu.cn%2Fjsxsd%2F")
                }
                else -> textResp(req, 404, "not found")
            }
        }

        val probe = CampusNetworkProbe()
        val wifiRoute = CampusRouteSnapshot(revision = 10L, transport = CampusTransport.WIFI, validated = false)

        // 1. Live campus direct via repair.stu.edu.cn (even with validated=false)
        val live = probe.probe(wifiRoute)
        assertEquals(CampusEnvironment.CAMPUS_DIRECT, live.environment)
        assertEquals(true, live.campusIntranetReachable)
        assertFalse(live.fakeIpSuspected)
        assertEquals(SourceReachability.REACHABLE, live.outcomeFor("sso")?.reachability)
        assertEquals(SourceReachability.REACHABLE, live.outcomeFor("jw")?.reachability)
        assertEquals(SourceReachability.REACHABLE, live.outcomeFor("mystu")?.reachability)
        assertEquals(SourceReachability.REACHABLE, live.outcomeFor("med_jw")?.reachability)
        assertEquals(SourceReachability.REACHABLE, live.outcomeFor("med")?.reachability)

        // 2. repair.stu.edu.cn down -> dorm.stu.edu.cn fallback + JW test.htmlx redirect maintenance
        repairUp = false
        jwClosedByRedirect = true
        val closedRedirect = probe.probe(wifiRoute.copy(revision = 11L), force = true)
        assertEquals(CampusEnvironment.CAMPUS_DIRECT, closedRedirect.environment)
        assertEquals(true, closedRedirect.campusIntranetReachable)
        assertEquals(SourceReachability.MAINTENANCE, closedRedirect.outcomeFor("jw")?.reachability)
        assertEquals(CampusFailureKind.UNAVAILABLE, closedRedirect.outcomeFor("jw")?.failureKind)

        // 3. JW test.htmlx body marker maintenance
        jwClosedByRedirect = false
        jwClosedByBody = true
        val closedBody = probe.probe(wifiRoute.copy(revision = 12L), force = true)
        assertEquals(SourceReachability.MAINTENANCE, closedBody.outcomeFor("jw")?.reachability)
        assertEquals(CampusFailureKind.UNAVAILABLE, closedBody.outcomeFor("jw")?.failureKind)
    }

    @Test
    fun probe_offCampusDirectWhenIntranetNxdomainAndCoreReachable() = runBlocking {
        LocalSchoolHttp.testTransport = { _, req ->
            when (req.url.host) {
                "repair.stu.edu.cn", "dorm.stu.edu.cn" -> throw UnknownHostException("NXDOMAIN")
                "sso.stu.edu.cn" -> htmlResp(req, 200, "<html><title>统一身份认证</title><input name='username'></html>")
                "jw.stu.edu.cn" -> redirectResp(req, "https://sso.stu.edu.cn/login")
                "my.stu.edu.cn" -> htmlResp(req, 200, "<html>MySTU</html>")
                "jwgl.med.stu.edu.cn" -> jsonResp(req, 200, """{"msg":"请先登录！","code":401,"data":"SUMC_"}""")
                else -> textResp(req, 404, "not found")
            }
        }

        val probe = CampusNetworkProbe()
        val report = probe.probe(CampusRouteSnapshot(revision = 20L, transport = CampusTransport.CELLULAR, validated = true))
        assertEquals(CampusEnvironment.OFF_CAMPUS_DIRECT, report.environment)
        assertEquals(false, report.campusIntranetReachable)
        assertFalse(report.fakeIpSuspected)
        assertEquals(SourceReachability.REACHABLE, report.outcomeFor("sso")?.reachability)
        assertEquals(SourceReachability.REACHABLE, report.outcomeFor("jw")?.reachability)
        assertEquals(SourceReachability.REACHABLE, report.outcomeFor("mystu")?.reachability)
        assertEquals(SourceReachability.REACHABLE, report.outcomeFor("med_jw")?.reachability)
    }

    @Test
    fun probe_proxyOrVpnInterferedOnFakeIpAndOnVpnTlsFailure() = runBlocking {
        val fakeDns = CampusDns(
            delegate = dnsOf { listOf(InetAddress.getByName("198.18.0.77")) },
        )
        // Simulate DNS resolution populating fake-IP observation for probed hosts
        fakeDns.lookup("jw.stu.edu.cn")
        fakeDns.lookup("repair.stu.edu.cn")

        val fakeClient = CampusNetworkTransport.newHardenedClientBuilder(dns = fakeDns).build()
        LocalSchoolHttp.testTransport = { _, req ->
            when (req.url.host) {
                "repair.stu.edu.cn", "dorm.stu.edu.cn", "jw.stu.edu.cn" -> throw SocketTimeoutException("fake-ip blackhole")
                "sso.stu.edu.cn" -> htmlResp(req, 200, "<html><input name='username'></html>")
                "my.stu.edu.cn" -> htmlResp(req, 200, "<html>MySTU</html>")
                "jwgl.med.stu.edu.cn" -> jsonResp(req, 200, """{"code":401,"data":"SUMC_"}""")
                else -> textResp(req, 404, "not found")
            }
        }

        val fakeIpProbe = CampusNetworkProbe(baseClient = fakeClient, campusDns = fakeDns)
        val fakeIpReport = fakeIpProbe.probe(CampusRouteSnapshot(revision = 30L, transport = CampusTransport.WIFI))
        assertEquals(CampusEnvironment.PROXY_OR_VPN_INTERFERED, fakeIpReport.environment)
        assertTrue(fakeIpReport.fakeIpSuspected)
        assertEquals(CampusFailureKind.FAKE_IP_PROXY, fakeIpReport.outcomeFor("jw")?.failureKind)
        assertTrue(fakeIpReport.outcomeFor("jw")?.fakeIpSuspected == true)

        // VPN active (without fake-IP) + TLS failure on JW -> PROXY_OR_VPN_INTERFERED
        val cleanDns = CampusDns(delegate = dnsOf { listOf(InetAddress.getByName("202.192.155.10")) })
        val vpnClient = CampusNetworkTransport.newHardenedClientBuilder(dns = cleanDns).build()
        LocalSchoolHttp.testTransport = { _, req ->
            when (req.url.host) {
                "repair.stu.edu.cn", "dorm.stu.edu.cn" -> throw ConnectException("no route")
                "jw.stu.edu.cn" -> throw SSLHandshakeException("MITM cert mismatch")
                "sso.stu.edu.cn" -> htmlResp(req, 200, "<html><input name='username'></html>")
                "my.stu.edu.cn" -> htmlResp(req, 200, "<html>MySTU</html>")
                "jwgl.med.stu.edu.cn" -> jsonResp(req, 200, """{"code":401,"data":"SUMC_"}""")
                else -> textResp(req, 404, "not found")
            }
        }

        val vpnProbe = CampusNetworkProbe(baseClient = vpnClient, campusDns = cleanDns)
        val vpnReport = vpnProbe.probe(CampusRouteSnapshot(revision = 31L, transport = CampusTransport.VPN))
        assertEquals(CampusEnvironment.PROXY_OR_VPN_INTERFERED, vpnReport.environment)
        assertFalse(vpnReport.fakeIpSuspected)
        assertEquals(CampusFailureKind.TLS, vpnReport.outcomeFor("jw")?.failureKind)
    }

    @Test
    fun probe_limitedOrUnreachableAndFailureCooldownBehavior() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val hits = AtomicInteger(0)
        LocalSchoolHttp.testTransport = { _, _ ->
            hits.incrementAndGet()
            throw ConnectException("network unreachable")
        }

        val probe = CampusNetworkProbe(clockMs = { nowMs.get() }, cooldownMs = 15_000L)
        val route = CampusRouteSnapshot(revision = 40L, transport = CampusTransport.CELLULAR)

        val first = probe.probe(route)
        assertEquals(CampusEnvironment.LIMITED_OR_UNREACHABLE, first.environment)
        assertEquals(false, first.campusIntranetReachable)
        val firstHits = hits.get()
        assertTrue("Expected probes to execute", firstHits >= 5)

        // Within 15s cooldown on same route revision: 0 extra network hits
        nowMs.addAndGet(5_000L)
        val cached = probe.probe(route, force = false)
        assertEquals(CampusEnvironment.LIMITED_OR_UNREACHABLE, cached.environment)
        assertEquals("Failure cooldown must avoid redundant probes", firstHits, hits.get())

        // force = true bypasses cooldown
        probe.probe(route, force = true)
        assertTrue("force=true must re-probe", hits.get() > firstHits)

        // Advancing clock past 15s bypasses cooldown
        val afterForceHits = hits.get()
        nowMs.addAndGet(16_000L)
        probe.probe(route, force = false)
        assertTrue("Expired cooldown must re-probe", hits.get() > afterForceHits)

        // Advancing route revision bypasses cooldown immediately
        val afterTimeHits = hits.get()
        probe.probe(route.copy(revision = 41L), force = false)
        assertTrue("New route revision must re-probe", hits.get() > afterTimeHits)
    }

    // =========================================================================
    // 4. LocalSchoolError.failureKind Accuracy & LocalMedJwClient Probes
    // =========================================================================

    @Test
    fun executeBounded_populatesPreciseFailureKindsWithoutBreakingLegacyCodes() {
        val client = CampusNetworkTransport.newHardenedClientBuilder(
            dns = CampusDns(delegate = dnsOf { listOf(InetAddress.getByName("202.192.155.10")) }),
        ).build()
        val req = Request.Builder().url("https://jw.stu.edu.cn/jsxsd/").get().build()

        fun runWith(exception: Exception, credentialPost: Boolean = false): LocalSchoolError {
            LocalSchoolHttp.testTransport = { _, _ -> throw exception }
            return assertThrows(LocalSchoolError::class.java) {
                LocalSchoolHttp.executeBounded(
                    client = client,
                    request = req,
                    source = "jw",
                    maxBytes = 65_536,
                    deadlineAtMs = System.currentTimeMillis() + 5_000L,
                    credentialPost = credentialPost,
                )
            }
        }

        val dnsErr = runWith(UnknownHostException("jw.stu.edu.cn"))
        assertEquals("network_error", dnsErr.code)
        assertEquals(CampusFailureKind.DNS, dnsErr.failureKind)

        val tlsErr = runWith(SSLHandshakeException("cert error"))
        assertEquals("network_error", tlsErr.code)
        assertEquals(CampusFailureKind.TLS, tlsErr.failureKind)

        val connErr = runWith(ConnectException("connection refused"))
        assertEquals("source_unavailable", connErr.code) // legacy code preserved
        assertEquals(CampusFailureKind.CONNECTION, connErr.failureKind)

        val noRouteErr = runWith(NoRouteToHostException("no route"))
        assertEquals(CampusFailureKind.CONNECTION, noRouteErr.failureKind)

        val timeoutErr = runWith(SocketTimeoutException("read timed out"))
        assertEquals("request_timeout", timeoutErr.code)
        assertEquals(CampusFailureKind.TIMEOUT, timeoutErr.failureKind)

        val postTimeoutErr = runWith(SocketTimeoutException("timed out"), credentialPost = true)
        assertEquals("authentication_outcome_unknown", postTimeoutErr.code)
        assertEquals(CampusFailureKind.AUTH_OUTCOME_UNKNOWN, postTimeoutErr.failureKind)
        assertTrue(postTimeoutErr.failureKind.tripsAutoReloginBreaker)

        // Default inference for legacy LocalSchoolError callers
        assertEquals(CampusFailureKind.LOGIN_REJECTED, LocalSchoolError("invalid_credentials", "bad").failureKind)
        assertEquals(CampusFailureKind.INTERACTION_REQUIRED, LocalSchoolError("captcha_required", "cap").failureKind)
        assertEquals(CampusFailureKind.LOGIN_EXPIRED, LocalSchoolError("login_expired", "exp").failureKind)
        assertEquals(CampusFailureKind.RATE_LIMITED, LocalSchoolError("rate_limited", "429", httpStatus = 429).failureKind)
        assertEquals(CampusFailureKind.UNAVAILABLE, LocalSchoolError("source_unavailable", "503", httpStatus = 503).failureKind)
        assertEquals(CampusFailureKind.SCHEMA_CHANGED, LocalSchoolError("schema_changed", "bad").failureKind)
        assertEquals(CampusFailureKind.UNSAFE_ROUTE, LocalSchoolError("unsafe_url", "bad").failureKind)
    }

    @Test
    fun medJwClient_probeServiceProbeSessionAndTransportFailureKinds() = runBlocking {
        val fakeDns = CampusDns(delegate = dnsOf { listOf(InetAddress.getByName("198.18.0.99")) })
        val cleanDns = CampusDns(delegate = dnsOf { listOf(InetAddress.getByName("202.192.155.20")) })
        val medClean = LocalMedJwClient(CampusNetworkTransport.newHardenedClientBuilder(dns = cleanDns).build())

        // 1. Anonymous probeService() expecting HTTP 200 JSON code=401 + SUMC_
        LocalSchoolHttp.testTransport = { _, req ->
            assertEquals("GET", req.method)
            assertEquals("${LocalMedJwClient.API}/getIstoken", req.url.toString())
            assertTrue("probeService must not send token header", req.header(LocalMedJwClient.TOKEN_HEADER).isNullOrEmpty())
            jsonResp(req, 200, """{"msg":"请先登录！","code":401,"data":"SUMC_"}""")
        }
        val okProbe = medClean.probeService(routeRevision = 7L)
        assertEquals(SourceReachability.REACHABLE, okProbe.reachability)
        assertEquals(CampusFailureKind.NONE, okProbe.failureKind)
        assertEquals(7L, okProbe.routeRevision)

        // 2. probeService() with DNS and TLS errors preserves exact failureKind
        LocalSchoolHttp.testTransport = { _, _ -> throw UnknownHostException("jwgl.med.stu.edu.cn") }
        val dnsProbe = medClean.probeService(routeRevision = 8L)
        assertEquals(SourceReachability.UNREACHABLE, dnsProbe.reachability)
        assertEquals(CampusFailureKind.DNS, dnsProbe.failureKind)

        LocalSchoolHttp.testTransport = { _, _ -> throw SSLHandshakeException("bad cert") }
        val tlsProbe = medClean.probeService(routeRevision = 9L)
        assertEquals(SourceReachability.UNREACHABLE, tlsProbe.reachability)
        assertEquals(CampusFailureKind.TLS, tlsProbe.failureKind)

        // 3. fetchTimetable() preserves DNS/TLS/FAKE_IP_PROXY failureKind instead of collapsing blindly
        val fetchTlsErr = runCatching { medClean.fetchTimetable("tok", "2026-2027-1") }.exceptionOrNull() as? LocalSchoolError
        assertNotNull(fetchTlsErr)
        assertEquals("med_unreachable", fetchTlsErr!!.code)
        assertEquals(CampusFailureKind.TLS, fetchTlsErr.failureKind)

        fakeDns.lookup(LocalMedJwClient.MED_HOST)
        val medFake = LocalMedJwClient(CampusNetworkTransport.newHardenedClientBuilder(dns = fakeDns).build())
        LocalSchoolHttp.testTransport = { _, _ -> throw ConnectException("blackhole") }
        val fakeProbe = medFake.probeService(routeRevision = 10L)
        assertEquals(CampusFailureKind.FAKE_IP_PROXY, fakeProbe.failureKind)
        assertTrue(fakeProbe.fakeIpSuspected)

        // 4. probeSession(token) distinguishes LIVE, EXPIRED, MAINTENANCE, and route change
        LocalSchoolHttp.testTransport = { _, req ->
            assertEquals("live-token", req.header(LocalMedJwClient.TOKEN_HEADER))
            jsonResp(req, 200, """{"code":200,"schoolKey":"SUMC_"}""")
        }
        assertEquals(SessionProbeStatus.LIVE, medClean.probeSession("live-token"))

        LocalSchoolHttp.testTransport = { _, _ ->
            jsonResp(
                Request.Builder().url("${LocalMedJwClient.API}/getIstoken").build(),
                200,
                """{"msg":"请先登录！","code":401,"data":"SUMC_"}""",
            )
        }
        assertEquals(SessionProbeStatus.EXPIRED, medClean.probeSession("expired-token"))

        LocalSchoolHttp.testTransport = { _, _ -> throw UnknownHostException("offline") }
        assertEquals(SessionProbeStatus.MAINTENANCE, medClean.probeSession("live-token"))

        val routeErr = runCatching {
            medClean.probeSession("live-token", routeGuard = { throw CampusRouteChangedException() })
        }.exceptionOrNull()
        assertTrue("probeSession must propagate CampusRouteChangedException", routeErr is CampusRouteChangedException)
    }

    @Test
    fun jwAndMyStuProbeSession_treatDnsTlsFakeIpAsMaintenanceNotExpired() = runBlocking {
        val jwSession = JSONObject().put(
            "cookies",
            JSONArray().put(
                JSONObject().put("name", "JSESSIONID").put("value", "v").put("domain", "jw.stu.edu.cn").put("path", "/"),
            ),
        )
        val mystuSession = JSONObject().put(
            "cookies",
            JSONArray().put(
                JSONObject().put("name", "SESSION").put("value", "v").put("domain", "my.stu.edu.cn").put("path", "/"),
            ),
        )

        LocalSchoolHttp.testTransport = { _, _ -> throw SSLHandshakeException("tls failure") }
        assertEquals(SessionProbeStatus.MAINTENANCE, LocalJwClient().probeSession(jwSession))
        assertEquals(SessionProbeStatus.MAINTENANCE, LocalMyStuClient().probeSession(mystuSession))

        val routeErr = runCatching {
            LocalJwClient().probeSession(jwSession, routeGuard = { throw CampusRouteChangedException() })
        }.exceptionOrNull()
        assertTrue(routeErr is CampusRouteChangedException)
    }

    // =========================================================================
    // 5. Process-Wide Monotonic Revisions, Silent breakStamp & Calm Proxy Copy
    // =========================================================================

    @Test
    fun routeTracker_allocatesMonotonicRevisionsAcrossRecreationsAndNeverEmitsStaleBreakStamp() {
        val observed1 = mutableListOf<CampusRouteSnapshot>()
        val tracker1 = CampusRouteTracker { observed1.add(it) }

        val wifi = CampusRouteFingerprint(
            networkKey = "net-wifi",
            transport = CampusTransport.WIFI,
            linkKey = "link-1",
            captivePortal = false,
            blocked = false,
            hasHttpProxy = false,
            privateDnsActive = false,
            validated = true,
        )
        val cellular = CampusRouteFingerprint(
            networkKey = "net-cell",
            transport = CampusTransport.CELLULAR,
            linkKey = "link-2",
            captivePortal = false,
            blocked = false,
            hasHttpProxy = false,
            privateDnsActive = false,
            validated = true,
        )

        var active = wifi
        val snap1 = tracker1.capture { active }
        assertTrue(snap1.revision > 0L)
        assertEquals(CampusTransport.WIFI, snap1.transport)
        assertEquals(1, observed1.size)

        // Repeated capture with identical fingerprint is a no-op
        assertEquals(snap1, tracker1.capture { active })
        assertEquals(1, observed1.size)

        val guard = tracker1.guardFor(snap1.revision) { active }
        guard() // passes before breakStamp

        // breakStamp invalidates guard immediately WITHOUT publishing a stale WIFI snapshot to changes
        assertTrue(tracker1.breakStamp())
        assertEquals("breakStamp must not mutate changes with stale route", snap1, tracker1.changes.value)
        assertEquals("breakStamp must not emit stale onRouteChanged", 1, observed1.size)
        assertTrue(tracker1.currentStampRevision() > snap1.revision)
        assertThrows(CampusRouteChangedException::class.java) { guard() }

        // Next capture publishes the real new route once with a strictly greater revision
        active = cellular
        val snap2 = tracker1.capture { active }
        assertTrue(snap2.revision > snap1.revision)
        assertEquals(CampusTransport.CELLULAR, snap2.transport)
        assertEquals(snap2, tracker1.changes.value)
        assertEquals(2, observed1.size)
        assertEquals(CampusTransport.CELLULAR, observed1.last().transport)

        // Closing tracker1 and recreating tracker2 (onStop -> onStart) must NEVER reuse revisions
        assertTrue(tracker1.close())
        val observed2 = mutableListOf<CampusRouteSnapshot>()
        val tracker2 = CampusRouteTracker { observed2.add(it) }
        val snap3 = tracker2.capture { wifi }
        assertTrue(
            "Recreated observer revision (${snap3.revision}) must exceed previous (${snap2.revision})",
            snap3.revision > snap2.revision,
        )
        assertEquals(CampusTransport.WIFI, snap3.transport)
        assertEquals(1, observed2.size)
    }

    @Test
    fun fakeIpErrorDetails_guideDirectSplitTunnelRuleAndNeverAdvisePausingProxy() = runBlocking {
        val fakeDns = CampusDns(delegate = dnsOf { listOf(InetAddress.getByName("198.18.0.42")) })
        fakeDns.lookup("jw.stu.edu.cn")
        fakeDns.lookup(LocalMedJwClient.MED_HOST)
        val fakeClient = CampusNetworkTransport.newHardenedClientBuilder(dns = fakeDns).build()
        val req = Request.Builder().url("https://jw.stu.edu.cn/jsxsd/").get().build()
        val forbidden = listOf("暂停代理", "关闭代理", "停用代理", "关掉代理", "关闭 Clash", "关闭 VPN")

        val exceptions = listOf(
            SocketTimeoutException("timeout"),
            ConnectException("refused"),
            NoRouteToHostException("no route"),
            SSLHandshakeException("cert mismatch"),
            java.io.IOException("reset"),
        )
        for (ex in exceptions) {
            LocalSchoolHttp.testTransport = { _, _ -> throw ex }
            val err = assertThrows(LocalSchoolError::class.java) {
                LocalSchoolHttp.executeBounded(
                    client = fakeClient,
                    request = req,
                    source = "jw",
                    maxBytes = 65_536,
                    deadlineAtMs = System.currentTimeMillis() + 5_000L,
                )
            }
            assertEquals(CampusFailureKind.FAKE_IP_PROXY, err.failureKind)
            assertTrue("Expected direct rule in detail: ${err.detail}", err.detail.contains("DOMAIN-SUFFIX,stu.edu.cn,DIRECT"))
            for (bad in forbidden) {
                assertFalse("Forbidden phrase '$bad' in detail: ${err.detail}", err.detail.contains(bad, ignoreCase = true))
            }
        }

        // Also check LocalMedJwClient fake-IP detail copy
        val med = LocalMedJwClient(fakeClient)
        LocalSchoolHttp.testTransport = { _, _ -> throw ConnectException("blackhole") }
        val medErr = runCatching { med.fetchTimetable("tok", "2026-2027-1") }.exceptionOrNull() as? LocalSchoolError
        assertNotNull(medErr)
        assertEquals(CampusFailureKind.FAKE_IP_PROXY, medErr!!.failureKind)
        assertTrue("Expected direct rule in med detail: ${medErr.detail}", medErr.detail.contains("DOMAIN-SUFFIX,stu.edu.cn,DIRECT"))
        for (bad in forbidden) {
            assertFalse("Forbidden phrase '$bad' in med detail: ${medErr.detail}", medErr.detail.contains(bad, ignoreCase = true))
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun dnsOf(lookup: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookup(hostname)
    }

    private class FakeRouteObserver(initial: CampusRouteSnapshot) : CampusRouteObserver {
        private val flow = MutableStateFlow(initial)
        override val changes: StateFlow<CampusRouteSnapshot> = flow
        override fun capture(): CampusRouteSnapshot = flow.value
        fun advance(transport: CampusTransport, captivePortal: Boolean = false) {
            flow.value = flow.value.copy(
                revision = flow.value.revision + 1L,
                transport = transport,
                captivePortal = captivePortal,
            )
        }
        override fun close() = Unit
    }

    private class FakeChain(
        private val req: Request,
        private val onProceed: (Request) -> Response,
    ) : Interceptor.Chain {
        override fun request(): Request = req
        override fun proceed(request: Request): Response = onProceed(request)
        override fun connection(): Connection? = null
        override fun call(): Call = OkHttpClient().newCall(req)
        override fun connectTimeoutMillis(): Int = 12_000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 18_000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 18_000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun htmlResp(req: Request, code: Int, html: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 200) "OK" else "ERR")
        .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
        .build()

    private fun jsonResp(req: Request, code: Int, json: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 200) "OK" else "ERR")
        .body(json.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()

    private fun textResp(req: Request, code: Int, text: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 200) "OK" else "ERR")
        .body(text.toResponseBody("text/plain; charset=utf-8".toMediaType()))
        .build()

    private fun redirectResp(req: Request, location: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(302)
        .message("Found")
        .header("Location", location)
        .body("".toResponseBody("text/plain".toMediaType()))
        .build()
}

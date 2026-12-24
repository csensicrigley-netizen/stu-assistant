package com.stuassistant.app.nativeapp

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NativeAppUpdaterTest {

    private lateinit var tempDir: File
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        tempDir = File(System.getProperty("java.io.tmpdir"), "stu-updater-test-${System.nanoTime()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        tempDir.deleteRecursively()
    }

    private fun startHttpServer(setup: (HttpServer) -> Unit): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        setup(http)
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}"
    }

    private fun syntheticApkBytes(size: Int = 2048): ByteArray {
        val bytes = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        bytes[0] = 0x50 // P
        bytes[1] = 0x4B // K
        bytes[2] = 0x03
        bytes[3] = 0x04
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fakePlatform(
        versionName: String = "1.2.2",
        versionCode: Long = 70L,
        canInstall: AtomicBoolean = AtomicBoolean(true),
        verifyResult: AtomicReference<ApkVerificationResult> = AtomicReference(ApkVerificationResult.Valid),
        usableSpace: AtomicLong = AtomicLong(2L * 1024L * 1024L * 1024L),
        pendingInstall: AtomicReference<Pair<Long, Long>?> = AtomicReference(null),
    ): FakeUpdatePlatform = FakeUpdatePlatform(
        dir = File(tempDir, "updates"),
        version = versionName to versionCode,
        canInstallFlag = canInstall,
        verifyRef = verifyResult,
        usableSpaceRef = usableSpace,
        pendingInstallRef = pendingInstall,
    )

    private fun sampleMetaJson(
        versionName: String = "1.3.0",
        versionCode: Long = 75L,
        apk: String = "/download/stu-assistant.apk",
        sha256: String? = null,
        size: Long? = null,
        mandatory: Boolean = false,
        outdated: Boolean = true,
    ): JSONObject {
        val update = JSONObject()
            .put("versionName", versionName)
            .put("versionCode", versionCode)
            .put("apk", apk)
            .put("notes", JSONArray(listOf("支持应用内一键下载安装")))
            .put("mandatory", mandatory)
        if (sha256 != null) update.put("sha256", sha256)
        if (size != null) update.put("size", size)
        return JSONObject()
            .put("outdated", outdated)
            .put("update", if (outdated) update else JSONObject.NULL)
    }

    private suspend fun awaitPhase(
        updater: NativeAppUpdater,
        predicate: (AppUpdateState) -> Boolean,
        timeoutMs: Long = 5_000L,
    ): AppUpdateState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = updater.state.value
            if (predicate(s)) return s
            delay(20)
        }
        return updater.state.value
    }

    @Test
    fun resolveAndValidateApkUrlEnforcesSameOriginHttps() {
        val validRel = resolveAndValidateApkUrl("https://stu.oyishi.asia", "/download/stu-assistant.apk")
        assertEquals("https://stu.oyishi.asia/download/stu-assistant.apk", validRel?.toString())

        val validAbs = resolveAndValidateApkUrl("https://stu.oyishi.asia", "https://stu.oyishi.asia/download/v2.apk")
        assertEquals("https://stu.oyishi.asia/download/v2.apk", validAbs?.toString())

        // Cross-origin, HTTP downgrade, and port mismatch must all be blocked.
        assertNull(resolveAndValidateApkUrl("https://stu.oyishi.asia", "https://evil.example/stu.apk"))
        assertNull(resolveAndValidateApkUrl("https://stu.oyishi.asia", "http://stu.oyishi.asia/download/stu.apk"))
        assertNull(resolveAndValidateApkUrl("https://stu.oyishi.asia", "https://stu.oyishi.asia:8443/download/stu.apk"))
        assertNull(resolveAndValidateApkUrl("http://stu.oyishi.asia", "/download/stu-assistant.apk"))
    }

    @Test
    fun verifyDownloadedApkFileRejectsHtmlTruncatedAndShaMismatch() {
        val apkBytes = syntheticApkBytes(2048)
        val validSha = sha256Hex(apkBytes)
        val release = AppUpdateRelease(
            versionName = "1.3.0",
            versionCode = 75L,
            apkPathOrUrl = "/download/stu-assistant.apk",
            downloadUrl = "https://stu.oyishi.asia/download/stu-assistant.apk",
            notes = emptyList(),
            mandatory = false,
            sha256 = validSha,
            expectedSizeBytes = apkBytes.size.toLong(),
        )

        val good = File(tempDir, "good.apk").apply { writeBytes(apkBytes) }
        assertTrue(
            verifyDownloadedApkFile(good, release, minApkBytes = 512L) is ApkVerificationResult.Valid,
        )

        val html = File(tempDir, "html.apk").apply { writeBytes(("<!doctype html>" + "x".repeat(2033)).toByteArray()) }
        assertTrue(
            verifyDownloadedApkFile(html, release, minApkBytes = 512L) is ApkVerificationResult.Invalid,
        )

        val wrongShaRelease = release.copy(sha256 = "0".repeat(64))
        assertTrue(
            verifyDownloadedApkFile(good, wrongShaRelease, minApkBytes = 512L) is ApkVerificationResult.Invalid,
        )

        val truncated = verifyDownloadedApkFile(good, release, expectedContentLength = 4096L, minApkBytes = 512L)
        assertTrue(truncated is ApkVerificationResult.Invalid)
    }

    @Test
    fun downloadVerifiesShaCachesAndReusesWithoutRedownloading() = runBlocking {
        val apkBytes = syntheticApkBytes(4096)
        val validSha = sha256Hex(apkBytes)
        val hits = AtomicInteger(0)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }
        val platform = fakePlatform()
        // Pre-seed a stale old APK and stray .part to verify startup + post-download cleanup.
        platform.updatesDir().mkdirs()
        val staleOld = File(platform.updatesDir(), "stu-assistant-v69.apk").apply { writeBytes(apkBytes) }
        val strayPart = File(platform.updatesDir(), "stu-assistant-v70.apk.part").apply { writeBytes(apkBytes) }

        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(sha256 = validSha, size = apkBytes.size.toLong()) },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = false)
            val available = awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            assertEquals(AppUpdatePhase.AVAILABLE, available.phase)
            assertTrue("Prompt should be visible for new release", available.promptVisible)
            assertEquals("Skip must NOT be written before user taps dismiss", 0L, platform.readSkippedVersionCode())

            updater.startDownloadAndInstall()
            val ready = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, ready.phase)
            assertEquals(1L, ready.installSignal)
            assertNotNull(ready.verifiedApkPath)
            assertTrue(File(ready.verifiedApkPath!!).isFile)
            assertEquals(1, hits.get())
            assertFalse("Stale old APK must be cleaned up", staleOld.exists())
            assertFalse("Stray .part must be cleaned up", strayPart.exists())

            // Re-running startDownloadAndInstall reuses the verified cached APK with 0 extra HTTP requests.
            updater.startDownloadAndInstall()
            val reused = awaitPhase(updater, { it.installSignal == 2L })
            assertEquals(2L, reused.installSignal)
            assertEquals(1, hits.get())
        } finally {
            updater.close()
        }
    }

    @Test
    fun blocksCrossOriginRedirectAndAllowsSameOriginRedirect() = runBlocking {
        val apkBytes = syntheticApkBytes(2048)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/evil-redirect.apk") { ex ->
                ex.responseHeaders.add("Location", "https://evil.example/malware.apk")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Location", "/download/stu-assistant-1.3.0.apk")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            http.createContext("/download/stu-assistant-1.3.0.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }

        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            val evilRelease = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(apk = "/download/evil-redirect.apk").getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updater.startDownloadAndInstall(evilRelease)
            val err = awaitPhase(updater, { it.phase == AppUpdatePhase.ERROR })
            assertEquals(AppUpdatePhase.ERROR, err.phase)
            assertTrue(err.errorMessage.orEmpty().contains("拦截"))
            assertFalse("Untrusted redirect must not offer browser fallback", err.showBrowserFallback)

            val sameOriginRelease = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(apk = "/download/stu-assistant.apk").getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updater.startDownloadAndInstall(sameOriginRelease)
            val ok = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, ok.phase)
        } finally {
            updater.close()
        }
    }

    @Test
    fun archiveSignerRejectionDeletesApkAndReportsError() = runBlocking {
        val apkBytes = syntheticApkBytes(2048)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }
        val platform = fakePlatform(
            verifyResult = AtomicReference(ApkVerificationResult.Invalid("安装包签名与当前应用不一致，已拒绝安装")),
        )
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            val err = awaitPhase(updater, { it.phase == AppUpdatePhase.ERROR })
            assertEquals(AppUpdatePhase.ERROR, err.phase)
            assertTrue(err.errorMessage.orEmpty().contains("签名"))
            assertNull(err.verifiedApkPath)
            assertFalse(File(platform.updatesDir(), "stu-assistant-v75.apk").exists())
        } finally {
            updater.close()
        }
    }

    @Test
    fun permissionRoundTripHandlesGrantDenyAndAndroid11ColdStartRecovery() = runBlocking {
        val apkBytes = syntheticApkBytes(2048)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }
        val canInstall = AtomicBoolean(false)
        val nowMs = AtomicLong(1_700_000_000_000L)
        val platform = fakePlatform(canInstall = canInstall)
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
            clockMs = { nowMs.get() },
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            // Direct system handoff: transitions straight to READY_TO_INSTALL + installSignal=1 even when !canInstall.
            val ready = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, ready.phase)
            assertEquals(1L, ready.installSignal)
            assertFalse(ready.showBrowserFallback)

            // UI launches Unknown Sources settings and records awaiting state.
            updater.markAwaitingInstallPermission()
            assertEquals(75L to nowMs.get(), platform.readPendingInstall())

            // Case 1: User presses Back without enabling permission -> NEVER auto-loop, show browser fallback link.
            val deniedFile = updater.onForegroundResumed()
            assertNull(deniedFile)
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, updater.state.value.phase)
            assertEquals(1L, updater.state.value.installSignal)
            assertTrue(updater.state.value.showBrowserFallback)
            assertNull(platform.readPendingInstall())

            // Case 2: User taps install again, enables permission, returns -> auto-install triggers cleanly.
            updater.markAwaitingInstallPermission()
            canInstall.set(true)
            val grantedFile = updater.onForegroundResumed()
            assertNotNull(grantedFile)
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, updater.state.value.phase)
            assertEquals(2L, updater.state.value.installSignal)
            assertFalse(updater.state.value.showBrowserFallback)
            assertNull(platform.readPendingInstall())
        } finally {
            updater.close()
        }

        // Case 3: Android 11 killUid cold-start recovery from persisted pending install within 5-min TTL.
        platform.writePendingInstall(75L, nowMs.get() - 30_000L)
        canInstall.set(true)
        val coldUpdater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
            clockMs = { nowMs.get() },
        )
        try {
            coldUpdater.onForegroundResumed()
            val recovered = awaitPhase(coldUpdater, { it.phase == AppUpdatePhase.READY_TO_INSTALL && it.installSignal == 1L })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, recovered.phase)
            assertEquals(1L, recovered.installSignal)
            assertNotNull(recovered.verifiedApkPath)
            assertFalse(recovered.showBrowserFallback)
            assertNull(platform.readPendingInstall())
        } finally {
            coldUpdater.close()
        }

        // Case 4: Expired persisted pending install (>5 min) must NOT auto-trigger.
        platform.writePendingInstall(75L, nowMs.get() - UPDATE_PENDING_INSTALL_TTL_MS - 1_000L)
        val expiredUpdater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
            clockMs = { nowMs.get() },
        )
        try {
            expiredUpdater.onForegroundResumed()
            delay(80)
            assertEquals(AppUpdatePhase.IDLE, expiredUpdater.state.value.phase)
            assertEquals(0L, expiredUpdater.state.value.installSignal)
            assertNull(platform.readPendingInstall())
        } finally {
            expiredUpdater.close()
        }
    }

    @Test
    fun cancelDuringStreamDeletesPartAndMetaFilesAndReturnsToAvailable() = runBlocking {
        val started = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.responseHeaders.add("ETag", "\"v75-cancel\"")
                ex.sendResponseHeaders(200, 64_000L)
                runCatching {
                    ex.responseBody.use { out ->
                        out.write(syntheticApkBytes(1024))
                        out.flush()
                        started.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                    }
                }
            }
        }
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            assertTrue("Download stream should start", started.await(3, TimeUnit.SECONDS))
            val partFile = File(platform.updatesDir(), "stu-assistant-v75.apk.part")
            val partMetaFile = File(platform.updatesDir(), "stu-assistant-v75.apk.part.meta")
            val metaWaitDeadline = System.currentTimeMillis() + 2_000L
            while (!partMetaFile.isFile && System.currentTimeMillis() < metaWaitDeadline) {
                delay(10)
            }
            assertTrue("Expected .part.meta sidecar to exist during stream", partMetaFile.isFile)

            updater.cancelDownload()
            val afterCancel = awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            assertEquals(AppUpdatePhase.AVAILABLE, afterCancel.phase)
            assertEquals(0L, afterCancel.downloadedBytes)
            assertEquals(0L, afterCancel.bytesPerSecond)
            assertFalse("Cancelled .part must be deleted", partFile.exists())
            assertFalse("Cancelled .part.meta must be deleted", partMetaFile.exists())
        } finally {
            releaseServer.countDown()
            updater.close()
        }
    }

    @Test
    fun midStreamDropPreservesPartAndResumesVia206WithFullFileSha256() = runBlocking {
        val apkBytes = syntheticApkBytes(8192)
        val validSha = sha256Hex(apkBytes)
        val splitOffset = 3072
        val etag = "\"v75-resume-etag\""
        val requestCount = AtomicInteger(0)
        val seenRange = AtomicReference<String?>(null)
        val seenIfRange = AtomicReference<String?>(null)
        val seenAcceptEncoding = AtomicReference<String?>(null)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                val attempt = requestCount.incrementAndGet()
                seenAcceptEncoding.set(ex.requestHeaders.getFirst("Accept-Encoding"))
                if (attempt == 1) {
                    ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                    ex.responseHeaders.add("ETag", etag)
                    ex.sendResponseHeaders(200, apkBytes.size.toLong())
                    runCatching {
                        ex.responseBody.write(apkBytes, 0, splitOffset)
                        ex.responseBody.flush()
                    }
                    // Simulate abrupt connection drop mid-stream.
                    ex.close()
                } else {
                    seenRange.set(ex.requestHeaders.getFirst("Range"))
                    seenIfRange.set(ex.requestHeaders.getFirst("If-Range"))
                    val tailLen = apkBytes.size - splitOffset
                    ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                    ex.responseHeaders.add("ETag", etag)
                    ex.responseHeaders.add(
                        "Content-Range",
                        "bytes $splitOffset-${apkBytes.size - 1}/${apkBytes.size}",
                    )
                    ex.sendResponseHeaders(206, tailLen.toLong())
                    ex.responseBody.use { it.write(apkBytes, splitOffset, tailLen) }
                }
            }
        }
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(sha256 = validSha, size = apkBytes.size.toLong()) },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            val err = awaitPhase(updater, { it.phase == AppUpdatePhase.ERROR })
            assertEquals(AppUpdatePhase.ERROR, err.phase)
            assertEquals(splitOffset.toLong(), err.downloadedBytes)
            assertEquals(0L, err.bytesPerSecond)
            assertTrue(err.showBrowserFallback)

            val partFile = File(platform.updatesDir(), "stu-assistant-v75.apk.part")
            val partMetaFile = File(platform.updatesDir(), "stu-assistant-v75.apk.part.meta")
            assertTrue("Partial file should be kept for same-session resume", partFile.isFile)
            assertEquals(splitOffset.toLong(), partFile.length())
            assertTrue("Sidecar meta should be kept for same-session resume", partMetaFile.isFile)

            // Retry must send Range + If-Range + Accept-Encoding: identity and pass full-file SHA-256.
            updater.startDownloadAndInstall()
            val ready = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, ready.phase)
            assertEquals(1L, ready.installSignal)
            assertEquals("bytes=$splitOffset-", seenRange.get())
            assertEquals(etag, seenIfRange.get())
            assertEquals("identity", seenAcceptEncoding.get())
            assertFalse(".part must be cleaned up after completion", partFile.exists())
            assertFalse(".part.meta must be cleaned up after completion", partMetaFile.exists())
            val finalFile = File(ready.verifiedApkPath!!)
            assertTrue(finalFile.isFile)
            assertEquals(validSha, computeFileSha256Hex(finalFile))
        } finally {
            updater.close()
        }
    }

    @Test
    fun etagChanged200And416FallbackRestartCleanlyFromByteZero() = runBlocking {
        // Sub-case A: If-Range ETag changed -> server returns 200 OK with new artifact.
        val oldBytes = syntheticApkBytes(4096)
        val newBytes = syntheticApkBytes(4096).also { it[200] = (it[200].toInt() xor 0x5A).toByte() }
        val newSha = sha256Hex(newBytes)
        val attemptA = AtomicInteger(0)
        val attemptB = AtomicInteger(0)
        val sawFreshWithoutRangeAfter416 = AtomicBoolean(false)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/etag-change.apk") { ex ->
                if (attemptA.incrementAndGet() == 1) {
                    ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                    ex.responseHeaders.add("ETag", "\"old-etag\"")
                    ex.sendResponseHeaders(200, oldBytes.size.toLong())
                    runCatching {
                        ex.responseBody.write(oldBytes, 0, 1024)
                        ex.responseBody.flush()
                    }
                    ex.close()
                } else {
                    // Server ignores Range due to If-Range ETag mismatch and returns fresh 200 OK.
                    ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                    ex.responseHeaders.add("ETag", "\"new-etag\"")
                    ex.sendResponseHeaders(200, newBytes.size.toLong())
                    ex.responseBody.use { it.write(newBytes) }
                }
            }
            http.createContext("/download/range-416.apk") { ex ->
                when (attemptB.incrementAndGet()) {
                    1 -> {
                        ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                        ex.responseHeaders.add("ETag", "\"etag-416\"")
                        ex.sendResponseHeaders(200, newBytes.size.toLong())
                        runCatching {
                            ex.responseBody.write(newBytes, 0, 1024)
                            ex.responseBody.flush()
                        }
                        ex.close()
                    }
                    2 -> {
                        // Reject Range with 416 -> updater must automatically retry once without Range.
                        ex.sendResponseHeaders(416, -1)
                        ex.close()
                    }
                    else -> {
                        if (ex.requestHeaders.getFirst("Range") == null) {
                            sawFreshWithoutRangeAfter416.set(true)
                        }
                        ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                        ex.responseHeaders.add("ETag", "\"etag-416-fresh\"")
                        ex.sendResponseHeaders(200, newBytes.size.toLong())
                        ex.responseBody.use { it.write(newBytes) }
                    }
                }
            }
        }

        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            val relA = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(
                    versionCode = 75L,
                    apk = "/download/etag-change.apk",
                    sha256 = newSha,
                    size = newBytes.size.toLong(),
                ).getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updater.startDownloadAndInstall(relA)
            awaitPhase(updater, { it.phase == AppUpdatePhase.ERROR })
            updater.startDownloadAndInstall(relA)
            val readyA = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, readyA.phase)
            assertEquals(newSha, computeFileSha256Hex(File(readyA.verifiedApkPath!!)))

            val relB = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(
                    versionCode = 76L,
                    apk = "/download/range-416.apk",
                    sha256 = newSha,
                    size = newBytes.size.toLong(),
                ).getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updater.startDownloadAndInstall(relB)
            awaitPhase(updater, { it.phase == AppUpdatePhase.ERROR })
            updater.startDownloadAndInstall(relB)
            val readyB = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL && it.release?.versionCode == 76L })
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, readyB.phase)
            assertTrue("416 fallback must retry cleanly without Range header", sawFreshWithoutRangeAfter416.get())
            assertEquals(newSha, computeFileSha256Hex(File(readyB.verifiedApkPath!!)))
        } finally {
            updater.close()
        }
    }

    @Test
    fun coldStartCleanupSweepsOrphansPostUpgradeAndThreeDayTtlWhileKeepingFreshNewerApk() = runBlocking {
        val nowMs = 1_750_000_000_000L
        val platform = fakePlatform(versionCode = 70L)
        val dir = platform.updatesDir().apply { mkdirs() }
        val apkBytes = syntheticApkBytes(1024)

        val orphanPart = File(dir, "stu-assistant-v75.apk.part").apply { writeBytes(apkBytes) }
        val orphanMeta = File(dir, "stu-assistant-v75.apk.part.meta").apply { writeText("{}") }
        val postUpgradeSame = File(dir, "stu-assistant-v70.apk").apply { writeBytes(apkBytes) }
        val olderApk = File(dir, "stu-assistant-v69.apk").apply { writeBytes(apkBytes) }
        val unknownFile = File(dir, "random-garbage.tmp").apply { writeText("junk") }
        val expiredNewerApk = File(dir, "stu-assistant-v74.apk").apply {
            writeBytes(apkBytes)
            setLastModified(nowMs - UPDATE_STALE_APK_TTL_MS - 60_000L)
        }
        val freshNewerApk = File(dir, "stu-assistant-v75.apk").apply {
            writeBytes(apkBytes)
            setLastModified(nowMs - UPDATE_STALE_APK_TTL_MS + 60_000L)
        }

        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(outdated = false) },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
            clockMs = { nowMs },
        )
        try {
            updater.awaitStartupCleanup()
            assertFalse("Orphan .part must be deleted on cold start", orphanPart.exists())
            assertFalse("Orphan .part.meta must be deleted on cold start", orphanMeta.exists())
            assertFalse("Post-upgrade APK (== currentVersionCode) must be deleted", postUpgradeSame.exists())
            assertFalse("Older APK (< currentVersionCode) must be deleted", olderApk.exists())
            assertFalse("Unknown cache file must be deleted", unknownFile.exists())
            assertFalse("Un-installed APK older than 3 days must be deleted", expiredNewerApk.exists())
            assertTrue("Fresh newer APK (< 3 days) must be preserved", freshNewerApk.isFile)
        } finally {
            updater.close()
        }
    }

    @Test
    fun lowDiskSpaceGuardsAndResumedMaxBytesAbortCleanlyWithoutPartialLeaks() = runBlocking {
        val hits = AtomicInteger(0)
        val serverBytes = syntheticApkBytes(4096)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/post-header-big.apk") { ex ->
                hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                // Declare 50 MB (> 70 MB free - 32 MB margin).
                ex.sendResponseHeaders(200, 50L * 1024L * 1024L)
                ex.close()
            }
            http.createContext("/download/resume-overflow.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.responseHeaders.add("ETag", "\"overflow-etag\"")
                // Claim valid 206 total=2048 chunked, then stream more bytes than maxApkBytes (2048).
                ex.responseHeaders.add("Content-Range", "bytes 1200-2047/2048")
                ex.sendResponseHeaders(206, 0L)
                runCatching {
                    ex.responseBody.use { out ->
                        out.write(serverBytes, 0, 1500)
                    }
                }
            }
        }

        // Sub-case A: Pre-flight low disk space blocks HTTP request completely.
        val lowSpace = AtomicLong(16L * 1024L * 1024L) // 16 MB < 32 MB margin
        val platformA = fakePlatform(usableSpace = lowSpace)
        val updaterA = NativeAppUpdater(
            platform = platformA,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            val relA = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(apk = "/download/post-header-big.apk", size = 18L * 1024L * 1024L).getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updaterA.startDownloadAndInstall(relA)
            val errA = awaitPhase(updaterA, { it.phase == AppUpdatePhase.ERROR })
            assertTrue(errA.errorMessage.orEmpty().contains("存储空间不足"))
            assertEquals("Pre-flight low space must not open HTTP", 0, hits.get())
            assertTrue(platformA.updatesDir().listFiles().orEmpty().isEmpty())
        } finally {
            updaterA.close()
        }

        // Sub-case B: Unknown size passes 64 MB pre-flight, then post-header 50 MB + 32 MB > 70 MB aborts cleanly.
        val mediumSpace = AtomicLong(70L * 1024L * 1024L)
        val platformB = fakePlatform(usableSpace = mediumSpace)
        val updaterB = NativeAppUpdater(
            platform = platformB,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            val relB = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(apk = "/download/post-header-big.apk", size = null).getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            updaterB.startDownloadAndInstall(relB)
            val errB = awaitPhase(updaterB, { it.phase == AppUpdatePhase.ERROR })
            assertTrue(errB.errorMessage.orEmpty().contains("存储空间不足"))
            assertEquals(1, hits.get())
            assertTrue("Post-header abort must leave zero partial files", platformB.updatesDir().listFiles().orEmpty().isEmpty())
        } finally {
            updaterB.close()
        }

        // Sub-case C: Resumed 206 enforces resumeOffset + segment <= maxApkBytes without writing overflow.
        val platformC = fakePlatform()
        val updaterC = NativeAppUpdater(
            platform = platformC,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            maxApkBytesForTests = 2048L,
            minManualCheckMs = 0L,
        )
        try {
            updaterC.awaitStartupCleanup()
            val dirC = platformC.updatesDir().apply { mkdirs() }
            val relC = parseAppUpdateRelease(
                baseUrl,
                sampleMetaJson(versionCode = 77L, apk = "/download/resume-overflow.apk", size = null).getJSONObject("update"),
                allowLoopbackHttp = true,
            )!!
            File(dirC, "stu-assistant-v77.apk.part").writeBytes(serverBytes.copyOfRange(0, 1200))
            File(dirC, "stu-assistant-v77.apk.part.meta").writeText(
                JSONObject()
                    .put("versionCode", 77L)
                    .put("url", relC.downloadUrl)
                    .put("etag", "\"overflow-etag\"")
                    .put("totalBytes", 2048L)
                    .toString(),
            )
            updaterC.startDownloadAndInstall(relC)
            val errC = awaitPhase(updaterC, { it.phase == AppUpdatePhase.ERROR })
            assertEquals(AppUpdatePhase.ERROR, errC.phase)
            assertFalse(File(dirC, "stu-assistant-v77.apk.part").exists())
            assertFalse(File(dirC, "stu-assistant-v77.apk.part.meta").exists())
        } finally {
            updaterC.close()
        }
    }

    @Test
    fun formatUpdateTransferMetaFormatsTabularBytesAndThroughput() {
        val total = 19_293_798L // 18.4 MB
        val bytes48 = 9_261_024L // 8.8 MB
        val speed = (3.2 * 1024 * 1024).toLong()
        assertEquals("8.8 / 18.4 MB · 3.2 MB/s", formatUpdateTransferMeta(bytes48, total, speed))
        assertEquals("8.8 / 18.4 MB", formatUpdateTransferMeta(bytes48, total, 0L))
        assertEquals("已下载 8.8 MB · 512 KB/s", formatUpdateTransferMeta(bytes48, -1L, 512L * 1024L))
        assertEquals("正在连接…", formatUpdateTransferMeta(0L, -1L, 0L))
    }

    @Test
    fun dismissPromptPersistsSkipAndManualCheckClearsIt() = runBlocking {
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(versionCode = 75L) },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = false)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            assertTrue(updater.state.value.promptVisible)

            updater.dismissPrompt()
            assertFalse(updater.state.value.promptVisible)
            val skipDeadline = System.currentTimeMillis() + 2_000L
            while (platform.readSkippedVersionCode() != 75L && System.currentTimeMillis() < skipDeadline) {
                delay(15)
            }
            assertEquals(75L, platform.readSkippedVersionCode())

            // Background poll respects skip.
            updater.checkForUpdate(manual = false)
            delay(80)
            assertFalse(updater.state.value.promptVisible)

            // Manual check clears skip.
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE && it.manualCheckCompleted && !it.checking })
            assertEquals(0L, platform.readSkippedVersionCode())
        } finally {
            updater.close()
        }
    }

    @Test
    fun backgroundPollPreservesUpToDateAfterManualCheck() = runBlocking {
        val platform = fakePlatform()
        val fetchCount = AtomicInteger(0)
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = {
                fetchCount.incrementAndGet()
                sampleMetaJson(outdated = false)
            },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
        )
        try {
            // Initial silent poll keeps IDLE when already up to date.
            updater.checkForUpdate(manual = false)
            val initialDeadline = System.currentTimeMillis() + 2_000L
            while (fetchCount.get() < 1 && System.currentTimeMillis() < initialDeadline) delay(10)
            delay(40)
            assertEquals(AppUpdatePhase.IDLE, updater.state.value.phase)
            assertFalse(updater.state.value.checking)

            // Manual check transitions to UP_TO_DATE.
            updater.checkForUpdate(manual = true)
            val upToDate = awaitPhase(updater, { it.phase == AppUpdatePhase.UP_TO_DATE && !it.checking })
            assertEquals(AppUpdatePhase.UP_TO_DATE, upToDate.phase)
            assertFalse(upToDate.checking)

            // Subsequent silent background poll / onResume MUST preserve UP_TO_DATE (no reset to IDLE).
            updater.checkForUpdate(manual = false)
            val pollDeadline = System.currentTimeMillis() + 2_000L
            while (fetchCount.get() < 3 && System.currentTimeMillis() < pollDeadline) delay(10)
            delay(40)
            assertEquals(AppUpdatePhase.UP_TO_DATE, updater.state.value.phase)
            assertFalse(updater.state.value.checking)
        } finally {
            updater.close()
        }
    }

    @Test
    fun manualRecheckInAvailableKeepsLayoutPhaseAndTogglesChecking() = runBlocking {
        val gate = CountDownLatch(1)
        val allowGate = AtomicBoolean(false)
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = {
                if (allowGate.get()) {
                    gate.await(3, TimeUnit.SECONDS)
                }
                sampleMetaJson(versionCode = 75L)
            },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = false)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })

            allowGate.set(true)
            updater.checkForUpdate(manual = true)
            // Must keep AVAILABLE (no button-stack collapse to CHECKING) while setting checking = true.
            assertEquals(AppUpdatePhase.AVAILABLE, updater.state.value.phase)
            assertTrue(updater.state.value.checking)
            assertTrue(updater.state.value.isBusy)

            gate.countDown()
            val settled = awaitPhase(updater, { !it.checking })
            assertEquals(AppUpdatePhase.AVAILABLE, settled.phase)
            assertFalse(settled.checking)
            assertTrue(settled.manualCheckCompleted)
        } finally {
            gate.countDown()
            updater.close()
        }
    }

    @Test
    fun manualCheckHonorsMinimumSettleDuration() = runBlocking {
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(outdated = false) },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 90L,
        )
        try {
            val started = System.currentTimeMillis()
            updater.checkForUpdate(manual = true)
            assertEquals(AppUpdatePhase.CHECKING, updater.state.value.phase)
            assertTrue(updater.state.value.checking)

            val done = awaitPhase(updater, { it.phase == AppUpdatePhase.UP_TO_DATE && !it.checking })
            val elapsed = System.currentTimeMillis() - started
            assertEquals(AppUpdatePhase.UP_TO_DATE, done.phase)
            assertFalse(done.checking)
            assertTrue("Expected manual check settle >= 70ms, got ${elapsed}ms", elapsed >= 70L)
        } finally {
            updater.close()
        }
    }

    @Test
    fun untrustedUrlSuppressesDownloadUrlAndBrowserFallback() = runBlocking {
        val evilCrossOrigin = parseAppUpdateRelease(
            "https://stu.oyishi.asia",
            sampleMetaJson(apk = "https://evil.example/stu.apk").getJSONObject("update"),
        )!!
        assertEquals("", evilCrossOrigin.downloadUrl)

        val evilHttp = parseAppUpdateRelease(
            "https://stu.oyishi.asia",
            sampleMetaJson(apk = "http://stu.oyishi.asia/download/stu.apk").getJSONObject("update"),
        )!!
        assertEquals("", evilHttp.downloadUrl)

        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson(apk = "https://evil.example/stu.apk") },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
        )
        try {
            updater.startDownloadAndInstall(evilCrossOrigin)
            val err = updater.state.value
            assertEquals(AppUpdatePhase.ERROR, err.phase)
            assertTrue(err.errorMessage.orEmpty().contains("拦截"))
            assertFalse("Untrusted URL must not offer browser fallback", err.showBrowserFallback)
            assertEquals("", err.release?.downloadUrl)
        } finally {
            updater.close()
        }
    }

    @Test
    fun cancelDuringArchiveVerificationDoesNotLaunchInstaller() = runBlocking {
        val apkBytes = syntheticApkBytes(2048)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }
        val verifyEntered = CountDownLatch(1)
        val allowVerifyFinish = CountDownLatch(1)
        val platform = FakeUpdatePlatform(
            dir = File(tempDir, "updates"),
            version = "1.2.2" to 70L,
            canInstallFlag = AtomicBoolean(true),
            verifyRef = AtomicReference(ApkVerificationResult.Valid),
            usableSpaceRef = AtomicLong(2L * 1024L * 1024L * 1024L),
            pendingInstallRef = AtomicReference(null),
            onVerifyArchive = {
                verifyEntered.countDown()
                allowVerifyFinish.await(5, TimeUnit.SECONDS)
            },
        )
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            assertTrue("Expected archive verification to start", verifyEntered.await(3, TimeUnit.SECONDS))

            updater.cancelDownload()
            allowVerifyFinish.countDown()

            val afterCancel = awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            assertEquals(AppUpdatePhase.AVAILABLE, afterCancel.phase)
            assertEquals(0L, afterCancel.installSignal)
            assertNull(afterCancel.verifiedApkPath)
        } finally {
            allowVerifyFinish.countDown()
            updater.close()
        }
    }

    @Test
    fun malformedVersionMetaReportsErrorInsteadOfUpToDate() = runBlocking {
        val payload = AtomicReference(JSONObject())
        val platform = fakePlatform()
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { payload.get() },
            serverProvider = { "https://stu.oyishi.asia" },
            ioDispatcher = Dispatchers.IO,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            val missingOutdated = awaitPhase(updater, { !it.checking && it.phase != AppUpdatePhase.CHECKING })
            assertEquals(AppUpdatePhase.ERROR, missingOutdated.phase)
            assertFalse(missingOutdated.showBrowserFallback)

            payload.set(JSONObject().put("outdated", true).put("update", JSONObject()))
            updater.checkForUpdate(manual = true)
            val malformedUpdate = awaitPhase(updater, { !it.checking && it.phase != AppUpdatePhase.CHECKING })
            assertEquals(AppUpdatePhase.ERROR, malformedUpdate.phase)
            assertFalse(malformedUpdate.showBrowserFallback)
        } finally {
            updater.close()
        }
    }

    @Test
    fun missingCachedApkSurfacesErrorAndClearAwaitingPermissionResetsPendingState() = runBlocking {
        val apkBytes = syntheticApkBytes(2048)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
                ex.sendResponseHeaders(200, apkBytes.size.toLong())
                ex.responseBody.use { it.write(apkBytes) }
            }
        }
        val canInstall = AtomicBoolean(false)
        val platform = fakePlatform(canInstall = canInstall)
        val updater = NativeAppUpdater(
            platform = platform,
            fetchVersionMeta = { sampleMetaJson() },
            serverProvider = { baseUrl },
            ioDispatcher = Dispatchers.IO,
            allowLoopbackHttpForTests = true,
            minApkBytesForTests = 512L,
            minManualCheckMs = 0L,
        )
        try {
            updater.checkForUpdate(manual = true)
            awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            updater.startDownloadAndInstall()
            val ready = awaitPhase(updater, { it.phase == AppUpdatePhase.READY_TO_INSTALL })

            // Simulate fallback installer path clearing awaiting permission state.
            updater.markAwaitingInstallPermission()
            assertNotNull(platform.readPendingInstall())
            updater.clearAwaitingInstallPermission()
            assertNull(platform.readPendingInstall())
            assertNull(updater.onForegroundResumed())
            assertFalse(updater.state.value.showBrowserFallback)

            // Simulate OS evicting the cached APK before tapping install.
            assertTrue(File(ready.verifiedApkPath!!).delete())
            assertNull(updater.requestInstallNow())
            val afterEviction = updater.state.value
            assertEquals(AppUpdatePhase.AVAILABLE, afterEviction.phase)
            assertTrue(
                "Cache eviction error must surface in UI text",
                updateSectionErrorText(afterEviction).orEmpty().contains("清理"),
            )
        } finally {
            updater.close()
        }
    }

    private class FakeUpdatePlatform(
        private val dir: File,
        private val version: Pair<String, Long>,
        private val canInstallFlag: AtomicBoolean,
        private val verifyRef: AtomicReference<ApkVerificationResult>,
        private val usableSpaceRef: AtomicLong,
        private val pendingInstallRef: AtomicReference<Pair<Long, Long>?>,
        private val onVerifyArchive: (() -> Unit)? = null,
    ) : AppUpdatePlatform {
        private val skipped = AtomicLong(0L)

        override fun currentPackageName(): String = "com.stuassistant.app"
        override fun currentVersion(): Pair<String, Long> = version
        override fun updatesDir(): File = dir
        override fun readSkippedVersionCode(): Long = skipped.get()
        override fun writeSkippedVersionCode(versionCode: Long) = skipped.set(versionCode)
        override fun clearSkippedVersionCode() = skipped.set(0L)
        override fun canRequestPackageInstalls(): Boolean = canInstallFlag.get()
        override fun verifyArchive(
            apkFile: File,
            release: AppUpdateRelease,
            currentVersionCode: Long,
        ): ApkVerificationResult {
            onVerifyArchive?.invoke()
            return verifyRef.get()
        }
        override fun usableSpaceBytes(dir: File): Long = usableSpaceRef.get()
        override fun readPendingInstall(): Pair<Long, Long>? = pendingInstallRef.get()
        override fun writePendingInstall(versionCode: Long, requestedAtMs: Long) {
            pendingInstallRef.set(versionCode to requestedAtMs)
        }
        override fun clearPendingInstall() {
            pendingInstallRef.set(null)
        }
    }
}

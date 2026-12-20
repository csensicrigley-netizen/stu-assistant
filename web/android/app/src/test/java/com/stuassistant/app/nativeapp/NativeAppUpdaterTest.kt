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
    ): FakeUpdatePlatform = FakeUpdatePlatform(
        dir = File(tempDir, "updates"),
        version = versionName to versionCode,
        canInstallFlag = canInstall,
        verifyRef = verifyResult,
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
    fun permissionRoundTripResumesInstallAutomaticallyOnForeground() = runBlocking {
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
            val needPerm = awaitPhase(updater, { it.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION })
            assertEquals(AppUpdatePhase.NEED_INSTALL_PERMISSION, needPerm.phase)
            assertEquals(0L, needPerm.installSignal)

            // User grants "Install unknown apps" in system settings and returns to foreground.
            canInstall.set(true)
            val file = updater.onForegroundResumed()
            assertNotNull(file)
            assertEquals(AppUpdatePhase.READY_TO_INSTALL, updater.state.value.phase)
            assertEquals(1L, updater.state.value.installSignal)
        } finally {
            updater.close()
        }
    }

    @Test
    fun cancelDuringStreamDeletesPartFileAndReturnsToAvailable() = runBlocking {
        val started = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val baseUrl = startHttpServer { http ->
            http.createContext("/download/stu-assistant.apk") { ex ->
                ex.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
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

            updater.cancelDownload()
            val afterCancel = awaitPhase(updater, { it.phase == AppUpdatePhase.AVAILABLE })
            assertEquals(AppUpdatePhase.AVAILABLE, afterCancel.phase)
            assertFalse(File(platform.updatesDir(), "stu-assistant-v75.apk.part").exists())
        } finally {
            releaseServer.countDown()
            updater.close()
        }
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

    private class FakeUpdatePlatform(
        private val dir: File,
        private val version: Pair<String, Long>,
        private val canInstallFlag: AtomicBoolean,
        private val verifyRef: AtomicReference<ApkVerificationResult>,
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
        ): ApkVerificationResult = verifyRef.get()
    }
}

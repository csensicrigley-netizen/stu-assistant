package com.stuassistant.app.nativeapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stuassistant.app.NativeActivity
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeAppUpdaterInstrumentedTest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val context
        get() = instrumentation.targetContext

    @Test
    @Suppress("DEPRECATION")
    fun manifestDeclaresRequestInstallPackagesPermission() {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val permissions = info.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "Expected REQUEST_INSTALL_PACKAGES in debug/product manifest",
            Manifest.permission.REQUEST_INSTALL_PACKAGES in permissions,
        )
    }

    @Test
    fun fileProviderServesCachedUpdateApkWithReadGrantIntent() {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "stu-assistant-v999999.apk")
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x11, 0x22, 0x33, 0x44)
        try {
            apkFile.writeBytes(payload)
            val intent = buildApkInstallIntent(context, apkFile)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("application/vnd.android.package-archive", intent.type)
            assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
            val uri = intent.data
            assertNotNull(uri)
            assertEquals("content", uri!!.scheme)
            assertEquals("${context.packageName}.fileprovider", uri.authority)

            val readBack = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            assertArrayEquals(payload, readBack)
        } finally {
            apkFile.delete()
        }
    }

    @Test
    fun androidPlatformRejectsCorruptArchiveSafely() {
        val platform = AndroidAppUpdatePlatform(context)
        val badFile = File(platform.updatesDir().apply { mkdirs() }, "stu-assistant-v999998.apk")
        try {
            badFile.writeBytes(ByteArray(2048) { 0x41 })
            val release = AppUpdateRelease(
                versionName = "9.9.9",
                versionCode = 999_998L,
                apkPathOrUrl = "/download/stu-assistant.apk",
                downloadUrl = "https://stu.oyishi.asia/download/stu-assistant.apk",
                notes = emptyList(),
                mandatory = false,
            )
            val result = platform.verifyArchive(badFile, release, currentVersionCode = 70L)
            assertTrue("Corrupt APK must be rejected", result is ApkVerificationResult.Invalid)
        } finally {
            badFile.delete()
        }
    }

    @Test
    fun updaterVisualStatesRenderWithoutError() {
        val captureDir = InstrumentationRegistry.getArguments()
            .getString("captureDir")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { File(it).apply { mkdirs() } }

        val sampleTotalBytes = 19_293_798L // 18.4 MB
        val sample48Bytes = 9_261_024L // 48% · 8.8 / 18.4 MB
        val sample64Bytes = 12_348_031L // 64% · 11.8 / 18.4 MB
        val sampleSpeed48 = (3.2 * 1024 * 1024).toLong() // 3.2 MB/s
        val sampleSpeed64 = (3.6 * 1024 * 1024).toLong() // 3.6 MB/s
        val sampleRelease = AppUpdateRelease(
            versionName = "1.3.0",
            versionCode = 75L,
            apkPathOrUrl = "/download/stu-assistant.apk",
            downloadUrl = "https://stu.oyishi.asia/download/stu-assistant.apk",
            notes = listOf(
                "支持应用内一键下载与签名完整性校验",
                "优化更新卡片零跳动过渡与液态玻璃进度胶囊",
            ),
            mandatory = false,
            expectedSizeBytes = sampleTotalBytes,
        )

        val intent = Intent(context, NativeActivity::class.java)
            .putExtra("preview", true)
            .putExtra("now", "2026-11-24T09:42:00+08:00")
        val scenario = ActivityScenario.launch<NativeActivity>(intent)
        try {
            // Wait for launch reveal + bottom navigation to be interactive, dismissing any welcome or announcement modal.
            val meTabBounds = awaitBounds("Bottom tab '我的' never appeared", timeoutMs = 15_000L, dismissModals = true) { node ->
                node.contentDescription?.toString()?.startsWith("我的") == true ||
                    node.text?.toString() == "我的"
            }
            lateinit var updater: NativeAppUpdater
            scenario.onActivity { activity ->
                updater = activity.storeForTests.updater
            }

            fun captureScreenshot(screenshotName: String) {
                if (captureDir != null) {
                    val shot = instrumentation.uiAutomation.takeScreenshot()
                    if (shot != null) {
                        try {
                            File(captureDir, screenshotName).outputStream().use { out ->
                                shot.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                        } finally {
                            shot.recycle()
                        }
                    }
                }
            }

            fun driveAndCapture(
                state: AppUpdateState,
                expectedTexts: List<String>,
                screenshotName: String,
                settleMs: Long = 360L,
            ) {
                updater.setStateForTesting(state)
                expectedTexts.forEach { expectedText ->
                    awaitCondition("Expected UI text '$expectedText' not rendered") {
                        findVisibleNode { node ->
                            node.text?.toString()?.contains(expectedText) == true ||
                                node.contentDescription?.toString()?.contains(expectedText) == true
                        } != null
                    }
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(settleMs)
                captureScreenshot(screenshotName)
            }

            // 1) Floating NativeUpdatePrompt on home screen: AVAILABLE & DOWNLOADING (64% + 3.6 MB/s + ×).
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.AVAILABLE,
                    release = sampleRelease,
                    promptVisible = true,
                ),
                expectedTexts = listOf("新版本 1.3.0", "立即更新"),
                screenshotName = "01_prompt_available.png",
            )
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.DOWNLOADING,
                    release = sampleRelease,
                    downloadedBytes = sample64Bytes,
                    totalBytes = sampleTotalBytes,
                    bytesPerSecond = sampleSpeed64,
                    promptVisible = true,
                ),
                expectedTexts = listOf("64%", "3.6 MB/s", "取消下载"),
                screenshotName = "02_prompt_downloading_64.png",
                settleMs = 420L,
            )

            // Hide floating prompt cleanly before opening Me -> About -> NativeUpdateSection.
            updater.setStateForTesting(
                AppUpdateState(
                    phase = AppUpdatePhase.IDLE,
                    release = null,
                    promptVisible = false,
                ),
            )
            instrumentation.waitForIdleSync()
            SystemClock.sleep(220L)

            // 2) Navigate to 我的, capture cleaned-up Me overview, then open 关于 STU 助手.
            tap(meTabBounds)
            val aboutRowBounds = awaitBoundsWithScroll("Row '关于 STU 助手' never appeared") { node ->
                node.text?.toString()?.contains("关于 STU 助手") == true ||
                    node.contentDescription?.toString()?.contains("关于 STU 助手") == true
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(280L)
            captureScreenshot("07_me_overview.png")

            tap(aboutRowBounds)
            awaitCondition("About page updater card never appeared") {
                findVisibleNode { it.text?.toString()?.contains("版本与更新") == true } != null
            }
            instrumentation.waitForIdleSync()

            // 3) Drive NativeUpdateSection through every key visual state, starting with IDLE -> UP_TO_DATE 0px-jump check.
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.IDLE,
                    release = null,
                    promptVisible = false,
                ),
                expectedTexts = listOf("当前版本", "检查更新"),
                screenshotName = "00_about_idle.png",
            )
            val idleButtonBounds = awaitBounds("Idle '检查更新' button not found") {
                it.text?.toString() == "检查更新"
            }
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.UP_TO_DATE,
                    release = null,
                    manualCheckCompleted = true,
                    promptVisible = false,
                ),
                expectedTexts = listOf("已是最新", "检查更新"),
                screenshotName = "00b_about_uptodate.png",
            )
            val upToDateButtonBounds = awaitBounds("Up-to-date '检查更新' button not found") {
                it.text?.toString() == "检查更新"
            }
            assertEquals(
                "IDLE -> UP_TO_DATE must not shift the '检查更新' button vertically",
                idleButtonBounds.top,
                upToDateButtonBounds.top,
            )

            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.AVAILABLE,
                    release = sampleRelease,
                    promptVisible = false,
                ),
                expectedTexts = listOf("立即更新"),
                screenshotName = "03_about_available.png",
            )
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.DOWNLOADING,
                    release = sampleRelease,
                    downloadedBytes = sample48Bytes,
                    totalBytes = sampleTotalBytes,
                    bytesPerSecond = sampleSpeed48,
                    promptVisible = false,
                ),
                expectedTexts = listOf("8.8 / 18.4 MB · 3.2 MB/s", "48%", "取消下载"),
                screenshotName = "04_about_downloading_48.png",
                settleMs = 420L,
            )
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.VERIFYING,
                    release = sampleRelease,
                    downloadedBytes = sampleTotalBytes,
                    totalBytes = sampleTotalBytes,
                    promptVisible = false,
                ),
                expectedTexts = listOf("校验安装包…"),
                screenshotName = "05_about_verifying.png",
            )
            driveAndCapture(
                state = AppUpdateState(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    release = sampleRelease,
                    downloadedBytes = sampleTotalBytes,
                    totalBytes = sampleTotalBytes,
                    showBrowserFallback = true,
                    promptVisible = false,
                ),
                expectedTexts = listOf("立即安装", "改用浏览器下载"),
                screenshotName = "06_about_ready_fallback.png",
                settleMs = 420L,
            )
        } finally {
            scenario.close()
            AcademicClock.setPreviewTime(null)
        }
    }

    private fun findVisibleNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        runCatching { instrumentation.uiAutomation.clearCache() }
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser && predicate(node)) return node
            repeat(node.childCount) { idx -> node.getChild(idx)?.let(queue::addLast) }
        }
        return null
    }

    private fun dismissKnownModalsIfPresent() {
        val modalButton = findVisibleNode { node ->
            val t = node.text?.toString().orEmpty()
            val d = node.contentDescription?.toString().orEmpty()
            t == "下次再说" || t == "关闭" || t == "暂不连接，直接进入主页" || d == "关闭" || t == "Wait"
        } ?: return
        val rect = Rect()
        modalButton.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            tap(rect)
            SystemClock.sleep(300)
        }
    }

    private fun awaitCondition(
        message: String,
        timeoutMs: Long = 10_000L,
        dismissModals: Boolean = false,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            if (dismissModals) dismissKnownModalsIfPresent()
            SystemClock.sleep(50)
        }
        assertTrue(message, condition())
    }

    private fun awaitBounds(
        message: String,
        timeoutMs: Long = 10_000L,
        dismissModals: Boolean = false,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): Rect {
        var found: Rect? = null
        awaitCondition(message, timeoutMs = timeoutMs, dismissModals = dismissModals) {
            val node = findVisibleNode(predicate) ?: return@awaitCondition false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                found = rect
                true
            } else {
                false
            }
        }
        return requireNotNull(found)
    }

    private fun awaitBoundsWithScroll(message: String, predicate: (AccessibilityNodeInfo) -> Boolean): Rect {
        val deadline = SystemClock.uptimeMillis() + 8_000L
        var swiped = false
        while (SystemClock.uptimeMillis() < deadline) {
            val node = findVisibleNode(predicate)
            if (node != null) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) return rect
            }
            if (!swiped && SystemClock.uptimeMillis() > deadline - 5_500L) {
                swiped = true
                val metrics = context.resources.displayMetrics
                val x = metrics.widthPixels * 0.5f
                swipeVertical(x, metrics.heightPixels * 0.72f, metrics.heightPixels * 0.28f)
            }
            SystemClock.sleep(30)
        }
        return awaitBounds(message, predicate = predicate)
    }

    private fun tap(bounds: Rect) {
        val down = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        injectTouch(MotionEvent.ACTION_DOWN, down, x, y)
        try {
            SystemClock.sleep(30)
            injectTouch(MotionEvent.ACTION_UP, down, x, y)
        } catch (error: Throwable) {
            runCatching { injectTouch(MotionEvent.ACTION_CANCEL, down, x, y) }
            throw error
        }
    }

    private fun swipeVertical(x: Float, startY: Float, endY: Float) {
        val down = SystemClock.uptimeMillis()
        injectTouch(MotionEvent.ACTION_DOWN, down, x, startY)
        try {
            val steps = 8
            for (i in 1..steps) {
                val y = startY + (endY - startY) * (i.toFloat() / steps)
                SystemClock.sleep(16)
                injectTouch(MotionEvent.ACTION_MOVE, down, x, y)
            }
            SystemClock.sleep(16)
            injectTouch(MotionEvent.ACTION_UP, down, x, endY)
        } catch (error: Throwable) {
            runCatching { injectTouch(MotionEvent.ACTION_CANCEL, down, x, endY) }
            throw error
        }
    }

    private fun injectTouch(action: Int, downTime: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            assertTrue("Pointer event rejected", instrumentation.uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }
}

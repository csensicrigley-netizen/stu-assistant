package com.stuassistant.app.nativeapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeAppUpdaterInstrumentedTest {

    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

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
}

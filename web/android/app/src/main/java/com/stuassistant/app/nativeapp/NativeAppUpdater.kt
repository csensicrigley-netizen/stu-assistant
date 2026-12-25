package com.stuassistant.app.nativeapp

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

private const val UPDATE_PREFS_NAME = "native-updates"
private const val UPDATE_SKIP_KEY = "skip"
private const val UPDATE_PENDING_INSTALL_CODE_KEY = "pending_install_code"
private const val UPDATE_PENDING_INSTALL_AT_KEY = "pending_install_at"
internal const val UPDATE_PENDING_INSTALL_TTL_MS = 5L * 60L * 1000L
internal const val UPDATE_STALE_APK_TTL_MS = 3L * 24L * 60L * 60L * 1000L
private const val UPDATE_CACHE_DIR = "updates"
private const val UPDATE_MIME_APK = "application/vnd.android.package-archive"
private const val UPDATE_INSTALL_REQUEST_CODE = 0x5354
private const val UPDATE_MAX_REDIRECTS = 3
private const val UPDATE_PROGRESS_THROTTLE_MS = 80L
private const val UPDATE_THROUGHPUT_WARMUP_MS = 150L
private const val UPDATE_THROUGHPUT_WINDOW_MS = 250L
private const val UPDATE_MIN_MANUAL_CHECK_MS = 220L
private const val UPDATE_IO_BUFFER_BYTES = 32 * 1024
internal const val UPDATE_DEFAULT_MIN_APK_BYTES = 64L * 1024L
internal const val UPDATE_MAX_APK_BYTES = 256L * 1024L * 1024L
internal const val UPDATE_MIN_FREE_MARGIN_BYTES = 32L * 1024L * 1024L
internal const val UPDATE_UNKNOWN_SIZE_MIN_FREE_BYTES = 64L * 1024L * 1024L
private val UPDATE_SHA256_REGEX = Regex("^[0-9a-f]{64}$")
private val UPDATE_CONTENT_RANGE_REGEX = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$")
private val UPDATE_APK_NAME_REGEX = Regex("^stu-assistant-v(\\d+)\\.apk$")
private val UPDATE_PART_NAME_REGEX = Regex("^stu-assistant-v(\\d+)\\.apk\\.part(?:\\.meta)?$")

@Immutable
data class AppUpdateRelease(
    val versionName: String,
    val versionCode: Long,
    val apkPathOrUrl: String,
    val downloadUrl: String,
    val notes: List<String>,
    val mandatory: Boolean,
    val sha256: String? = null,
    val expectedSizeBytes: Long? = null,
)

enum class AppUpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    VERIFYING,
    READY_TO_INSTALL,
    ERROR,
}

@Immutable
data class AppUpdateState(
    val phase: AppUpdatePhase = AppUpdatePhase.IDLE,
    val release: AppUpdateRelease? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val bytesPerSecond: Long = 0L,
    val verifiedApkPath: String? = null,
    val errorMessage: String? = null,
    val manualCheckCompleted: Boolean = false,
    val checking: Boolean = false,
    val promptVisible: Boolean = false,
    val installSignal: Long = 0L,
    val showBrowserFallback: Boolean = false,
) {
    val progressFraction: Float?
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }

    val isBusy: Boolean
        get() = checking ||
            phase == AppUpdatePhase.CHECKING ||
            phase == AppUpdatePhase.DOWNLOADING ||
            phase == AppUpdatePhase.VERIFYING
}

internal sealed interface ApkVerificationResult {
    data object Valid : ApkVerificationResult
    data class Invalid(val userMessage: String) : ApkVerificationResult
}

internal fun interface ApkArchiveVerifier {
    fun verify(apkFile: File, release: AppUpdateRelease, currentVersionCode: Long): ApkVerificationResult
}

internal interface AppUpdatePlatform {
    fun currentPackageName(): String
    fun currentVersion(): Pair<String, Long>
    fun updatesDir(): File
    fun readSkippedVersionCode(): Long
    fun writeSkippedVersionCode(versionCode: Long)
    fun clearSkippedVersionCode()
    fun canRequestPackageInstalls(): Boolean
    fun verifyArchive(apkFile: File, release: AppUpdateRelease, currentVersionCode: Long): ApkVerificationResult
    fun usableSpaceBytes(dir: File): Long
    fun readPendingInstall(): Pair<Long, Long>? = null
    fun writePendingInstall(versionCode: Long, requestedAtMs: Long) {}
    fun clearPendingInstall() {}
}

internal fun normalizeSha256Hex(raw: String?): String? {
    val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return clean.takeIf { UPDATE_SHA256_REGEX.matches(it) }
}

internal fun resolveAndValidateApkUrl(
    server: String,
    apkPathOrUrl: String,
    allowLoopbackHttp: Boolean = false,
): HttpUrl? {
    val serverUrl = server.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
    val rawCandidate = apkPathOrUrl.trim().ifBlank { "/download/stu-assistant.apk" }
    val resolved = when {
        rawCandidate.startsWith("https://", ignoreCase = true) ||
            rawCandidate.startsWith("http://", ignoreCase = true) -> rawCandidate.toHttpUrlOrNull()
        else -> serverUrl.resolve("/" + rawCandidate.trimStart('/'))
    } ?: return null
    return validateSameOriginApkUrl(serverUrl, resolved, allowLoopbackHttp)
}

internal fun validateSameOriginApkUrl(
    serverUrl: HttpUrl,
    targetUrl: HttpUrl,
    allowLoopbackHttp: Boolean = false,
): HttpUrl? {
    val loopbackAllowed = allowLoopbackHttp &&
        targetUrl.scheme == "http" &&
        (targetUrl.host == "127.0.0.1" || targetUrl.host.equals("localhost", ignoreCase = true))
    if (targetUrl.scheme != "https" && !loopbackAllowed) return null
    if (!targetUrl.host.equals(serverUrl.host, ignoreCase = true)) return null
    if (targetUrl.port != serverUrl.port) return null
    return targetUrl
}

internal fun parseAppUpdateRelease(
    server: String,
    json: JSONObject?,
    allowLoopbackHttp: Boolean = false,
): AppUpdateRelease? {
    if (json == null) return null
    val versionName = json.optString("versionName").trim()
    val versionCode = json.optLong("versionCode", -1L)
    if (versionName.isBlank() || versionCode <= 0L) return null
    val rawApk = json.optString("apk").trim().ifBlank { "/download/stu-assistant.apk" }
    val validatedUrl = resolveAndValidateApkUrl(server, rawApk, allowLoopbackHttp)
    val notes = buildList {
        val arr = json.optJSONArray("notes")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i).trim()
                if (item.isNotBlank()) add(item)
            }
        }
    }
    val sha256 = normalizeSha256Hex(json.optString("sha256", ""))
    val rawSize = json.optLong("size", -1L)
    val expectedSize = rawSize.takeIf { it in 1L..UPDATE_MAX_APK_BYTES }
    return AppUpdateRelease(
        versionName = versionName,
        versionCode = versionCode,
        apkPathOrUrl = rawApk,
        downloadUrl = validatedUrl?.toString().orEmpty(),
        notes = notes,
        mandatory = json.optBoolean("mandatory", false),
        sha256 = sha256,
        expectedSizeBytes = expectedSize,
    )
}

internal fun isZipApkHeader(file: File): Boolean {
    if (!file.isFile || file.length() < 4L) return false
    val header = ByteArray(4)
    val read = FileInputStream(file).use { it.read(header) }
    return read == 4 &&
        header[0] == 0x50.toByte() &&
        header[1] == 0x4B.toByte() &&
        header[2] == 0x03.toByte() &&
        header[3] == 0x04.toByte()
}

internal fun computeFileSha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(UPDATE_IO_BUFFER_BYTES)
    FileInputStream(file).use { input ->
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().toLowerHex()
}

internal fun verifyDownloadedApkFile(
    file: File,
    release: AppUpdateRelease,
    computedSha256: String? = null,
    expectedContentLength: Long = -1L,
    minApkBytes: Long = UPDATE_DEFAULT_MIN_APK_BYTES,
    maxApkBytes: Long = UPDATE_MAX_APK_BYTES,
): ApkVerificationResult {
    if (!file.isFile) return ApkVerificationResult.Invalid("安装包丢失，请重试")
    val length = file.length()
    if (length < minApkBytes) {
        return ApkVerificationResult.Invalid("安装包损坏，请重试")
    }
    if (length > maxApkBytes) {
        return ApkVerificationResult.Invalid("安装包体积异常")
    }
    if (expectedContentLength > 0L && length != expectedContentLength) {
        return ApkVerificationResult.Invalid("安装包下载不完整")
    }
    if (release.expectedSizeBytes != null && length != release.expectedSizeBytes) {
        return ApkVerificationResult.Invalid("安装包大小不匹配")
    }
    if (!isZipApkHeader(file)) {
        return ApkVerificationResult.Invalid("服务器返回无效安装包")
    }
    val expectedSha = release.sha256
    if (expectedSha != null) {
        val actualSha = computedSha256?.lowercase(Locale.ROOT) ?: computeFileSha256Hex(file)
        if (actualSha != expectedSha) {
            return ApkVerificationResult.Invalid("安装包校验失败，请重试")
        }
    }
    return ApkVerificationResult.Valid
}

internal fun formatUpdateByteProgress(downloadedBytes: Long, totalBytes: Long): String {
    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes.coerceAtLeast(0L) / (1024.0 * 1024.0))
    return if (totalBytes > 0L) {
        val pct = ((downloadedBytes.coerceAtMost(totalBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        "$pct% · ${mb(downloadedBytes)} / ${mb(totalBytes)}"
    } else if (downloadedBytes > 0L) {
        "已下载 ${mb(downloadedBytes)}"
    } else {
        "正在连接…"
    }
}

internal fun formatUpdateTransferMeta(
    downloadedBytes: Long,
    totalBytes: Long,
    bytesPerSecond: Long = 0L,
): String {
    fun mbNum(bytes: Long): String = String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L) / (1024.0 * 1024.0))
    val base = when {
        totalBytes > 0L -> "${mbNum(downloadedBytes.coerceAtMost(totalBytes))} / ${mbNum(totalBytes)} MB"
        downloadedBytes > 0L -> "已下载 ${mbNum(downloadedBytes)} MB"
        else -> "正在连接…"
    }
    if (bytesPerSecond <= 0L || downloadedBytes <= 0L) return base
    val speed = if (bytesPerSecond >= 1024L * 1024L) {
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
    } else {
        String.format(Locale.US, "%.0f KB/s", (bytesPerSecond / 1024.0).coerceAtLeast(1.0))
    }
    return "$base · $speed"
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext?.findActivity()
    else -> null
}

@Suppress("DEPRECATION")
internal fun buildApkInstallIntent(
    context: Context,
    apkFile: File,
    action: String = Intent.ACTION_VIEW,
): Intent {
    val authority = "${context.packageName}.fileprovider"
    val uri = FileProvider.getUriForFile(context, authority, apkFile)
    return Intent(action).apply {
        setDataAndType(uri, UPDATE_MIME_APK)
        clipData = ClipData.newRawUri("apk", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, context.packageName)
        if (context.findActivity() == null) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}

@Suppress("DEPRECATION")
internal fun launchApkInstaller(context: Context, apkFile: File): Boolean {
    if (!apkFile.isFile) return false
    return runCatching {
        val pm = context.packageManager
        val installIntent = buildApkInstallIntent(context, apkFile, Intent.ACTION_INSTALL_PACKAGE)
        val viewIntent = buildApkInstallIntent(context, apkFile, Intent.ACTION_VIEW)
        val installTargets = pm.queryIntentActivities(installIntent, PackageManager.MATCH_DEFAULT_ONLY)
        val viewTargets = pm.queryIntentActivities(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
        val chosen = if (installTargets.isNotEmpty()) installIntent else viewIntent
        val uri = chosen.data
        if (uri != null) {
            val packages = buildSet {
                installTargets.forEach { it.activityInfo?.packageName?.let(::add) }
                viewTargets.forEach { it.activityInfo?.packageName?.let(::add) }
            }
            for (pkg in packages) {
                if (pkg.isNotBlank()) {
                    runCatching {
                        context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }
        val activity = context.findActivity()
        if (activity != null) {
            runCatching {
                activity.startActivityForResult(chosen, UPDATE_INSTALL_REQUEST_CODE)
            }.recoverCatching {
                activity.startActivity(chosen)
            }.getOrThrow()
        } else {
            context.startActivity(chosen)
        }
        true
    }.getOrDefault(false)
}

internal fun openUnknownSourcesSettings(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        )
        val activity = context.findActivity()
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        true
    }.getOrDefault(false)
}

private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
    for (b in this@toLowerHex) {
        val v = b.toInt() and 0xFF
        append("0123456789abcdef"[v ushr 4])
        append("0123456789abcdef"[v and 0x0F])
    }
}

@Suppress("DEPRECATION")
private fun packageSignerSha256Set(info: PackageInfo?): Set<String> {
    if (info == null) return emptySet()
    val fromSigningInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.signingInfo?.let { signingInfo ->
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        }
    } else {
        null
    }
    val signatures = fromSigningInfo?.takeIf { it.isNotEmpty() } ?: info.signatures ?: return emptySet()
    return signatures.mapNotNull { sig ->
        runCatching {
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).toLowerHex()
        }.getOrNull()
    }.toSet()
}

@Suppress("DEPRECATION")
internal class AndroidAppUpdatePlatform(
    private val app: Context,
) : AppUpdatePlatform {
    private val prefs by lazy { app.getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE) }

    override fun currentPackageName(): String = app.packageName

    override fun currentVersion(): Pair<String, Long> = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        (info.versionName ?: "") to code
    }.getOrDefault("" to 0L)

    override fun updatesDir(): File = File(app.cacheDir, UPDATE_CACHE_DIR)

    override fun readSkippedVersionCode(): Long = prefs.getLong(UPDATE_SKIP_KEY, 0L)

    override fun writeSkippedVersionCode(versionCode: Long) {
        prefs.edit { putLong(UPDATE_SKIP_KEY, versionCode) }
    }

    override fun clearSkippedVersionCode() {
        prefs.edit { remove(UPDATE_SKIP_KEY) }
    }

    override fun canRequestPackageInstalls(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || app.packageManager.canRequestPackageInstalls()

    override fun usableSpaceBytes(dir: File): Long {
        val target = if (dir.exists()) dir else (dir.parentFile ?: app.cacheDir)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val allocatable = runCatching {
                val sm = app.getSystemService(StorageManager::class.java)
                sm?.getAllocatableBytes(sm.getUuidForPath(target))
            }.getOrNull()
            if (allocatable != null && allocatable >= 0L) return allocatable
        }
        return runCatching { StatFs(target.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
    }

    override fun readPendingInstall(): Pair<Long, Long>? {
        val code = prefs.getLong(UPDATE_PENDING_INSTALL_CODE_KEY, 0L)
        val at = prefs.getLong(UPDATE_PENDING_INSTALL_AT_KEY, 0L)
        return if (code > 0L && at > 0L) code to at else null
    }

    override fun writePendingInstall(versionCode: Long, requestedAtMs: Long) {
        prefs.edit {
            putLong(UPDATE_PENDING_INSTALL_CODE_KEY, versionCode)
            putLong(UPDATE_PENDING_INSTALL_AT_KEY, requestedAtMs)
        }
    }

    override fun clearPendingInstall() {
        prefs.edit {
            remove(UPDATE_PENDING_INSTALL_CODE_KEY)
            remove(UPDATE_PENDING_INSTALL_AT_KEY)
        }
    }

    override fun verifyArchive(
        apkFile: File,
        release: AppUpdateRelease,
        currentVersionCode: Long,
    ): ApkVerificationResult {
        val pm = app.packageManager
        val primaryFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(primaryFlags.toLong()),
            )
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, primaryFlags)
        } ?: return ApkVerificationResult.Invalid("无法解析安装包")
        val installedPackage = app.packageName
        val archivePackage = archiveInfo.packageName.orEmpty()
        if (archivePackage != installedPackage) {
            return ApkVerificationResult.Invalid("安装包标识不匹配")
        }
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            archiveInfo.versionCode.toLong()
        }
        if (archiveVersionCode <= currentVersionCode) {
            return ApkVerificationResult.Invalid("安装包版本不高于当前版本")
        }
        val installedInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    installedPackage,
                    PackageManager.PackageInfoFlags.of(primaryFlags.toLong()),
                )
            } else {
                pm.getPackageInfo(installedPackage, primaryFlags)
            }
        }.getOrNull()
        val installedSigners = packageSignerSha256Set(installedInfo).ifEmpty {
            runCatching {
                packageSignerSha256Set(pm.getPackageInfo(installedPackage, PackageManager.GET_SIGNATURES))
            }.getOrDefault(emptySet())
        }
        val archiveSigners = packageSignerSha256Set(archiveInfo).ifEmpty {
            runCatching {
                packageSignerSha256Set(pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES))
            }.getOrDefault(emptySet())
        }
        if (installedSigners.isEmpty() || archiveSigners.isEmpty() || archiveSigners.none { it in installedSigners }) {
            return ApkVerificationResult.Invalid("安装包签名不一致")
        }
        return ApkVerificationResult.Valid
    }
}

private class TerminalDownloadException(
    message: String,
    val allowBrowserFallback: Boolean = true,
    cause: Throwable? = null,
) : IOException(message, cause)

private data class PartMeta(
    val versionCode: Long,
    val url: String,
    val etag: String?,
    val lastModified: String?,
    val totalBytes: Long,
    val expectedSha256: String?,
) {
    fun strongValidator(): String? {
        val cleanEtag = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
        if (cleanEtag != null) return cleanEtag
        return lastModified?.trim()?.takeIf { it.isNotEmpty() }
    }
}

private data class DownloadOutcome(
    val expectedContentLength: Long,
    val computedSha256: String?,
)

private fun readPartMeta(file: File): PartMeta? {
    if (!file.isFile) return null
    return runCatching {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val versionCode = json.optLong("versionCode", -1L)
        val url = json.optString("url").trim()
        if (versionCode <= 0L || url.isBlank()) return null
        PartMeta(
            versionCode = versionCode,
            url = url,
            etag = json.optString("etag").trim().takeIf { it.isNotEmpty() },
            lastModified = json.optString("lastModified").trim().takeIf { it.isNotEmpty() },
            totalBytes = json.optLong("totalBytes", -1L),
            expectedSha256 = normalizeSha256Hex(json.optString("expectedSha256", "")),
        )
    }.getOrNull()
}

private fun writePartMeta(file: File, meta: PartMeta) {
    runCatching {
        val json = JSONObject()
            .put("versionCode", meta.versionCode)
            .put("url", meta.url)
            .put("totalBytes", meta.totalBytes)
        if (!meta.etag.isNullOrBlank()) json.put("etag", meta.etag)
        if (!meta.lastModified.isNullOrBlank()) json.put("lastModified", meta.lastModified)
        if (!meta.expectedSha256.isNullOrBlank()) json.put("expectedSha256", meta.expectedSha256)
        file.writeText(json.toString(), Charsets.UTF_8)
    }
}

private fun deletePartFiles(partFile: File, partMetaFile: File) {
    runCatching { partFile.delete() }
    runCatching { partMetaFile.delete() }
}

/**
 * Store-owned in-app APK updater:
 * - Anonymous HTTPS-only download from the configured same-origin public server (zero cookies / credentials).
 * - Resumes same-session interrupted downloads safely via HTTP Range + If-Range + .part.meta sidecar.
 * - Survives tab/page navigation until completed, cancelled, or store closed.
 * - Verifies ZIP magic, Content-Length, full-file SHA-256, packageName, versionCode, and signing certificate.
 * - Reuses verified cached APK across permission round-trips (including Android 11 killUid recovery)
 *   and cleans orphan/post-upgrade/3-day-expired cache files automatically.
 */
class NativeAppUpdater internal constructor(
    private val platform: AppUpdatePlatform,
    private val fetchVersionMeta: suspend (path: String) -> JSONObject,
    private val serverProvider: () -> String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allowLoopbackHttpForTests: Boolean = false,
    private val minApkBytesForTests: Long = UPDATE_DEFAULT_MIN_APK_BYTES,
    private val maxApkBytesForTests: Long = UPDATE_MAX_APK_BYTES,
    private val minManualCheckMs: Long = UPDATE_MIN_MANUAL_CHECK_MS,
    private val httpClientFactory: () -> OkHttpClient = ::defaultUpdaterHttpClient,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        fetchVersionMeta: suspend (path: String) -> JSONObject,
        serverProvider: () -> String,
    ) : this(
        platform = AndroidAppUpdatePlatform(context.applicationContext),
        fetchVersionMeta = fetchVersionMeta,
        serverProvider = serverProvider,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val httpClient: OkHttpClient by lazy(httpClientFactory)
    private val stateLock = Any()
    private val activeCall = AtomicReference<Call?>(null)
    private var downloadJob: Job? = null
    private var downloadGeneration: Long = 0L
    private var checkJob: Job? = null
    private var awaitingInstallPermission = false
    private var closed = false
    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private val startupCleanupJob: Job = scope.launch { cleanupStaleCaches() }

    fun currentVersion(): Pair<String, Long> = platform.currentVersion()

    fun canRequestPackageInstalls(): Boolean = platform.canRequestPackageInstalls()

    @VisibleForTesting
    internal suspend fun awaitStartupCleanup() {
        startupCleanupJob.join()
    }

    @VisibleForTesting
    internal fun setStateForTesting(next: AppUpdateState) {
        synchronized(stateLock) {
            checkJob?.cancel()
            downloadJob?.cancel()
            _state.value = next
        }
    }

    fun checkForUpdate(manual: Boolean) {
        synchronized(stateLock) {
            if (closed) return
            val cur = _state.value
            if (cur.phase == AppUpdatePhase.DOWNLOADING || cur.phase == AppUpdatePhase.VERIFYING) {
                return
            }
            if (!manual && checkJob?.isActive == true) return
            checkJob?.cancel()
            if (manual) {
                val keepCurrentLayout = cur.release != null &&
                    (cur.phase == AppUpdatePhase.AVAILABLE ||
                        cur.phase == AppUpdatePhase.READY_TO_INSTALL)
                _state.value = cur.copy(
                    phase = if (keepCurrentLayout) cur.phase else AppUpdatePhase.CHECKING,
                    checking = true,
                    errorMessage = if (keepCurrentLayout) cur.errorMessage else null,
                    showBrowserFallback = if (keepCurrentLayout) cur.showBrowserFallback else false,
                )
            }
            checkJob = scope.launch {
                val manualStartedAtMs = if (manual && minManualCheckMs > 0L) System.currentTimeMillis() else 0L
                suspend fun awaitManualSettle() {
                    if (manual && minManualCheckMs > 0L) {
                        val remaining = minManualCheckMs - (System.currentTimeMillis() - manualStartedAtMs)
                        if (remaining > 0L) delay(remaining)
                    }
                }
                if (manual) {
                    platform.clearSkippedVersionCode()
                }
                val server = serverProvider().trim()
                if (server.isBlank()) {
                    if (manual) {
                        awaitManualSettle()
                        updateState {
                            it.copy(
                                phase = AppUpdatePhase.ERROR,
                                errorMessage = "未配置更新服务器",
                                manualCheckCompleted = true,
                                checking = false,
                                bytesPerSecond = 0L,
                                showBrowserFallback = false,
                            )
                        }
                    }
                    return@launch
                }
                val (verName, verCode) = platform.currentVersion()
                val encodedName = URLEncoder.encode(verName, "UTF-8")
                val path = "/v1/meta/version?name=$encodedName&code=$verCode"
                val result = try {
                    fetchVersionMeta(path)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (manual) {
                        awaitManualSettle()
                        updateState {
                            it.copy(
                                phase = AppUpdatePhase.ERROR,
                                errorMessage = "检查更新失败",
                                manualCheckCompleted = true,
                                checking = false,
                                bytesPerSecond = 0L,
                                showBrowserFallback = false,
                            )
                        }
                    }
                    return@launch
                }
                val hasOutdatedField = result.has("outdated") && !result.isNull("outdated")
                val isOutdated = hasOutdatedField && result.optBoolean("outdated", false)
                val release = if (isOutdated) {
                    parseAppUpdateRelease(server, result.optJSONObject("update"), allowLoopbackHttpForTests)
                } else {
                    null
                }
                if (!hasOutdatedField || (isOutdated && release == null)) {
                    if (manual) {
                        awaitManualSettle()
                        updateState {
                            it.copy(
                                phase = AppUpdatePhase.ERROR,
                                errorMessage = "检查更新失败，服务器返回格式异常",
                                manualCheckCompleted = true,
                                checking = false,
                                bytesPerSecond = 0L,
                                showBrowserFallback = false,
                            )
                        }
                    }
                    return@launch
                }
                if (release == null || release.versionCode <= verCode) {
                    cleanupStaleCaches()
                    awaitManualSettle()
                    updateState {
                        it.copy(
                            phase = if (manual || it.phase == AppUpdatePhase.UP_TO_DATE) {
                                AppUpdatePhase.UP_TO_DATE
                            } else {
                                AppUpdatePhase.IDLE
                            },
                            release = null,
                            downloadedBytes = 0L,
                            totalBytes = -1L,
                            bytesPerSecond = 0L,
                            verifiedApkPath = null,
                            errorMessage = null,
                            manualCheckCompleted = manual || it.manualCheckCompleted,
                            checking = false,
                            promptVisible = false,
                            showBrowserFallback = false,
                        )
                    }
                    return@launch
                }
                val skippedCode = platform.readSkippedVersionCode()
                val showPrompt = release.mandatory || release.versionCode > skippedCode
                val cachedApk = cachedApkFile(release.versionCode)
                val keepReady = cachedApk.isFile && _state.value.verifiedApkPath == cachedApk.absolutePath
                awaitManualSettle()
                updateState { curState ->
                    if (curState.phase == AppUpdatePhase.DOWNLOADING || curState.phase == AppUpdatePhase.VERIFYING) {
                        curState.copy(checking = false)
                    } else {
                        curState.copy(
                            phase = if (keepReady) AppUpdatePhase.READY_TO_INSTALL else AppUpdatePhase.AVAILABLE,
                            release = release,
                            downloadedBytes = if (keepReady) cachedApk.length() else 0L,
                            totalBytes = if (keepReady) cachedApk.length() else (release.expectedSizeBytes ?: -1L),
                            bytesPerSecond = 0L,
                            verifiedApkPath = if (keepReady) cachedApk.absolutePath else null,
                            errorMessage = null,
                            manualCheckCompleted = manual || curState.manualCheckCompleted,
                            checking = false,
                            promptVisible = if (manual) curState.promptVisible else showPrompt,
                            showBrowserFallback = if (keepReady) curState.showBrowserFallback else false,
                        )
                    }
                }
            }
        }
    }

    fun dismissPrompt() {
        val cur = _state.value
        val rel = cur.release
        if (rel != null && !rel.mandatory) {
            updateState { it.copy(promptVisible = false) }
            scope.launch { platform.writeSkippedVersionCode(rel.versionCode) }
        }
    }

    fun startDownloadAndInstall(releaseOverride: AppUpdateRelease? = null) {
        synchronized(stateLock) {
            if (closed) return
            val release = releaseOverride ?: _state.value.release ?: return
            if (downloadJob?.isActive == true) return
            checkJob?.cancel()
            val server = serverProvider().trim()
            val validatedUrl = resolveAndValidateApkUrl(server, release.apkPathOrUrl, allowLoopbackHttpForTests)
            if (validatedUrl == null) {
                _state.value = _state.value.copy(
                    phase = AppUpdatePhase.ERROR,
                    release = release.copy(downloadUrl = ""),
                    bytesPerSecond = 0L,
                    checking = false,
                    errorMessage = "下载地址不受信任，已拦截",
                    showBrowserFallback = false,
                )
                return
            }
            val (_, currentCode) = platform.currentVersion()
            val finalFile = cachedApkFile(release.versionCode)
            val myGen = ++downloadGeneration
            downloadJob = scope.launch {
                val dir = platform.updatesDir()
                val partFile = File(dir, "stu-assistant-v${release.versionCode}.apk.part")
                val partMetaFile = File(dir, "stu-assistant-v${release.versionCode}.apk.part.meta")
                var deletePartsOnCancel = false

                try {
                    startupCleanupJob.join()
                    ensureDownloadActive(myGen)

                    // Reuse already-downloaded APK for this exact version if it passes full verification.
                    if (finalFile.isFile) {
                        updateStateForGeneration(myGen) {
                            it.copy(
                                phase = AppUpdatePhase.VERIFYING,
                                release = release,
                                downloadedBytes = finalFile.length(),
                                totalBytes = finalFile.length(),
                                bytesPerSecond = 0L,
                                checking = false,
                                errorMessage = null,
                                showBrowserFallback = false,
                            )
                        }
                        val reused = verifyCompleteApk(
                            file = finalFile,
                            release = release,
                            currentCode = currentCode,
                            computedSha256 = null,
                            expectedContentLength = -1L,
                        )
                        ensureDownloadActive(myGen)
                        if (reused is ApkVerificationResult.Valid) {
                            deletePartFiles(partFile, partMetaFile)
                            transitionAfterVerified(myGen, release, finalFile)
                            return@launch
                        } else {
                            runCatching { finalFile.delete() }
                        }
                    }

                    if (!dir.exists() && !dir.mkdirs()) {
                        failDownload(release, "无法创建缓存目录", gen = myGen)
                        return@launch
                    }

                    cleanupOtherPartFiles(keepVersionCode = release.versionCode)
                    ensureDownloadActive(myGen)

                    var resumeOffset = 0L
                    var resumeMeta: PartMeta? = null
                    val existingMeta = readPartMeta(partMetaFile)
                    val existingLen = if (partFile.isFile) partFile.length() else 0L
                    val metaMatches = existingMeta != null &&
                        existingMeta.versionCode == release.versionCode &&
                        existingMeta.url == validatedUrl.toString() &&
                        (release.expectedSizeBytes == null || existingMeta.totalBytes <= 0L || existingMeta.totalBytes == release.expectedSizeBytes) &&
                        (release.sha256 == null || existingMeta.expectedSha256 == null || existingMeta.expectedSha256 == release.sha256)

                    if (metaMatches && existingMeta.totalBytes > 0L && existingLen == existingMeta.totalBytes) {
                        deletePartsOnCancel = true
                        updateStateForGeneration(myGen) {
                            it.copy(
                                phase = AppUpdatePhase.VERIFYING,
                                release = release,
                                downloadedBytes = existingLen,
                                totalBytes = existingMeta.totalBytes,
                                bytesPerSecond = 0L,
                                checking = false,
                                errorMessage = null,
                                showBrowserFallback = false,
                            )
                        }
                        val basicCheck = verifyDownloadedApkFile(
                            file = partFile,
                            release = release,
                            computedSha256 = null,
                            expectedContentLength = existingMeta.totalBytes,
                            minApkBytes = minApkBytesForTests,
                            maxApkBytes = maxApkBytesForTests,
                        )
                        ensureDownloadActive(myGen)
                        if (basicCheck is ApkVerificationResult.Valid) {
                            if (finalFile.exists()) runCatching { finalFile.delete() }
                            if (partFile.renameTo(finalFile)) {
                                runCatching { partMetaFile.delete() }
                                val archiveCheck = platform.verifyArchive(finalFile, release, currentCode)
                                ensureDownloadActive(myGen)
                                if (archiveCheck is ApkVerificationResult.Valid) {
                                    cleanupOtherCachedApks(keepVersionCode = release.versionCode)
                                    transitionAfterVerified(myGen, release, finalFile)
                                    return@launch
                                }
                                runCatching { finalFile.delete() }
                            }
                        }
                        deletePartFiles(partFile, partMetaFile)
                    } else if (
                        metaMatches &&
                        existingLen in 1L until maxApkBytesForTests &&
                        (existingMeta.totalBytes <= 0L || existingLen < existingMeta.totalBytes) &&
                        existingMeta.strongValidator() != null
                    ) {
                        resumeOffset = existingLen
                        resumeMeta = existingMeta
                    } else {
                        deletePartFiles(partFile, partMetaFile)
                    }

                    // Pre-flight disk space check before opening HTTP connection.
                    val knownExpectedTotal = release.expectedSizeBytes
                        ?: resumeMeta?.totalBytes?.takeIf { it > 0L }
                    val requiredPreFlight = if (knownExpectedTotal != null) {
                        (knownExpectedTotal - resumeOffset).coerceAtLeast(0L) + UPDATE_MIN_FREE_MARGIN_BYTES
                    } else {
                        UPDATE_UNKNOWN_SIZE_MIN_FREE_BYTES
                    }
                    if (platform.usableSpaceBytes(dir) < requiredPreFlight) {
                        deletePartFiles(partFile, partMetaFile)
                        failDownload(release, "存储空间不足，请清理后重试", gen = myGen)
                        return@launch
                    }

                    deletePartsOnCancel = true
                    updateStateForGeneration(myGen) {
                        it.copy(
                            phase = AppUpdatePhase.DOWNLOADING,
                            release = release,
                            downloadedBytes = resumeOffset,
                            totalBytes = knownExpectedTotal ?: -1L,
                            bytesPerSecond = 0L,
                            verifiedApkPath = null,
                            checking = false,
                            errorMessage = null,
                            showBrowserFallback = false,
                        )
                    }

                    val serverUrl = server.trimEnd('/').toHttpUrlOrNull()
                        ?: throw TerminalDownloadException("更新服务器地址无效", allowBrowserFallback = false)
                    val outcome = downloadWithSameOriginRedirects(
                        serverUrl = serverUrl,
                        initialUrl = validatedUrl,
                        partFile = partFile,
                        partMetaFile = partMetaFile,
                        updatesDir = dir,
                        release = release,
                        initialResumeOffset = resumeOffset,
                        initialResumeMeta = resumeMeta,
                    )
                    ensureDownloadActive(myGen)

                    updateStateForGeneration(myGen) {
                        it.copy(
                            phase = AppUpdatePhase.VERIFYING,
                            downloadedBytes = partFile.length(),
                            totalBytes = if (outcome.expectedContentLength > 0L) outcome.expectedContentLength else partFile.length(),
                            bytesPerSecond = 0L,
                        )
                    }

                    val basicCheck = verifyDownloadedApkFile(
                        file = partFile,
                        release = release,
                        computedSha256 = outcome.computedSha256,
                        expectedContentLength = outcome.expectedContentLength,
                        minApkBytes = minApkBytesForTests,
                        maxApkBytes = maxApkBytesForTests,
                    )
                    ensureDownloadActive(myGen)
                    if (basicCheck is ApkVerificationResult.Invalid) {
                        deletePartFiles(partFile, partMetaFile)
                        failDownload(release, basicCheck.userMessage, gen = myGen)
                        return@launch
                    }

                    if (finalFile.exists()) runCatching { finalFile.delete() }
                    if (!partFile.renameTo(finalFile)) {
                        deletePartFiles(partFile, partMetaFile)
                        failDownload(release, "保存安装包失败", gen = myGen)
                        return@launch
                    }
                    runCatching { partMetaFile.delete() }

                    val archiveCheck = platform.verifyArchive(finalFile, release, currentCode)
                    if (archiveCheck is ApkVerificationResult.Invalid) {
                        runCatching { finalFile.delete() }
                        ensureDownloadActive(myGen)
                        failDownload(release, archiveCheck.userMessage, gen = myGen)
                        return@launch
                    }
                    ensureDownloadActive(myGen)

                    cleanupOtherCachedApks(keepVersionCode = release.versionCode)
                    transitionAfterVerified(myGen, release, finalFile)
                } catch (e: CancellationException) {
                    rollbackCancelledDownload(myGen, release, partFile, partMetaFile, deletePartsOnCancel)
                    throw e
                } catch (e: Exception) {
                    val cancelledNow = coroutineContext[Job]?.isCancelled == true ||
                        synchronized(stateLock) { closed || downloadGeneration != myGen }
                    if (cancelledNow) {
                        rollbackCancelledDownload(myGen, release, partFile, partMetaFile, deletePartsOnCancel)
                        coroutineContext.ensureActive()
                        return@launch
                    }
                    val preservedBytes = if (e is TerminalDownloadException) {
                        deletePartFiles(partFile, partMetaFile)
                        0L
                    } else {
                        val partialLen = if (partFile.isFile) partFile.length() else 0L
                        val canResumeLater = partialLen in 1L until maxApkBytesForTests &&
                            readPartMeta(partMetaFile)?.strongValidator() != null
                        if (canResumeLater) {
                            partialLen
                        } else {
                            deletePartFiles(partFile, partMetaFile)
                            0L
                        }
                    }
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: "下载失败"
                    val allowBrowser = (e as? TerminalDownloadException)?.allowBrowserFallback ?: true
                    failDownload(
                        release = release,
                        message = msg,
                        preservePartialBytes = preservedBytes,
                        allowBrowserFallback = allowBrowser,
                        gen = myGen,
                    )
                } finally {
                    synchronized(stateLock) {
                        if (downloadGeneration == myGen) {
                            downloadJob = null
                        }
                    }
                }
            }
        }
    }

    fun cancelDownload() {
        val jobToCancel: Job?
        synchronized(stateLock) {
            downloadGeneration++
            jobToCancel = downloadJob
            downloadJob = null
        }
        jobToCancel?.cancel()
        activeCall.getAndSet(null)?.let(::cancelCallOffMain)
    }

    fun markAwaitingInstallPermission(versionCode: Long? = null) {
        val targetCode = versionCode ?: _state.value.release?.versionCode ?: 0L
        synchronized(stateLock) {
            awaitingInstallPermission = true
        }
        if (targetCode > 0L) {
            platform.writePendingInstall(targetCode, clockMs())
        }
    }

    fun clearAwaitingInstallPermission() {
        synchronized(stateLock) {
            awaitingInstallPermission = false
        }
        platform.clearPendingInstall()
    }

    /** Called when Activity resumes (e.g., returning from "Install unknown apps" settings). */
    fun onForegroundResumed(): File? {
        val wasAwaitingInMemory = synchronized(stateLock) {
            val flag = awaitingInstallPermission
            awaitingInstallPermission = false
            flag
        }
        val persisted = platform.readPendingInstall()
        if (persisted != null) {
            platform.clearPendingInstall()
        }
        if (!wasAwaitingInMemory && persisted == null) {
            return null
        }

        val cur = _state.value
        val curFile = cur.verifiedApkPath?.let(::File)?.takeIf { it.isFile }
        val granted = platform.canRequestPackageInstalls()

        if (wasAwaitingInMemory) {
            if (granted && curFile != null) {
                updateState {
                    it.copy(
                        phase = AppUpdatePhase.READY_TO_INSTALL,
                        bytesPerSecond = 0L,
                        errorMessage = null,
                        showBrowserFallback = false,
                        installSignal = it.installSignal + 1L,
                    )
                }
                return curFile
            }
            if (!granted) {
                updateState {
                    it.copy(
                        phase = if (curFile != null) AppUpdatePhase.READY_TO_INSTALL else it.phase,
                        bytesPerSecond = 0L,
                        errorMessage = null,
                        showBrowserFallback = true,
                    )
                }
            }
            return null
        }

        // Cold-start recovery after Android 11 killUid when user toggled Unknown Sources in Settings.
        val (pendingCode, requestedAtMs) = persisted ?: return null
        val ageMs = clockMs() - requestedAtMs
        if (ageMs < 0L || ageMs > UPDATE_PENDING_INSTALL_TTL_MS) {
            return null
        }
        if (!granted) {
            if (curFile != null) {
                updateState { it.copy(showBrowserFallback = true) }
            }
            return null
        }
        if (curFile != null && cur.release?.versionCode == pendingCode) {
            updateState {
                it.copy(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    bytesPerSecond = 0L,
                    errorMessage = null,
                    showBrowserFallback = false,
                    installSignal = it.installSignal + 1L,
                )
            }
            return curFile
        }
        val (_, currentCode) = platform.currentVersion()
        if (pendingCode <= currentCode) return null
        val cachedFile = cachedApkFile(pendingCode)
        if (!cachedFile.isFile) return null
        scope.launch {
            startupCleanupJob.join()
            if (!cachedFile.isFile || !isZipApkHeader(cachedFile)) {
                runCatching { cachedFile.delete() }
                return@launch
            }
            val currentRelease = _state.value.release
            val verifyRelease = currentRelease?.takeIf { it.versionCode == pendingCode }
                ?: AppUpdateRelease(
                    versionName = "",
                    versionCode = pendingCode,
                    apkPathOrUrl = "/download/stu-assistant.apk",
                    downloadUrl = "",
                    notes = emptyList(),
                    mandatory = false,
                )
            val archiveCheck = platform.verifyArchive(cachedFile, verifyRelease, currentCode)
            if (archiveCheck is ApkVerificationResult.Valid) {
                updateState { stateNow ->
                    if (stateNow.phase == AppUpdatePhase.DOWNLOADING || stateNow.phase == AppUpdatePhase.VERIFYING) {
                        stateNow
                    } else {
                        stateNow.copy(
                            phase = AppUpdatePhase.READY_TO_INSTALL,
                            downloadedBytes = cachedFile.length(),
                            totalBytes = cachedFile.length(),
                            bytesPerSecond = 0L,
                            verifiedApkPath = cachedFile.absolutePath,
                            errorMessage = null,
                            showBrowserFallback = false,
                            installSignal = stateNow.installSignal + 1L,
                        )
                    }
                }
            } else {
                runCatching { cachedFile.delete() }
            }
        }
        return null
    }

    fun requestInstallNow(): File? {
        val cur = _state.value
        val path = cur.verifiedApkPath ?: return null
        val file = File(path)
        if (!file.isFile) {
            updateState {
                it.copy(
                    phase = if (it.release != null) AppUpdatePhase.AVAILABLE else AppUpdatePhase.IDLE,
                    verifiedApkPath = null,
                    errorMessage = "安装包缓存已清理，请重新下载",
                )
            }
            return null
        }
        updateState { it.copy(phase = AppUpdatePhase.READY_TO_INSTALL, errorMessage = null) }
        return file
    }

    fun reportInstallerLaunchFailed() {
        synchronized(stateLock) {
            awaitingInstallPermission = false
        }
        platform.clearPendingInstall()
        updateState {
            val keepReady = !it.verifiedApkPath.isNullOrBlank() && File(it.verifiedApkPath).isFile
            it.copy(
                phase = if (keepReady) AppUpdatePhase.READY_TO_INSTALL else AppUpdatePhase.ERROR,
                bytesPerSecond = 0L,
                errorMessage = "无法打开安装器",
                showBrowserFallback = true,
            )
        }
    }

    fun close() {
        val callToCancel: Call?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            downloadJob?.cancel()
            checkJob?.cancel()
            callToCancel = activeCall.getAndSet(null)
        }
        callToCancel?.let(::cancelCallOffMain)
        scope.cancel()
    }

    private fun cancelCallOffMain(call: Call) {
        runCatching {
            httpClient.dispatcher.executorService.execute {
                runCatching { call.cancel() }
            }
        }
    }

    private fun verifyCompleteApk(
        file: File,
        release: AppUpdateRelease,
        currentCode: Long,
        computedSha256: String?,
        expectedContentLength: Long,
    ): ApkVerificationResult {
        val basic = verifyDownloadedApkFile(
            file = file,
            release = release,
            computedSha256 = computedSha256,
            expectedContentLength = expectedContentLength,
            minApkBytes = minApkBytesForTests,
            maxApkBytes = maxApkBytesForTests,
        )
        if (basic is ApkVerificationResult.Invalid) return basic
        return platform.verifyArchive(file, release, currentCode)
    }

    private suspend fun ensureDownloadActive(gen: Long) {
        kotlin.coroutines.coroutineContext.ensureActive()
        val active = synchronized(stateLock) { !closed && downloadGeneration == gen }
        if (!active) throw CancellationException("Download cancelled")
    }

    private suspend fun rollbackCancelledDownload(
        gen: Long,
        release: AppUpdateRelease,
        partFile: File,
        partMetaFile: File,
        deletePartsOnCancel: Boolean,
    ) {
        val noReplacement = synchronized(stateLock) { !closed && downloadJob == null }
        if (deletePartsOnCancel && noReplacement) {
            withContext(NonCancellable + ioDispatcher) {
                deletePartFiles(partFile, partMetaFile)
            }
        }
        synchronized(stateLock) {
            if (closed || downloadJob != null) return
            val cur = _state.value
            if (cur.phase == AppUpdatePhase.DOWNLOADING || cur.phase == AppUpdatePhase.VERIFYING) {
                _state.value = cur.copy(
                    phase = AppUpdatePhase.AVAILABLE,
                    downloadedBytes = 0L,
                    totalBytes = release.expectedSizeBytes ?: -1L,
                    bytesPerSecond = 0L,
                    errorMessage = null,
                    showBrowserFallback = false,
                )
            }
        }
    }

    private inline fun updateStateForGeneration(gen: Long, transform: (AppUpdateState) -> AppUpdateState) {
        synchronized(stateLock) {
            if (!closed && downloadGeneration == gen) {
                _state.value = transform(_state.value)
            }
        }
    }

    private fun transitionAfterVerified(gen: Long, release: AppUpdateRelease, finalFile: File) {
        updateStateForGeneration(gen) {
            it.copy(
                phase = AppUpdatePhase.READY_TO_INSTALL,
                release = release,
                downloadedBytes = finalFile.length(),
                totalBytes = finalFile.length(),
                bytesPerSecond = 0L,
                verifiedApkPath = finalFile.absolutePath,
                errorMessage = null,
                installSignal = it.installSignal + 1L,
                showBrowserFallback = false,
            )
        }
    }

    private suspend fun downloadWithSameOriginRedirects(
        serverUrl: HttpUrl,
        initialUrl: HttpUrl,
        partFile: File,
        partMetaFile: File,
        updatesDir: File,
        release: AppUpdateRelease,
        initialResumeOffset: Long,
        initialResumeMeta: PartMeta?,
    ): DownloadOutcome = withContext(ioDispatcher) {
        var currentUrl = initialUrl
        var hops = 0
        var resumeOffset = initialResumeOffset
        var resumeMeta = initialResumeMeta
        var retriedFresh = false

        fun resetToFresh() {
            deletePartFiles(partFile, partMetaFile)
            resumeOffset = 0L
            resumeMeta = null
            currentUrl = initialUrl
            hops = 0
            updateState { cur ->
                if (cur.phase == AppUpdatePhase.DOWNLOADING) {
                    cur.copy(
                        downloadedBytes = 0L,
                        totalBytes = release.expectedSizeBytes ?: -1L,
                        bytesPerSecond = 0L,
                    )
                } else {
                    cur
                }
            }
        }

        while (true) {
            coroutineContext.ensureActive()
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "$UPDATE_MIME_APK, application/octet-stream;q=0.9, */*;q=0.1")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-cache")
            val validator = resumeMeta?.strongValidator()
            val sendingRange = resumeOffset > 0L && validator != null
            if (sendingRange) {
                reqBuilder.header("Range", "bytes=$resumeOffset-")
                reqBuilder.header("If-Range", validator)
            }
            val call = httpClient.newCall(reqBuilder.build())
            activeCall.set(call)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    cancelCallOffMain(call)
                }
            }
            try {
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    throw IOException("下载连接中断", e)
                }
                response.use { resp ->
                    if (resp.code in 301..303 || resp.code == 307 || resp.code == 308) {
                        val loc = resp.header("Location")?.trim()
                            ?: throw TerminalDownloadException("跳转地址缺失")
                        if (++hops > UPDATE_MAX_REDIRECTS) {
                            throw TerminalDownloadException("跳转次数过多")
                        }
                        val nextUrl = currentUrl.resolve(loc)
                            ?: throw TerminalDownloadException("跳转地址无效")
                        currentUrl = validateSameOriginApkUrl(serverUrl, nextUrl, allowLoopbackHttpForTests)
                            ?: throw TerminalDownloadException("跳转地址不受信任，已拦截", allowBrowserFallback = false)
                        return@use
                    }

                    if (resp.code == 416) {
                        if (sendingRange && !retriedFresh) {
                            retriedFresh = true
                            resetToFresh()
                            return@use
                        }
                        throw TerminalDownloadException("下载失败（HTTP 416）")
                    }

                    if (!resp.isSuccessful) {
                        if (resp.code == 403 || resp.code == 404 || resp.code == 410) {
                            throw TerminalDownloadException("下载失败（HTTP ${resp.code}）")
                        }
                        throw IOException("下载失败（HTTP ${resp.code}）")
                    }

                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                        throw TerminalDownloadException("服务器返回无效安装包")
                    }

                    val body = resp.body ?: throw IOException("下载响应为空")

                    if (resp.code == 206) {
                        if (!sendingRange) {
                            if (!retriedFresh) {
                                retriedFresh = true
                                resetToFresh()
                                return@use
                            }
                            throw TerminalDownloadException("断点续传响应异常")
                        }
                        val contentRange = resp.header("Content-Range")?.trim().orEmpty()
                        val match = UPDATE_CONTENT_RANGE_REGEX.matchEntire(contentRange)
                        val start = match?.groupValues?.getOrNull(1)?.toLongOrNull()
                        val end = match?.groupValues?.getOrNull(2)?.toLongOrNull()
                        val total = match?.groupValues?.getOrNull(3)?.toLongOrNull()
                        if (total != null && total > maxApkBytesForTests) {
                            throw TerminalDownloadException("安装包体积超出安全限制")
                        }
                        val expectedSegmentLen = if (start != null && end != null && end >= start) {
                            end - start + 1L
                        } else {
                            -1L
                        }
                        val bodyLen = body.contentLength()
                        val prevTotal = resumeMeta?.totalBytes ?: -1L
                        val valid206 = start != null &&
                            end != null &&
                            total != null &&
                            start == resumeOffset &&
                            end >= start &&
                            total > end &&
                            (prevTotal <= 0L || total == prevTotal) &&
                            (release.expectedSizeBytes == null || total == release.expectedSizeBytes) &&
                            (bodyLen < 0L || bodyLen == expectedSegmentLen)
                        if (!valid206) {
                            if (!retriedFresh) {
                                retriedFresh = true
                                resetToFresh()
                                return@use
                            }
                            throw TerminalDownloadException("断点续传校验失败")
                        }
                        val validatedTotal = total
                        val remainingBytes = (validatedTotal - resumeOffset).coerceAtLeast(0L)
                        if (platform.usableSpaceBytes(updatesDir) < remainingBytes + UPDATE_MIN_FREE_MARGIN_BYTES) {
                            throw TerminalDownloadException("存储空间不足，请清理后重试")
                        }

                        val updatedMeta = PartMeta(
                            versionCode = release.versionCode,
                            url = initialUrl.toString(),
                            etag = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() } ?: resumeMeta?.etag,
                            lastModified = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                                ?: resumeMeta?.lastModified,
                            totalBytes = validatedTotal,
                            expectedSha256 = release.sha256,
                        )
                        writePartMeta(partMetaFile, updatedMeta)

                        updateState { cur ->
                            if (cur.phase == AppUpdatePhase.DOWNLOADING) {
                                cur.copy(downloadedBytes = resumeOffset, totalBytes = validatedTotal)
                            } else {
                                cur
                            }
                        }

                        val segmentWritten = streamToPartFile(
                            body = body,
                            partFile = partFile,
                            append = true,
                            baseOffset = resumeOffset,
                            expectedTotalBytes = validatedTotal,
                            digest = null,
                        )
                        if (segmentWritten < expectedSegmentLen) {
                            throw IOException("下载连接中断")
                        }
                        if (segmentWritten != expectedSegmentLen || partFile.length() != validatedTotal) {
                            throw TerminalDownloadException("安装包下载不完整")
                        }
                        return@withContext DownloadOutcome(
                            expectedContentLength = validatedTotal,
                            computedSha256 = null,
                        )
                    }

                    if (resp.code != 200) {
                        throw TerminalDownloadException("下载失败（HTTP ${resp.code}）")
                    }

                    // 200 OK: fresh download or server fallback (e.g., If-Range ETag changed).
                    resumeOffset = 0L
                    val contentLength = body.contentLength()
                    if (contentLength > maxApkBytesForTests) {
                        throw TerminalDownloadException("安装包体积超出安全限制")
                    }
                    if (contentLength > 0L && release.expectedSizeBytes != null && contentLength != release.expectedSizeBytes) {
                        throw TerminalDownloadException("安装包大小不匹配")
                    }
                    val expectedTotal = when {
                        contentLength > 0L -> contentLength
                        release.expectedSizeBytes != null -> release.expectedSizeBytes
                        else -> -1L
                    }
                    val requiredAfterHeaders = if (expectedTotal > 0L) {
                        expectedTotal + UPDATE_MIN_FREE_MARGIN_BYTES
                    } else {
                        UPDATE_UNKNOWN_SIZE_MIN_FREE_BYTES
                    }
                    if (platform.usableSpaceBytes(updatesDir) < requiredAfterHeaders) {
                        throw TerminalDownloadException("存储空间不足，请清理后重试")
                    }

                    val freshMeta = PartMeta(
                        versionCode = release.versionCode,
                        url = initialUrl.toString(),
                        etag = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() },
                        lastModified = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() },
                        totalBytes = expectedTotal,
                        expectedSha256 = release.sha256,
                    )
                    writePartMeta(partMetaFile, freshMeta)

                    updateState { cur ->
                        if (cur.phase == AppUpdatePhase.DOWNLOADING) {
                            cur.copy(downloadedBytes = 0L, totalBytes = expectedTotal, bytesPerSecond = 0L)
                        } else {
                            cur
                        }
                    }

                    val digest = MessageDigest.getInstance("SHA-256")
                    val written = streamToPartFile(
                        body = body,
                        partFile = partFile,
                        append = false,
                        baseOffset = 0L,
                        expectedTotalBytes = expectedTotal,
                        digest = digest,
                    )
                    if (contentLength > 0L && written < contentLength) {
                        throw IOException("下载连接中断")
                    }
                    return@withContext DownloadOutcome(
                        expectedContentLength = contentLength,
                        computedSha256 = digest.digest().toLowerHex(),
                    )
                }
            } finally {
                activeCall.compareAndSet(call, null)
                cancelHandle?.dispose()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("下载异常中断")
    }

    private suspend fun streamToPartFile(
        body: okhttp3.ResponseBody,
        partFile: File,
        append: Boolean,
        baseOffset: Long,
        expectedTotalBytes: Long,
        digest: MessageDigest?,
    ): Long {
        val buffer = ByteArray(UPDATE_IO_BUFFER_BYTES)
        var segmentWritten = 0L
        val streamStartMs = System.nanoTime() / 1_000_000L
        var lastEmitAtMs = 0L
        var rateWindowStartMs = streamStartMs
        var rateWindowStartBytes = baseOffset
        var emaBps = 0.0

        body.byteStream().use { input ->
            FileOutputStream(partFile, append).use { output ->
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val n = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        throw e
                    }
                    if (n <= 0) break
                    val nextSegment = segmentWritten + n
                    val nextTotal = baseOffset + nextSegment
                    if (nextTotal > maxApkBytesForTests) {
                        throw TerminalDownloadException("安装包体积超出安全限制")
                    }
                    if (expectedTotalBytes > 0L && nextTotal > expectedTotalBytes) {
                        throw TerminalDownloadException("安装包大小异常")
                    }
                    output.write(buffer, 0, n)
                    digest?.update(buffer, 0, n)
                    segmentWritten = nextSegment

                    val nowMs = System.nanoTime() / 1_000_000L
                    if (nowMs - streamStartMs < UPDATE_THROUGHPUT_WARMUP_MS) {
                        rateWindowStartMs = nowMs
                        rateWindowStartBytes = nextTotal
                    } else {
                        val windowMs = nowMs - rateWindowStartMs
                        if (windowMs >= UPDATE_THROUGHPUT_WINDOW_MS) {
                            val deltaBytes = (nextTotal - rateWindowStartBytes).coerceAtLeast(0L)
                            val sampleBps = (deltaBytes.toDouble() * 1000.0) / windowMs.toDouble()
                            emaBps = if (emaBps <= 0.0) sampleBps else (0.30 * sampleBps + 0.70 * emaBps)
                            rateWindowStartMs = nowMs
                            rateWindowStartBytes = nextTotal
                        }
                    }

                    if (nowMs - lastEmitAtMs >= UPDATE_PROGRESS_THROTTLE_MS) {
                        lastEmitAtMs = nowMs
                        val snapshotWritten = nextTotal
                        val snapshotBps = emaBps.toLong().coerceAtLeast(0L)
                        updateState { cur ->
                            if (cur.phase == AppUpdatePhase.DOWNLOADING) {
                                cur.copy(
                                    downloadedBytes = snapshotWritten,
                                    totalBytes = expectedTotalBytes,
                                    bytesPerSecond = snapshotBps,
                                )
                            } else {
                                cur
                            }
                        }
                    }
                }
                output.flush()
            }
        }
        return segmentWritten
    }

    private fun failDownload(
        release: AppUpdateRelease,
        message: String,
        preservePartialBytes: Long = 0L,
        allowBrowserFallback: Boolean = true,
        gen: Long? = null,
    ) {
        updateState {
            if (gen != null && downloadGeneration != gen) return@updateState it
            it.copy(
                phase = AppUpdatePhase.ERROR,
                release = release,
                downloadedBytes = preservePartialBytes,
                bytesPerSecond = 0L,
                verifiedApkPath = null,
                errorMessage = message,
                showBrowserFallback = allowBrowserFallback && release.downloadUrl.isNotBlank(),
            )
        }
    }

    private fun cachedApkFile(versionCode: Long): File =
        File(platform.updatesDir(), "stu-assistant-v$versionCode.apk")

    private fun cleanupStaleCaches() {
        synchronized(stateLock) {
            if (downloadJob?.isActive == true) return
        }
        val dir = platform.updatesDir()
        if (!dir.isDirectory) return
        val (_, currentCode) = platform.currentVersion()
        val nowMs = clockMs()
        val deletedPaths = mutableSetOf<String>()
        dir.listFiles()?.forEach { file ->
            val name = file.name
            if (name.endsWith(".part") || name.endsWith(".part.meta")) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deletedPaths += file.absolutePath
                }
                return@forEach
            }
            val code = UPDATE_APK_NAME_REGEX.matchEntire(name)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val expiredByTtl = code != null && code > currentCode && (nowMs - file.lastModified() > UPDATE_STALE_APK_TTL_MS)
            if (code == null || code <= currentCode || expiredByTtl) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deletedPaths += file.absolutePath
                }
            }
        }
        if (deletedPaths.isNotEmpty()) {
            updateState { cur ->
                if (cur.verifiedApkPath != null && cur.verifiedApkPath in deletedPaths) {
                    cur.copy(
                        verifiedApkPath = null,
                        phase = if (cur.phase == AppUpdatePhase.READY_TO_INSTALL) {
                            if (cur.release != null) AppUpdatePhase.AVAILABLE else AppUpdatePhase.IDLE
                        } else {
                            cur.phase
                        },
                    )
                } else {
                    cur
                }
            }
        }
    }

    private fun cleanupOtherPartFiles(keepVersionCode: Long) {
        val dir = platform.updatesDir()
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            val name = file.name
            if (!name.endsWith(".part") && !name.endsWith(".part.meta")) return@forEach
            val code = UPDATE_PART_NAME_REGEX.matchEntire(name)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (code != keepVersionCode) {
                runCatching { file.delete() }
            }
        }
    }

    private fun cleanupOtherCachedApks(keepVersionCode: Long) {
        val dir = platform.updatesDir()
        if (!dir.isDirectory) return
        val keepName = "stu-assistant-v$keepVersionCode.apk"
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName) {
                runCatching { file.delete() }
            }
        }
    }

    private inline fun updateState(transform: (AppUpdateState) -> AppUpdateState) {
        synchronized(stateLock) {
            if (!closed) {
                _state.value = transform(_state.value)
            }
        }
    }
}

private fun defaultUpdaterHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(true)
    .build()

package com.stuassistant.app.nativeapp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

private const val UPDATE_PREFS_NAME = "native-updates"
private const val UPDATE_SKIP_KEY = "skip"
private const val UPDATE_CACHE_DIR = "updates"
private const val UPDATE_MIME_APK = "application/vnd.android.package-archive"
private const val UPDATE_MAX_REDIRECTS = 3
private const val UPDATE_PROGRESS_THROTTLE_MS = 80L
private const val UPDATE_MIN_MANUAL_CHECK_MS = 220L
private const val UPDATE_IO_BUFFER_BYTES = 32 * 1024
internal const val UPDATE_DEFAULT_MIN_APK_BYTES = 64L * 1024L
internal const val UPDATE_MAX_APK_BYTES = 256L * 1024L * 1024L
private val UPDATE_SHA256_REGEX = Regex("^[0-9a-f]{64}$")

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
    NEED_INSTALL_PERMISSION,
    READY_TO_INSTALL,
    ERROR,
}

@Immutable
data class AppUpdateState(
    val phase: AppUpdatePhase = AppUpdatePhase.IDLE,
    val release: AppUpdateRelease? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val verifiedApkPath: String? = null,
    val errorMessage: String? = null,
    val manualCheckCompleted: Boolean = false,
    val checking: Boolean = false,
    val promptVisible: Boolean = false,
    val installSignal: Long = 0L,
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
    val fallbackUrl = if (rawApk.startsWith("https://", ignoreCase = true) || rawApk.startsWith("http://", ignoreCase = true)) {
        rawApk
    } else {
        server.trimEnd('/') + "/" + rawApk.trimStart('/')
    }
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
        downloadUrl = validatedUrl?.toString() ?: fallbackUrl,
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
): ApkVerificationResult {
    if (!file.isFile) return ApkVerificationResult.Invalid("安装包文件丢失，请重新下载")
    val length = file.length()
    if (length < minApkBytes) {
        return ApkVerificationResult.Invalid("下载到的文件过小或已损坏，请重试或改用浏览器下载")
    }
    if (length > UPDATE_MAX_APK_BYTES) {
        return ApkVerificationResult.Invalid("安装包体积异常，已停止安装")
    }
    if (expectedContentLength > 0L && length != expectedContentLength) {
        return ApkVerificationResult.Invalid("安装包下载不完整，请重试")
    }
    if (release.expectedSizeBytes != null && length != release.expectedSizeBytes) {
        return ApkVerificationResult.Invalid("安装包大小与版本登记不一致，请重试或改用浏览器下载")
    }
    if (!isZipApkHeader(file)) {
        return ApkVerificationResult.Invalid("服务器返回的内容不是有效的 Android 安装包")
    }
    val expectedSha = release.sha256
    if (expectedSha != null) {
        val actualSha = computedSha256?.lowercase(Locale.ROOT) ?: computeFileSha256Hex(file)
        if (actualSha != expectedSha) {
            return ApkVerificationResult.Invalid("安装包 SHA-256 校验未通过，已自动删除损坏文件")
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
        "正在连接下载…"
    }
}

internal fun buildApkInstallIntent(context: Context, apkFile: File): Intent {
    val authority = "${context.packageName}.fileprovider"
    val uri = FileProvider.getUriForFile(context, authority, apkFile)
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, UPDATE_MIME_APK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal fun launchApkInstaller(context: Context, apkFile: File): Boolean {
    if (!apkFile.isFile) return false
    return runCatching {
        context.startActivity(buildApkInstallIntent(context, apkFile))
        true
    }.getOrDefault(false)
}

internal fun openUnknownSourcesSettings(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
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
    val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val signingInfo = info.signingInfo ?: return emptySet()
        if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        }
    } else {
        info.signatures
    } ?: return emptySet()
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

    override fun verifyArchive(
        apkFile: File,
        release: AppUpdateRelease,
        currentVersionCode: Long,
    ): ApkVerificationResult {
        val pm = app.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return ApkVerificationResult.Invalid("无法解析安装包，可能文件不完整")
        val installedPackage = app.packageName
        val archivePackage = archiveInfo.packageName.orEmpty()
        if (archivePackage != installedPackage) {
            return ApkVerificationResult.Invalid(
                "安装包标识（$archivePackage）与当前版本（$installedPackage）不同，请改用浏览器下载安装",
            )
        }
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            archiveInfo.versionCode.toLong()
        }
        if (archiveVersionCode <= currentVersionCode) {
            return ApkVerificationResult.Invalid("下载到的安装包版本不高于当前版本，请稍后重试")
        }
        val installedInfo = runCatching { pm.getPackageInfo(installedPackage, flags) }.getOrNull()
        val installedSigners = packageSignerSha256Set(installedInfo)
        val archiveSigners = packageSignerSha256Set(archiveInfo)
        if (installedSigners.isEmpty() || archiveSigners.isEmpty() || archiveSigners.none { it in installedSigners }) {
            return ApkVerificationResult.Invalid("安装包签名与当前应用不一致，已拒绝安装")
        }
        return ApkVerificationResult.Valid
    }
}

/**
 * Store-owned in-app APK updater:
 * - Anonymous HTTPS-only download from the configured same-origin public server (zero cookies / credentials).
 * - Survives tab/page navigation until completed, cancelled, or store closed.
 * - Verifies ZIP magic, Content-Length, optional SHA-256, packageName, versionCode, and signing certificate.
 * - Reuses verified cached APK across permission round-trips and cleans stale APKs automatically.
 */
class NativeAppUpdater internal constructor(
    private val platform: AppUpdatePlatform,
    private val fetchVersionMeta: suspend (path: String) -> JSONObject,
    private val serverProvider: () -> String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allowLoopbackHttpForTests: Boolean = false,
    private val minApkBytesForTests: Long = UPDATE_DEFAULT_MIN_APK_BYTES,
    private val minManualCheckMs: Long = UPDATE_MIN_MANUAL_CHECK_MS,
    private val httpClientFactory: () -> OkHttpClient = ::defaultUpdaterHttpClient,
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
    private var downloadJob: Job? = null
    private var checkJob: Job? = null
    private var autoInstallAfterPermission = false
    private var closed = false
    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    init {
        scope.launch { cleanupStaleCaches() }
    }

    fun currentVersion(): Pair<String, Long> = platform.currentVersion()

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
                        cur.phase == AppUpdatePhase.READY_TO_INSTALL ||
                        cur.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION)
                _state.value = cur.copy(
                    phase = if (keepCurrentLayout) cur.phase else AppUpdatePhase.CHECKING,
                    checking = true,
                    errorMessage = if (keepCurrentLayout) cur.errorMessage else null,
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
                                errorMessage = "未配置更新服务器地址",
                                manualCheckCompleted = true,
                                checking = false,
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
                                errorMessage = "检查更新失败，请检查网络后重试",
                                manualCheckCompleted = true,
                                checking = false,
                            )
                        }
                    }
                    return@launch
                }
                val release = if (result.optBoolean("outdated")) {
                    parseAppUpdateRelease(server, result.optJSONObject("update"), allowLoopbackHttpForTests)
                } else {
                    null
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
                            verifiedApkPath = null,
                            errorMessage = null,
                            manualCheckCompleted = manual || it.manualCheckCompleted,
                            checking = false,
                            promptVisible = false,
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
                        val keepPermission = keepReady && curState.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION
                        curState.copy(
                            phase = when {
                                keepPermission -> AppUpdatePhase.NEED_INSTALL_PERMISSION
                                keepReady -> AppUpdatePhase.READY_TO_INSTALL
                                else -> AppUpdatePhase.AVAILABLE
                            },
                            release = release,
                            downloadedBytes = if (keepReady) cachedApk.length() else 0L,
                            totalBytes = if (keepReady) cachedApk.length() else (release.expectedSizeBytes ?: -1L),
                            verifiedApkPath = if (keepReady) cachedApk.absolutePath else null,
                            errorMessage = null,
                            manualCheckCompleted = manual || curState.manualCheckCompleted,
                            checking = false,
                            promptVisible = if (manual) curState.promptVisible else showPrompt,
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
                    release = release,
                    checking = false,
                    errorMessage = "下载地址不在安全 HTTPS 同源范围内，已阻止应用内下载",
                )
                return
            }
            val (_, currentCode) = platform.currentVersion()
            val finalFile = cachedApkFile(release.versionCode)
            downloadJob = scope.launch {
                // Reuse already-downloaded APK for this exact version if it passes full verification.
                if (finalFile.isFile) {
                    updateState {
                        it.copy(
                            phase = AppUpdatePhase.VERIFYING,
                            release = release,
                            downloadedBytes = finalFile.length(),
                            totalBytes = finalFile.length(),
                            checking = false,
                            errorMessage = null,
                        )
                    }
                    val reused = verifyCompleteApk(finalFile, release, currentCode, computedSha256 = null, expectedContentLength = -1L)
                    if (reused is ApkVerificationResult.Valid) {
                        transitionAfterVerified(release, finalFile)
                        return@launch
                    } else {
                        runCatching { finalFile.delete() }
                    }
                }

                updateState {
                    it.copy(
                        phase = AppUpdatePhase.DOWNLOADING,
                        release = release,
                        downloadedBytes = 0L,
                        totalBytes = release.expectedSizeBytes ?: -1L,
                        verifiedApkPath = null,
                        checking = false,
                        errorMessage = null,
                    )
                }

                val dir = platform.updatesDir()
                if (!dir.exists() && !dir.mkdirs()) {
                    failDownload(release, "无法创建更新缓存目录，请检查手机存储空间")
                    return@launch
                }
                val partFile = File(dir, "stu-assistant-v${release.versionCode}.apk.part")
                runCatching { partFile.delete() }

                try {
                    val serverUrl = server.trimEnd('/').toHttpUrlOrNull()
                        ?: throw IOException("更新服务器地址无效")
                    val (contentLength, sha256Hex) = downloadWithSameOriginRedirects(
                        serverUrl = serverUrl,
                        initialUrl = validatedUrl,
                        partFile = partFile,
                        release = release,
                    )

                    updateState {
                        it.copy(
                            phase = AppUpdatePhase.VERIFYING,
                            downloadedBytes = partFile.length(),
                            totalBytes = if (contentLength > 0L) contentLength else partFile.length(),
                        )
                    }

                    val basicCheck = verifyDownloadedApkFile(
                        file = partFile,
                        release = release,
                        computedSha256 = sha256Hex,
                        expectedContentLength = contentLength,
                        minApkBytes = minApkBytesForTests,
                    )
                    if (basicCheck is ApkVerificationResult.Invalid) {
                        runCatching { partFile.delete() }
                        failDownload(release, basicCheck.userMessage)
                        return@launch
                    }

                    if (finalFile.exists()) runCatching { finalFile.delete() }
                    if (!partFile.renameTo(finalFile)) {
                        runCatching { partFile.delete() }
                        failDownload(release, "保存安装包失败，请重试")
                        return@launch
                    }

                    val archiveCheck = platform.verifyArchive(finalFile, release, currentCode)
                    if (archiveCheck is ApkVerificationResult.Invalid) {
                        runCatching { finalFile.delete() }
                        failDownload(release, archiveCheck.userMessage)
                        return@launch
                    }

                    cleanupOtherCachedApks(keepVersionCode = release.versionCode)
                    transitionAfterVerified(release, finalFile)
                } catch (e: CancellationException) {
                    runCatching { partFile.delete() }
                    updateState { cur ->
                        if (cur.phase == AppUpdatePhase.DOWNLOADING || cur.phase == AppUpdatePhase.VERIFYING) {
                            cur.copy(
                                phase = AppUpdatePhase.AVAILABLE,
                                downloadedBytes = 0L,
                                totalBytes = release.expectedSizeBytes ?: -1L,
                                errorMessage = null,
                            )
                        } else {
                            cur
                        }
                    }
                    throw e
                } catch (e: Exception) {
                    runCatching { partFile.delete() }
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: "下载失败，请检查网络后重试"
                    failDownload(release, msg)
                }
            }
        }
    }

    fun cancelDownload() {
        synchronized(stateLock) {
            downloadJob?.cancel()
            downloadJob = null
        }
    }

    /** Called when Activity resumes (e.g., returning from "Install unknown apps" settings). */
    fun onForegroundResumed(): File? {
        val cur = _state.value
        val path = cur.verifiedApkPath ?: return null
        val file = File(path)
        if (!file.isFile) return null
        if (cur.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION && platform.canRequestPackageInstalls()) {
            val shouldTrigger = synchronized(stateLock) {
                val trigger = autoInstallAfterPermission
                autoInstallAfterPermission = false
                trigger
            }
            updateState {
                it.copy(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    errorMessage = null,
                    installSignal = if (shouldTrigger) it.installSignal + 1L else it.installSignal,
                )
            }
            return if (shouldTrigger) file else null
        }
        return null
    }

    fun markWaitingForInstallPermission() {
        synchronized(stateLock) {
            autoInstallAfterPermission = true
        }
    }

    fun requestInstallNow(): File? {
        val cur = _state.value
        val path = cur.verifiedApkPath ?: return null
        val file = File(path)
        if (!file.isFile) {
            updateState {
                it.copy(
                    phase = AppUpdatePhase.AVAILABLE,
                    verifiedApkPath = null,
                    errorMessage = "安装包缓存已被清理，请重新下载",
                )
            }
            return null
        }
        if (!platform.canRequestPackageInstalls()) {
            synchronized(stateLock) { autoInstallAfterPermission = true }
            updateState { it.copy(phase = AppUpdatePhase.NEED_INSTALL_PERMISSION, errorMessage = null) }
            return null
        }
        updateState { it.copy(phase = AppUpdatePhase.READY_TO_INSTALL, errorMessage = null) }
        return file
    }

    fun reportInstallerLaunchFailed() {
        updateState {
            it.copy(
                phase = AppUpdatePhase.ERROR,
                errorMessage = "无法唤起系统安装器，请点击下方「浏览器下载」完成升级",
            )
        }
    }

    fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            downloadJob?.cancel()
            checkJob?.cancel()
        }
        scope.cancel()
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
        )
        if (basic is ApkVerificationResult.Invalid) return basic
        return platform.verifyArchive(file, release, currentCode)
    }

    private fun transitionAfterVerified(release: AppUpdateRelease, finalFile: File) {
        if (platform.canRequestPackageInstalls()) {
            updateState {
                it.copy(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    release = release,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    verifiedApkPath = finalFile.absolutePath,
                    errorMessage = null,
                    installSignal = it.installSignal + 1L,
                )
            }
        } else {
            synchronized(stateLock) { autoInstallAfterPermission = true }
            updateState {
                it.copy(
                    phase = AppUpdatePhase.NEED_INSTALL_PERMISSION,
                    release = release,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    verifiedApkPath = finalFile.absolutePath,
                    errorMessage = null,
                )
            }
        }
    }

    private suspend fun downloadWithSameOriginRedirects(
        serverUrl: HttpUrl,
        initialUrl: HttpUrl,
        partFile: File,
        release: AppUpdateRelease,
    ): Pair<Long, String> = withContext(ioDispatcher) {
        var currentUrl = initialUrl
        var hops = 0
        while (true) {
            coroutineContext.ensureActive()
            val req = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "$UPDATE_MIME_APK, application/octet-stream;q=0.9, */*;q=0.1")
                .header("Cache-Control", "no-cache")
                .build()
            val call = httpClient.newCall(req)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    httpClient.dispatcher.executorService.execute {
                        runCatching { call.cancel() }
                    }
                }
            }
            val response = try {
                call.execute()
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                throw IOException("下载连接中断，请检查网络后重试", e)
            } finally {
                if (call.isCanceled()) {
                    cancelHandle?.dispose()
                }
            }
            try {
                response.use { resp ->
                    if (resp.code in 301..303 || resp.code == 307 || resp.code == 308) {
                        val loc = resp.header("Location")?.trim()
                            ?: throw IOException("下载跳转缺少目标地址")
                        if (++hops > UPDATE_MAX_REDIRECTS) {
                            throw IOException("下载跳转次数过多")
                        }
                        val nextUrl = currentUrl.resolve(loc)
                            ?: throw IOException("下载跳转地址无效")
                        currentUrl = validateSameOriginApkUrl(serverUrl, nextUrl, allowLoopbackHttpForTests)
                            ?: throw IOException("下载跳转离开安全 HTTPS 同源地址，已拦截")
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("安装包下载失败（HTTP ${resp.code}）")
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                        throw IOException("服务器未返回有效的 APK 安装包，请稍后重试")
                    }
                    val body = resp.body ?: throw IOException("安装包响应为空")
                    val contentLength = body.contentLength()
                    if (contentLength > UPDATE_MAX_APK_BYTES) {
                        throw IOException("安装包体积超出安全限制")
                    }
                    val displayTotal = when {
                        contentLength > 0L -> contentLength
                        release.expectedSizeBytes != null -> release.expectedSizeBytes
                        else -> -1L
                    }
                    updateState { it.copy(totalBytes = displayTotal) }

                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(UPDATE_IO_BUFFER_BYTES)
                    var written = 0L
                    var lastEmitAt = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n <= 0) break
                                written += n
                                if (written > UPDATE_MAX_APK_BYTES) {
                                    throw IOException("安装包体积超出安全限制")
                                }
                                output.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= UPDATE_PROGRESS_THROTTLE_MS) {
                                    lastEmitAt = now
                                    val snapshotWritten = written
                                    updateState { cur ->
                                        if (cur.phase == AppUpdatePhase.DOWNLOADING) {
                                            cur.copy(downloadedBytes = snapshotWritten, totalBytes = displayTotal)
                                        } else {
                                            cur
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                    return@withContext contentLength to digest.digest().toLowerHex()
                }
            } finally {
                cancelHandle?.dispose()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("下载异常中断")
    }

    private fun failDownload(release: AppUpdateRelease, message: String) {
        updateState {
            it.copy(
                phase = AppUpdatePhase.ERROR,
                release = release,
                downloadedBytes = 0L,
                verifiedApkPath = null,
                errorMessage = message,
            )
        }
    }

    private fun cachedApkFile(versionCode: Long): File =
        File(platform.updatesDir(), "stu-assistant-v$versionCode.apk")

    private fun cleanupStaleCaches() {
        val dir = platform.updatesDir()
        if (!dir.isDirectory) return
        val (_, currentCode) = platform.currentVersion()
        dir.listFiles()?.forEach { file ->
            val name = file.name
            if (name.endsWith(".part")) {
                runCatching { file.delete() }
                return@forEach
            }
            val code = Regex("^stu-assistant-v(\\d+)\\.apk$").matchEntire(name)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (code == null || code <= currentCode) {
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

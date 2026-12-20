package com.stuassistant.app.nativeapp

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassDarkTheme
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val UPDATE_POLL_INTERVAL_MS = 300_000L

private val ProgressSheenEasing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
private val ProgressCometEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

private enum class UpdateProgressVisualPhase {
    CONNECTING,
    DOWNLOADING,
    VERIFYING,
}

private enum class UpdateActionBucket {
    CHECK,
    AVAILABLE,
    BUSY_DOWNLOAD,
    PERMISSION,
    READY,
    ERROR_WITH_RELEASE,
    ERROR_NO_RELEASE,
}

private enum class PromptActionBucket {
    AVAILABLE,
    BUSY_DOWNLOAD,
    PERMISSION,
    READY,
    ERROR,
}

@Immutable
private data class CachedProgressSnapshot(
    val visualPhase: UpdateProgressVisualPhase,
    val progressFraction: Float?,
    val statusText: String,
    val versionLabel: String?,
)

@Immutable
private data class PromptBodySnapshot(
    val isError: Boolean,
    val lines: List<String>,
)

private fun resolveUpdateProgressPhase(state: AppUpdateState): UpdateProgressVisualPhase = when {
    state.phase == AppUpdatePhase.VERIFYING -> UpdateProgressVisualPhase.VERIFYING
    state.downloadedBytes <= 0L || state.progressFraction == null -> UpdateProgressVisualPhase.CONNECTING
    else -> UpdateProgressVisualPhase.DOWNLOADING
}

@Composable
private fun updateExpandEnter(reduced: Boolean): EnterTransition =
    if (reduced) EnterTransition.None else expandVertically(NativeMotion.expand()) + NativeMotion.fadeIn(160)

@Composable
private fun updateCollapseExit(reduced: Boolean): ExitTransition =
    if (reduced) ExitTransition.None else shrinkVertically(NativeMotion.collapse()) + NativeMotion.fadeOut(120)

@Composable
private fun UpdateProgressBar(
    visualPhase: UpdateProgressVisualPhase,
    progressFraction: Float?,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val dark = LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()
    val trackColor = c.brand.copy(alpha = if (dark) 0.22f else 0.14f)

    // Hoisted critically-damped monotonic fill shared across CONNECTING -> DOWNLOADING -> VERIFYING.
    val targetFraction = when (visualPhase) {
        UpdateProgressVisualPhase.CONNECTING -> 0f
        UpdateProgressVisualPhase.DOWNLOADING -> (progressFraction ?: 0f).coerceIn(0f, 1f)
        UpdateProgressVisualPhase.VERIFYING -> 1f
    }
    val progressState: State<Float> = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = if (reduced) {
            snap()
        } else {
            spring(
                dampingRatio = 1.0f,
                stiffness = 260f,
                visibilityThreshold = 0.001f,
            )
        },
        label = "updateProgressFill",
    )

    // Strictly skip rememberInfiniteTransition under reduced motion.
    val needsActiveSheen = visualPhase == UpdateProgressVisualPhase.DOWNLOADING && targetFraction < 0.995f
    val sweepState: State<Float>? = if (reduced) {
        null
    } else {
        when (visualPhase) {
            UpdateProgressVisualPhase.CONNECTING -> {
                val infinite = rememberInfiniteTransition(label = "updateProgressConnecting")
                infinite.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 1350, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "updateConnectingComet",
                )
            }

            UpdateProgressVisualPhase.DOWNLOADING -> if (needsActiveSheen) {
                val infinite = rememberInfiniteTransition(label = "updateProgressSheen")
                infinite.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 1600, easing = ProgressSheenEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "updateDownloadSheen",
                )
            } else {
                null
            }

            UpdateProgressVisualPhase.VERIFYING -> {
                val infinite = rememberInfiniteTransition(label = "updateProgressVerify")
                infinite.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 1100, easing = ProgressCometEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "updateVerifyScan",
                )
            }
        }
    }

    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(7.dp)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val radius = h / 2f
                val corner = CornerRadius(radius, radius)
                val trackPath = Path().apply {
                    if (w > 0f && h > 0f) {
                        addRoundRect(RoundRect(0f, 0f, w, h, corner))
                    }
                }
                val fillPath = Path()
                val fillTopColor = lerp(c.brand, Color.White, if (dark) 0.18f else 0.14f)
                val fillBrush = Brush.verticalGradient(
                    colors = listOf(fillTopColor, c.brand),
                    startY = 0f,
                    endY = h.coerceAtLeast(1f),
                )
                val connectingStaticColor = c.brand.copy(alpha = 0.72f)
                val verifyingStaticColor = c.brand.copy(alpha = 0.78f)
                val sheenBandWidth = (w * 0.32f).coerceAtLeast(h * 3f)
                val verifyBandWidth = (w * 0.36f).coerceAtLeast(h * 3.5f)
                val sheenColors = listOf(
                    Color.Transparent,
                    Color.White.copy(alpha = if (dark) 0.28f else 0.24f),
                    Color.Transparent,
                )
                val verifyColors = listOf(
                    Color.Transparent,
                    Color.White.copy(alpha = if (dark) 0.38f else 0.34f),
                    Color.Transparent,
                )

                onDrawBehind {
                    if (w <= 0f || h <= 0f) return@onDrawBehind

                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset.Zero,
                        size = size,
                        cornerRadius = corner,
                    )

                    when (visualPhase) {
                        UpdateProgressVisualPhase.CONNECTING -> {
                            if (reduced || sweepState == null) {
                                val pillW = (w * 0.38f).coerceAtLeast(h).coerceAtMost(w)
                                drawRoundRect(
                                    color = connectingStaticColor,
                                    topLeft = Offset.Zero,
                                    size = Size(pillW, h),
                                    cornerRadius = corner,
                                )
                            } else {
                                val t = sweepState.value.coerceIn(0f, 1f)
                                val head = ProgressCometEasing.transform(t)
                                val tailT = ((t - 0.28f) / 0.72f).coerceIn(0f, 1f)
                                val tail = ProgressCometEasing.transform(tailT)
                                val startX = (tail * w).coerceIn(0f, w)
                                val endX = (head * w).coerceIn(startX, w)
                                val pillW = endX - startX
                                if (pillW > 0.5f) {
                                    clipPath(trackPath) {
                                        drawRoundRect(
                                            brush = fillBrush,
                                            topLeft = Offset(startX, 0f),
                                            size = Size(pillW, h),
                                            cornerRadius = corner,
                                        )
                                    }
                                }
                            }
                        }

                        UpdateProgressVisualPhase.DOWNLOADING -> {
                            val frac = progressState.value.coerceIn(0f, 1f)
                            val fillW = maxOf(h, w * frac).coerceAtMost(w)
                            drawRoundRect(
                                brush = fillBrush,
                                topLeft = Offset.Zero,
                                size = Size(fillW, h),
                                cornerRadius = corner,
                            )
                            val sheenT = sweepState?.value
                            if (!reduced && sheenT != null && fillW > h * 1.5f) {
                                fillPath.reset()
                                fillPath.addRoundRect(RoundRect(0f, 0f, fillW, h, corner))
                                val travel = -sheenBandWidth + (fillW + sheenBandWidth * 2f) * sheenT
                                val sheenBrush = Brush.horizontalGradient(
                                    colors = sheenColors,
                                    startX = travel,
                                    endX = travel + sheenBandWidth,
                                )
                                clipPath(fillPath) {
                                    drawRect(
                                        brush = sheenBrush,
                                        topLeft = Offset(travel, 0f),
                                        size = Size(sheenBandWidth, h),
                                    )
                                }
                            }
                        }

                        UpdateProgressVisualPhase.VERIFYING -> {
                            if (reduced || sweepState == null) {
                                drawRoundRect(
                                    color = verifyingStaticColor,
                                    topLeft = Offset.Zero,
                                    size = size,
                                    cornerRadius = corner,
                                )
                            } else {
                                val frac = progressState.value.coerceIn(0f, 1f)
                                val fillW = maxOf(h, w * frac).coerceAtMost(w)
                                drawRoundRect(
                                    brush = fillBrush,
                                    topLeft = Offset.Zero,
                                    size = Size(fillW, h),
                                    cornerRadius = corner,
                                )
                                val scanT = sweepState.value.coerceIn(0f, 1f)
                                val travel = -verifyBandWidth + (w + verifyBandWidth * 2f) * scanT
                                val verifyBrush = Brush.horizontalGradient(
                                    colors = verifyColors,
                                    startX = travel,
                                    endX = travel + verifyBandWidth,
                                )
                                clipPath(trackPath) {
                                    drawRect(
                                        brush = verifyBrush,
                                        topLeft = Offset(travel, 0f),
                                        size = Size(verifyBandWidth, h),
                                    )
                                }
                            }
                        }
                    }
                }
            },
    )
}

private fun updateStatusBadge(state: AppUpdateState): Pair<String, Int>? = when (state.phase) {
    AppUpdatePhase.CHECKING -> "检查中" to 0
    AppUpdatePhase.UP_TO_DATE -> "已是最新" to 1
    AppUpdatePhase.AVAILABLE -> state.release?.let { "新版 ${it.versionName}" to 2 }
    AppUpdatePhase.DOWNLOADING -> "下载中" to 2
    AppUpdatePhase.VERIFYING -> "校验中" to 2
    AppUpdatePhase.NEED_INSTALL_PERMISSION -> "待授权" to 3
    AppUpdatePhase.READY_TO_INSTALL -> "待安装" to 1
    AppUpdatePhase.ERROR -> "未完成" to 4
    AppUpdatePhase.IDLE -> null
}

@Composable
private fun updateBadgeColor(tone: Int): Color {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    return when (tone) {
        1 -> tones.leaf
        2 -> c.brand
        3 -> tones.amber
        4 -> c.danger
        else -> c.muted
    }
}

private fun updateSectionSubtitle(state: AppUpdateState): String {
    val rel = state.release
    return when (state.phase) {
        AppUpdatePhase.CHECKING -> "正在检查新版本…"
        AppUpdatePhase.UP_TO_DATE -> "当前已经是最新版本。"
        AppUpdatePhase.AVAILABLE -> if (rel != null) {
            val sizeSuffix = rel.expectedSizeBytes?.let { bytes ->
                " · ${String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))}"
            }.orEmpty()
            "发现新版本 ${rel.versionName}$sizeSuffix，可在应用内一键下载并校验安装。"
        } else {
            "发现新版本，可在应用内一键升级。"
        }
        AppUpdatePhase.DOWNLOADING -> "正在从官方同源 HTTPS 通道下载安装包…"
        AppUpdatePhase.VERIFYING -> "正在校验安装包签名与完整性…"
        AppUpdatePhase.NEED_INSTALL_PERMISSION -> "安装包已校验通过，开启「安装未知应用」权限后返回将自动继续安装。"
        AppUpdatePhase.READY_TO_INSTALL -> "安装包已校验就绪，点击即可唤起系统安装器完成升级。"
        AppUpdatePhase.ERROR -> state.errorMessage ?: "更新未能完成，可重试或改用浏览器下载。"
        AppUpdatePhase.IDLE -> "支持应用内检测与一键下载安装。"
    }
}

private fun triggerManualInstall(context: Context, updater: NativeAppUpdater) {
    val file = updater.requestInstallNow()
    if (file != null) {
        if (!launchApkInstaller(context, file)) {
            updater.reportInstallerLaunchFailed()
        }
    } else if (updater.state.value.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION) {
        updater.markWaitingForInstallPermission()
        if (!openUnknownSourcesSettings(context)) {
            updater.reportInstallerLaunchFailed()
        }
    }
}

@Composable
fun NativeUpdateSection(store: NativeStore) {
    val context = LocalContext.current
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val updater = store.updater
    val version = remember(updater) { updater.currentVersion() }
    val u by updater.state.collectAsState()
    val rel = u.release
    var cachedRelease by remember { mutableStateOf(rel) }
    if (rel != null) cachedRelease = rel

    val badge = updateStatusBadge(u)
    val subtitleText = updateSectionSubtitle(u)
    val subtitleColor by animateColorAsState(
        targetValue = if (u.phase == AppUpdatePhase.ERROR) c.danger else c.muted,
        animationSpec = if (reduced) snap() else tween(160),
        label = "updateSubtitleColor",
    )

    val showProgress = u.phase == AppUpdatePhase.DOWNLOADING || u.phase == AppUpdatePhase.VERIFYING
    val liveProgressSnapshot = if (showProgress) {
        CachedProgressSnapshot(
            visualPhase = resolveUpdateProgressPhase(u),
            progressFraction = u.progressFraction,
            statusText = if (u.phase == AppUpdatePhase.VERIFYING) {
                "正在校验安装包完整性与签名…"
            } else {
                formatUpdateByteProgress(u.downloadedBytes, u.totalBytes)
            },
            versionLabel = rel?.let { "v${it.versionName}" },
        )
    } else {
        null
    }
    var cachedProgress by remember { mutableStateOf(liveProgressSnapshot) }
    if (liveProgressSnapshot != null) cachedProgress = liveProgressSnapshot

    val currentNotes = rel?.notes.orEmpty()
    var lastNotes by remember { mutableStateOf(currentNotes) }
    if (currentNotes.isNotEmpty()) lastNotes = currentNotes

    val actionBucket = when (u.phase) {
        AppUpdatePhase.IDLE,
        AppUpdatePhase.UP_TO_DATE,
        AppUpdatePhase.CHECKING -> UpdateActionBucket.CHECK
        AppUpdatePhase.AVAILABLE -> if (rel != null) UpdateActionBucket.AVAILABLE else UpdateActionBucket.CHECK
        AppUpdatePhase.DOWNLOADING,
        AppUpdatePhase.VERIFYING -> UpdateActionBucket.BUSY_DOWNLOAD
        AppUpdatePhase.NEED_INSTALL_PERMISSION -> UpdateActionBucket.PERMISSION
        AppUpdatePhase.READY_TO_INSTALL -> UpdateActionBucket.READY
        AppUpdatePhase.ERROR -> if (rel != null) UpdateActionBucket.ERROR_WITH_RELEASE else UpdateActionBucket.ERROR_NO_RELEASE
    }

    MeSectionHeader("版本与更新", "spark")
    NCard {
        Column(
            Modifier
                .fillMaxWidth()
                .animateContentSize(
                    animationSpec = if (reduced) snap() else NativeMotion.expand(),
                ),
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        NText("当前版本 ${version.first}", 16, bold = true, maxLines = 1, softWrap = false)
                    }
                    AnimatedContent(
                        targetState = badge,
                        transitionSpec = {
                            val spec = if (reduced) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (NativeMotion.fadeIn(160) + scaleIn(NativeMotion.select(), 0.92f))
                                    .togetherWith(NativeMotion.fadeOut(110) + scaleOut(NativeMotion.exit(110), 0.92f))
                            }
                            spec.using(SizeTransform(clip = false))
                        },
                        contentAlignment = Alignment.CenterEnd,
                        contentKey = { it?.first },
                        label = "updateBadge",
                    ) { targetBadge ->
                        if (targetBadge != null) {
                            val targetColor = updateBadgeColor(targetBadge.second)
                            val animatedBadgeColor by animateColorAsState(
                                targetValue = targetColor,
                                animationSpec = if (reduced) snap() else NativeMotion.select(),
                                label = "updateBadgeColor",
                            )
                            NTag(targetBadge.first, color = animatedBadgeColor)
                        }
                    }
                }

                AnimatedContent(
                    targetState = subtitleText,
                    transitionSpec = {
                        val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
                        val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
                        (enter togetherWith exit).using(
                            SizeTransform(clip = false) { _, _ -> snap() },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = "updateSubtitle",
                ) { text ->
                    NText(
                        text = text,
                        size = 13,
                        color = subtitleColor,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            AnimatedVisibility(
                visible = showProgress,
                enter = updateExpandEnter(reduced),
                exit = updateCollapseExit(reduced),
            ) {
                val snapshot = liveProgressSnapshot ?: cachedProgress
                if (snapshot != null) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        UpdateProgressBar(
                            visualPhase = snapshot.visualPhase,
                            progressFraction = snapshot.progressFraction,
                            reduced = reduced,
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NText(
                                text = snapshot.statusText,
                                size = 12,
                                muted = true,
                                tabularNums = true,
                            )
                            snapshot.versionLabel?.let { label ->
                                NText(label, 12, muted = true, tabularNums = true)
                            }
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = actionBucket,
                transitionSpec = {
                    val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
                    val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
                    (enter togetherWith exit).using(
                        SizeTransform(clip = false) { _, _ -> snap() },
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                label = "updateActions",
            ) { bucket ->
                val activeRel = rel ?: cachedRelease
                when (bucket) {
                    UpdateActionBucket.CHECK -> {
                        val checkingNow = u.checking || u.phase == AppUpdatePhase.CHECKING
                        NButton(
                            label = if (checkingNow) "检查中…" else "检查更新",
                            onClick = { updater.checkForUpdate(manual = true) },
                            enabled = !checkingNow,
                            modifier = Modifier.fillMaxWidth(),
                            haptic = NativeButtonHaptic.Submit,
                        )
                    }

                    UpdateActionBucket.AVAILABLE -> {
                        if (activeRel != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                NButton(
                                    label = "一键更新 ${activeRel.versionName}",
                                    onClick = { updater.startDownloadAndInstall(activeRel) },
                                    enabled = !u.checking,
                                    primary = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    haptic = NativeButtonHaptic.Submit,
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    NButton(
                                        label = if (u.checking) "检查中…" else "重新检查",
                                        onClick = { updater.checkForUpdate(manual = true) },
                                        enabled = !u.checking,
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Utility,
                                    )
                                    NButton(
                                        label = "浏览器下载",
                                        onClick = { nativeOpenLink(context, activeRel.downloadUrl) },
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Navigation,
                                    )
                                }
                            }
                        }
                    }

                    UpdateActionBucket.BUSY_DOWNLOAD -> {
                        val verifying = u.phase == AppUpdatePhase.VERIFYING
                        NButton(
                            label = if (verifying) "正在校验安装包…" else "取消下载",
                            onClick = { if (!verifying) updater.cancelDownload() },
                            enabled = !verifying,
                            modifier = Modifier.fillMaxWidth(),
                            haptic = NativeButtonHaptic.Utility,
                        )
                    }

                    UpdateActionBucket.PERMISSION -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            NButton(
                                label = "去开启「安装未知应用」并继续安装",
                                onClick = {
                                    updater.markWaitingForInstallPermission()
                                    if (!openUnknownSourcesSettings(context)) {
                                        updater.reportInstallerLaunchFailed()
                                    }
                                },
                                primary = true,
                                modifier = Modifier.fillMaxWidth(),
                                haptic = NativeButtonHaptic.Navigation,
                            )
                            if (activeRel != null) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    NButton(
                                        label = "已开启，安装",
                                        onClick = { triggerManualInstall(context, updater) },
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Submit,
                                    )
                                    NButton(
                                        label = "浏览器下载",
                                        onClick = { nativeOpenLink(context, activeRel.downloadUrl) },
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Navigation,
                                    )
                                }
                            }
                        }
                    }

                    UpdateActionBucket.READY -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            NButton(
                                label = if (activeRel != null) "立即安装 ${activeRel.versionName}" else "立即安装",
                                onClick = { triggerManualInstall(context, updater) },
                                enabled = !u.checking,
                                primary = true,
                                modifier = Modifier.fillMaxWidth(),
                                haptic = NativeButtonHaptic.Submit,
                            )
                            if (activeRel != null) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    NButton(
                                        label = if (u.checking) "检查中…" else "重新检查",
                                        onClick = { updater.checkForUpdate(manual = true) },
                                        enabled = !u.checking,
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Utility,
                                    )
                                    NButton(
                                        label = "浏览器下载",
                                        onClick = { nativeOpenLink(context, activeRel.downloadUrl) },
                                        modifier = Modifier.weight(1f),
                                        haptic = NativeButtonHaptic.Navigation,
                                    )
                                }
                            }
                        }
                    }

                    UpdateActionBucket.ERROR_WITH_RELEASE -> {
                        if (activeRel != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                NButton(
                                    label = "重试更新",
                                    onClick = { updater.startDownloadAndInstall(activeRel) },
                                    primary = true,
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Submit,
                                )
                                NButton(
                                    label = "浏览器下载",
                                    onClick = { nativeOpenLink(context, activeRel.downloadUrl) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Navigation,
                                )
                            }
                        }
                    }

                    UpdateActionBucket.ERROR_NO_RELEASE -> {
                        NButton(
                            label = "重新检查",
                            onClick = { updater.checkForUpdate(manual = true) },
                            modifier = Modifier.fillMaxWidth(),
                            haptic = NativeButtonHaptic.Submit,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = currentNotes.isNotEmpty(),
                enter = updateExpandEnter(reduced),
                exit = updateCollapseExit(reduced),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    NDivider()
                    lastNotes.forEach { note ->
                        NText("· $note", 13, muted = true)
                    }
                }
            }
        }
    }
}

@Composable
fun NativeUpdatePrompt(
    store: NativeStore,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    allowDisplay: Boolean = true,
) {
    val context = LocalContext.current
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val updater = store.updater
    val s by store.state.collectAsState()
    val u by updater.state.collectAsState()
    val foreground = LocalNativeForegroundEpoch.current
    var handledInstallSignal by remember(updater) { mutableLongStateOf(u.installSignal) }

    // Periodic silent version check while in foreground.
    LaunchedEffect(s.server, foreground) {
        if (s.server.isBlank()) return@LaunchedEffect
        while (isActive) {
            updater.checkForUpdate(manual = false)
            delay(UPDATE_POLL_INTERVAL_MS)
        }
    }

    // Resume installation automatically once returning from "Install unknown apps" settings.
    LaunchedEffect(foreground) {
        updater.onForegroundResumed()
    }

    // Single Activity-level installer launcher so both About page and floating prompt share one launch path.
    LaunchedEffect(u.installSignal) {
        if (u.installSignal > handledInstallSignal) {
            handledInstallSignal = u.installSignal
            val apkPath = u.verifiedApkPath
            if (!apkPath.isNullOrBlank()) {
                if (!launchApkInstaller(context, File(apkPath))) {
                    updater.reportInstallerLaunchFailed()
                }
            }
        }
    }

    val shown = u.release
    var cachedShown by remember { mutableStateOf(shown) }
    if (shown != null) cachedShown = shown
    val visible = allowDisplay && shown != null && u.promptVisible

    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxWidth(),
        enter = if (reduced) EnterTransition.None else slideInVertically(NativeMotion.sheet()) { it / 2 } + NativeMotion.fadeIn(180),
        exit = if (reduced) ExitTransition.None else slideOutVertically(NativeMotion.exit(150)) { it / 2 } + NativeMotion.fadeOut(130),
    ) {
        val active = shown ?: cachedShown ?: return@AnimatedVisibility
        val showPromptProgress = u.phase == AppUpdatePhase.DOWNLOADING || u.phase == AppUpdatePhase.VERIFYING
        val livePromptProgress = if (showPromptProgress) {
            CachedProgressSnapshot(
                visualPhase = resolveUpdateProgressPhase(u),
                progressFraction = u.progressFraction,
                statusText = if (u.phase == AppUpdatePhase.VERIFYING) {
                    "正在校验安装包签名与完整性…"
                } else {
                    formatUpdateByteProgress(u.downloadedBytes, u.totalBytes)
                },
                versionLabel = null,
            )
        } else {
            null
        }
        var cachedPromptProgress by remember { mutableStateOf(livePromptProgress) }
        if (livePromptProgress != null) cachedPromptProgress = livePromptProgress

        val promptTitle = when (u.phase) {
            AppUpdatePhase.DOWNLOADING -> "正在下载 v${active.versionName}"
            AppUpdatePhase.VERIFYING -> "正在校验 v${active.versionName} 安装包"
            AppUpdatePhase.NEED_INSTALL_PERMISSION -> "需要开启应用内安装权限"
            AppUpdatePhase.READY_TO_INSTALL -> "v${active.versionName} 安装包已就绪"
            AppUpdatePhase.ERROR -> "v${active.versionName} 更新未完成"
            else -> "新版本 ${active.versionName} 可以更新${if (active.mandatory) "（必须更新）" else ""}"
        }

        val liveBodySnapshot: PromptBodySnapshot? = when {
            showPromptProgress -> null
            u.phase == AppUpdatePhase.NEED_INSTALL_PERMISSION -> PromptBodySnapshot(
                isError = false,
                lines = listOf("开启「安装未知应用」权限后返回，将自动继续安装。"),
            )
            u.phase == AppUpdatePhase.READY_TO_INSTALL -> PromptBodySnapshot(
                isError = false,
                lines = listOf("安装包已通过本机校验，点击即可安装。"),
            )
            u.phase == AppUpdatePhase.ERROR -> PromptBodySnapshot(
                isError = true,
                lines = listOf(u.errorMessage ?: "下载失败，可重试或改用浏览器下载。"),
            )
            active.notes.isNotEmpty() -> PromptBodySnapshot(
                isError = false,
                lines = active.notes.take(3).map { "· $it" },
            )
            else -> null
        }
        var cachedPromptBody by remember { mutableStateOf(liveBodySnapshot) }
        if (liveBodySnapshot != null) cachedPromptBody = liveBodySnapshot

        val promptBodyColor by animateColorAsState(
            targetValue = if ((liveBodySnapshot ?: cachedPromptBody)?.isError == true) c.danger else c.muted,
            animationSpec = if (reduced) snap() else tween(160),
            label = "updatePromptBodyColor",
        )

        val promptActionBucket = when (u.phase) {
            AppUpdatePhase.DOWNLOADING,
            AppUpdatePhase.VERIFYING -> PromptActionBucket.BUSY_DOWNLOAD
            AppUpdatePhase.NEED_INSTALL_PERMISSION -> PromptActionBucket.PERMISSION
            AppUpdatePhase.READY_TO_INSTALL -> PromptActionBucket.READY
            AppUpdatePhase.ERROR -> PromptActionBucket.ERROR
            else -> PromptActionBucket.AVAILABLE
        }

        CompositionLocalProvider(LocalNativeBackdrop provides backdrop) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                NativeStyledDialogSurface(
                    backdrop = backdrop,
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxWidth(),
                    shape = RoundedRectangle(18.dp),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .animateContentSize(
                                animationSpec = if (reduced) snap() else NativeMotion.expand(),
                            ),
                    ) {
                        AnimatedContent(
                            targetState = promptTitle,
                            transitionSpec = {
                                val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
                                val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
                                (enter togetherWith exit).using(
                                    SizeTransform(clip = false) { _, _ -> snap() },
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = "updatePromptTitle",
                        ) { titleText ->
                            NText(
                                text = titleText,
                                size = 15,
                                bold = true,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }

                        // Single shared UpdateProgressBar across DOWNLOADING -> VERIFYING so progress never resets.
                        AnimatedVisibility(
                            visible = showPromptProgress,
                            enter = updateExpandEnter(reduced),
                            exit = updateCollapseExit(reduced),
                        ) {
                            val snapshot = livePromptProgress ?: cachedPromptProgress
                            if (snapshot != null) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    UpdateProgressBar(
                                        visualPhase = snapshot.visualPhase,
                                        progressFraction = snapshot.progressFraction,
                                        reduced = reduced,
                                    )
                                    NText(
                                        text = snapshot.statusText,
                                        size = 12,
                                        muted = true,
                                        tabularNums = true,
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = liveBodySnapshot != null,
                            enter = updateExpandEnter(reduced),
                            exit = updateCollapseExit(reduced),
                        ) {
                            val body = liveBodySnapshot ?: cachedPromptBody
                            if (body != null) {
                                AnimatedContent(
                                    targetState = body,
                                    transitionSpec = {
                                        val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
                                        val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
                                        (enter togetherWith exit).using(
                                            SizeTransform(clip = false) { _, _ -> snap() },
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    label = "updatePromptBody",
                                ) { targetBody ->
                                    Column(
                                        Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        targetBody.lines.forEach { line ->
                                            NText(
                                                text = line,
                                                size = 12,
                                                color = promptBodyColor,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        AnimatedContent(
                            targetState = promptActionBucket,
                            transitionSpec = {
                                val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
                                val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
                                (enter togetherWith exit).using(
                                    SizeTransform(clip = false) { _, _ -> snap() },
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp),
                            label = "updatePromptActions",
                        ) { bucket ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                when (bucket) {
                                    PromptActionBucket.BUSY_DOWNLOAD -> {
                                        val verifying = u.phase == AppUpdatePhase.VERIFYING
                                        NButton(
                                            label = if (verifying) "校验中…" else "取消下载",
                                            onClick = { if (!verifying) updater.cancelDownload() },
                                            enabled = !verifying,
                                            modifier = Modifier.fillMaxWidth(),
                                            haptic = NativeButtonHaptic.Utility,
                                        )
                                    }

                                    PromptActionBucket.PERMISSION -> {
                                        if (!active.mandatory) {
                                            NButton(
                                                label = "稍后",
                                                onClick = { updater.dismissPrompt() },
                                                modifier = Modifier.weight(1f),
                                                haptic = NativeButtonHaptic.Utility,
                                            )
                                        }
                                        NButton(
                                            label = "去开启权限",
                                            onClick = {
                                                updater.markWaitingForInstallPermission()
                                                if (!openUnknownSourcesSettings(context)) {
                                                    updater.reportInstallerLaunchFailed()
                                                }
                                            },
                                            primary = true,
                                            modifier = Modifier.weight(1f),
                                            haptic = NativeButtonHaptic.Navigation,
                                        )
                                    }

                                    PromptActionBucket.READY -> {
                                        if (!active.mandatory) {
                                            NButton(
                                                label = "稍后",
                                                onClick = { updater.dismissPrompt() },
                                                modifier = Modifier.weight(1f),
                                                haptic = NativeButtonHaptic.Utility,
                                            )
                                        }
                                        NButton(
                                            label = "立即安装",
                                            onClick = { triggerManualInstall(context, updater) },
                                            primary = true,
                                            modifier = Modifier.weight(1f),
                                            haptic = NativeButtonHaptic.Submit,
                                        )
                                    }

                                    PromptActionBucket.ERROR -> {
                                        NButton(
                                            label = "浏览器下载",
                                            onClick = { nativeOpenLink(context, active.downloadUrl) },
                                            modifier = Modifier.weight(1f),
                                            haptic = NativeButtonHaptic.Navigation,
                                        )
                                        NButton(
                                            label = "重试",
                                            onClick = { updater.startDownloadAndInstall(active) },
                                            primary = true,
                                            modifier = Modifier.weight(1f),
                                            haptic = NativeButtonHaptic.Submit,
                                        )
                                    }

                                    PromptActionBucket.AVAILABLE -> {
                                        if (!active.mandatory) {
                                            NButton(
                                                label = "稍后",
                                                onClick = { updater.dismissPrompt() },
                                                modifier = Modifier.weight(1f),
                                                haptic = NativeButtonHaptic.Utility,
                                            )
                                        }
                                        NButton(
                                            label = "一键更新",
                                            onClick = { updater.startDownloadAndInstall(active) },
                                            primary = true,
                                            modifier = Modifier.weight(1f),
                                            haptic = NativeButtonHaptic.Submit,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

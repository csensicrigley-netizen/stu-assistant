package com.stuassistant.app.nativeapp

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val UPDATE_POLL_INTERVAL_MS = 300_000L

@Composable
private fun updateExpandEnter(reduced: Boolean): EnterTransition =
    if (reduced) EnterTransition.None else expandVertically(NativeMotion.expand()) + NativeMotion.fadeIn(160)

@Composable
private fun updateCollapseExit(reduced: Boolean): ExitTransition =
    if (reduced) ExitTransition.None else shrinkVertically(NativeMotion.collapse()) + NativeMotion.fadeOut(120)

@Composable
private fun UpdateProgressBar(
    progressFraction: Float?,
    indeterminate: Boolean,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val shape = Capsule()
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(shape)
            .background(c.border.copy(alpha = 0.55f)),
    ) {
        if (!indeterminate && progressFraction != null) {
            val animated by animateFloatAsState(
                targetValue = progressFraction.coerceIn(0f, 1f),
                animationSpec = if (reduced) snap() else NativeMotion.select(0.005f),
                label = "updateProgress",
            )
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(animated.coerceAtLeast(0.02f))
                    .clip(shape)
                    .background(c.brand),
            )
        } else if (reduced) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.38f)
                    .clip(shape)
                    .background(c.brand.copy(alpha = 0.72f)),
            )
        } else {
            val infinite = rememberInfiniteTransition(label = "updateIndeterminate")
            val travel by infinite.animateFloat(
                initialValue = -0.35f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "updateIndeterminateTravel",
            )
            val barWidth = maxWidth * 0.35f
            val maxWidthPx = constraints.maxWidth.toFloat()
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(barWidth)
                    .offset { IntOffset((maxWidthPx * travel).roundToInt(), 0) }
                    .clip(shape)
                    .background(c.brand),
            )
        }
    }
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
        AppUpdatePhase.IDLE -> "发了新版会在这里和底部提示条通知，支持应用内一键下载安装。"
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
    val badge = updateStatusBadge(u)

    MeSectionHeader("版本与更新", "spark")
    NCard(
        modifier = Modifier.animateContentSize(
            animationSpec = if (reduced) snap() else NativeMotion.expand(),
        ),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    NText("当前版本 ${version.first}", 16, bold = true)
                    NText(
                        text = updateSectionSubtitle(u),
                        size = 13,
                        muted = u.phase != AppUpdatePhase.ERROR,
                        color = if (u.phase == AppUpdatePhase.ERROR) c.danger else null,
                    )
                }
                if (badge != null) {
                    val targetColor = updateBadgeColor(badge.second)
                    val animatedBadgeColor by animateColorAsState(
                        targetValue = targetColor,
                        animationSpec = if (reduced) snap() else NativeMotion.select(),
                        label = "updateBadgeColor",
                    )
                    NTag(badge.first, color = animatedBadgeColor)
                }
            }

            AnimatedVisibility(
                visible = u.phase == AppUpdatePhase.DOWNLOADING || u.phase == AppUpdatePhase.VERIFYING,
                enter = updateExpandEnter(reduced),
                exit = updateCollapseExit(reduced),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    UpdateProgressBar(
                        progressFraction = u.progressFraction,
                        indeterminate = u.phase == AppUpdatePhase.VERIFYING || u.progressFraction == null,
                        reduced = reduced,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NText(
                            text = if (u.phase == AppUpdatePhase.VERIFYING) {
                                "正在校验安装包完整性与签名…"
                            } else {
                                formatUpdateByteProgress(u.downloadedBytes, u.totalBytes)
                            },
                            size = 12,
                            muted = true,
                            tabularNums = true,
                        )
                        if (rel != null) {
                            NText("v${rel.versionName}", 12, muted = true, tabularNums = true)
                        }
                    }
                }
            }

            when (u.phase) {
                AppUpdatePhase.IDLE,
                AppUpdatePhase.UP_TO_DATE,
                AppUpdatePhase.CHECKING -> {
                    NButton(
                        label = if (u.phase == AppUpdatePhase.CHECKING) "检查中…" else "检查更新",
                        onClick = { updater.checkForUpdate(manual = true) },
                        enabled = u.phase != AppUpdatePhase.CHECKING,
                        modifier = Modifier.fillMaxWidth(),
                        haptic = NativeButtonHaptic.Submit,
                    )
                }

                AppUpdatePhase.AVAILABLE -> {
                    if (rel != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            NButton(
                                label = "一键更新 ${rel.versionName}",
                                onClick = { updater.startDownloadAndInstall(rel) },
                                primary = true,
                                modifier = Modifier.fillMaxWidth(),
                                haptic = NativeButtonHaptic.Submit,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                NButton(
                                    label = "重新检查",
                                    onClick = { updater.checkForUpdate(manual = true) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Utility,
                                )
                                NButton(
                                    label = "浏览器下载",
                                    onClick = { nativeOpenLink(context, rel.downloadUrl) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Navigation,
                                )
                            }
                        }
                    }
                }

                AppUpdatePhase.DOWNLOADING -> {
                    NButton(
                        label = "取消下载",
                        onClick = { updater.cancelDownload() },
                        modifier = Modifier.fillMaxWidth(),
                        haptic = NativeButtonHaptic.Utility,
                    )
                }

                AppUpdatePhase.VERIFYING -> {
                    NButton(
                        label = "正在校验安装包…",
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                AppUpdatePhase.NEED_INSTALL_PERMISSION -> {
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
                        if (rel != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                NButton(
                                    label = "我已开启，立即安装",
                                    onClick = { triggerManualInstall(context, updater) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Submit,
                                )
                                NButton(
                                    label = "浏览器下载",
                                    onClick = { nativeOpenLink(context, rel.downloadUrl) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Navigation,
                                )
                            }
                        }
                    }
                }

                AppUpdatePhase.READY_TO_INSTALL -> {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        NButton(
                            label = if (rel != null) "立即安装 ${rel.versionName}" else "立即安装",
                            onClick = { triggerManualInstall(context, updater) },
                            primary = true,
                            modifier = Modifier.fillMaxWidth(),
                            haptic = NativeButtonHaptic.Submit,
                        )
                        if (rel != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                NButton(
                                    label = "重新检查",
                                    onClick = { updater.checkForUpdate(manual = true) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Utility,
                                )
                                NButton(
                                    label = "浏览器下载",
                                    onClick = { nativeOpenLink(context, rel.downloadUrl) },
                                    modifier = Modifier.weight(1f),
                                    haptic = NativeButtonHaptic.Navigation,
                                )
                            }
                        }
                    }
                }

                AppUpdatePhase.ERROR -> {
                    if (rel != null) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            NButton(
                                label = "重试更新",
                                onClick = { updater.startDownloadAndInstall(rel) },
                                primary = true,
                                modifier = Modifier.weight(1f),
                                haptic = NativeButtonHaptic.Submit,
                            )
                            NButton(
                                label = "浏览器下载",
                                onClick = { nativeOpenLink(context, rel.downloadUrl) },
                                modifier = Modifier.weight(1f),
                                haptic = NativeButtonHaptic.Navigation,
                            )
                        }
                    } else {
                        NButton(
                            label = "重新检查",
                            onClick = { updater.checkForUpdate(manual = true) },
                            modifier = Modifier.fillMaxWidth(),
                            haptic = NativeButtonHaptic.Submit,
                        )
                    }
                }
            }

            if (rel != null && rel.notes.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    NDivider()
                    rel.notes.forEach { note ->
                        NText("· $note", 13, muted = true)
                    }
                }
            }
        }
    }
}

@Composable
fun NativeUpdatePrompt(store: NativeStore, backdrop: Backdrop, modifier: Modifier = Modifier) {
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
    val visible = shown != null && u.promptVisible

    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxWidth(),
        enter = if (reduced) EnterTransition.None else slideInVertically(NativeMotion.sheet()) { it / 2 } + NativeMotion.fadeIn(180),
        exit = if (reduced) ExitTransition.None else slideOutVertically(NativeMotion.exit(150)) { it / 2 } + NativeMotion.fadeOut(130),
    ) {
        val active = shown ?: return@AnimatedVisibility
        CompositionLocalProvider(LocalNativeBackdrop provides backdrop) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                NativeStyledDialogSurface(
                    backdrop = backdrop,
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .animateContentSize(animationSpec = if (reduced) snap() else NativeMotion.expand()),
                    shape = RoundedRectangle(18.dp),
                ) {
                    Column(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            NText(
                                text = when (u.phase) {
                                    AppUpdatePhase.DOWNLOADING -> "正在下载 v${active.versionName}"
                                    AppUpdatePhase.VERIFYING -> "正在校验 v${active.versionName} 安装包"
                                    AppUpdatePhase.NEED_INSTALL_PERMISSION -> "需要开启应用内安装权限"
                                    AppUpdatePhase.READY_TO_INSTALL -> "v${active.versionName} 安装包已就绪"
                                    AppUpdatePhase.ERROR -> "v${active.versionName} 更新未完成"
                                    else -> "新版本 ${active.versionName} 可以更新${if (active.mandatory) "（必须更新）" else ""}"
                                },
                                size = 15,
                                bold = true,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            when (u.phase) {
                                AppUpdatePhase.DOWNLOADING -> {
                                    UpdateProgressBar(
                                        progressFraction = u.progressFraction,
                                        indeterminate = u.progressFraction == null,
                                        reduced = reduced,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                    NText(
                                        text = formatUpdateByteProgress(u.downloadedBytes, u.totalBytes),
                                        size = 12,
                                        muted = true,
                                        tabularNums = true,
                                    )
                                }

                                AppUpdatePhase.VERIFYING -> {
                                    UpdateProgressBar(
                                        progressFraction = null,
                                        indeterminate = true,
                                        reduced = reduced,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                    NText("正在校验安装包签名与完整性…", 12, muted = true)
                                }

                                AppUpdatePhase.NEED_INSTALL_PERMISSION -> {
                                    NText("开启「安装未知应用」权限后返回，将自动继续安装。", 12, muted = true)
                                }

                                AppUpdatePhase.READY_TO_INSTALL -> {
                                    NText("安装包已通过本机校验，点击即可安装。", 12, muted = true)
                                }

                                AppUpdatePhase.ERROR -> {
                                    NText(u.errorMessage ?: "下载失败，可重试或改用浏览器下载。", 12, color = c.danger)
                                }

                                else -> {
                                    active.notes.take(3).forEach { note ->
                                        NText("· $note", 12, muted = true)
                                    }
                                }
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            when (u.phase) {
                                AppUpdatePhase.DOWNLOADING -> {
                                    NButton(
                                        label = "取消下载",
                                        onClick = { updater.cancelDownload() },
                                        modifier = Modifier.fillMaxWidth(),
                                        haptic = NativeButtonHaptic.Utility,
                                    )
                                }

                                AppUpdatePhase.VERIFYING -> {
                                    NButton(
                                        label = "校验中…",
                                        onClick = {},
                                        enabled = false,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                AppUpdatePhase.NEED_INSTALL_PERMISSION -> {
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

                                AppUpdatePhase.READY_TO_INSTALL -> {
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

                                AppUpdatePhase.ERROR -> {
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

                                else -> {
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

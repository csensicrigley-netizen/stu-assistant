package com.stuassistant.app.nativeapp

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassDarkTheme
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.glass.liquidGlassThemeProgress
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val UPDATE_POLL_INTERVAL_MS = 300_000L
private const val VERIFIED_BEAT_DURATION_MS = 320L
private const val VERIFIED_INSTALL_DELAY_MS = 340L

private val ProgressSheenEasing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
private val ProgressCometEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

private enum class UpdateCapsulePhase {
    CONNECTING,
    DOWNLOADING,
    VERIFYING,
    VERIFIED,
}

private enum class MorphActionSlot {
    CHECK,
    AVAILABLE,
    CAPSULE,
    READY,
    ERROR_RETRY,
}

private fun resolveCapsulePhase(state: AppUpdateState, showVerifiedBeat: Boolean): UpdateCapsulePhase = when {
    showVerifiedBeat -> UpdateCapsulePhase.VERIFIED
    state.phase == AppUpdatePhase.VERIFYING -> UpdateCapsulePhase.VERIFYING
    state.downloadedBytes <= 0L -> UpdateCapsulePhase.CONNECTING
    else -> UpdateCapsulePhase.DOWNLOADING
}

@Composable
private fun updateExpandEnter(reduced: Boolean): EnterTransition =
    if (reduced) EnterTransition.None else expandVertically(NativeMotion.expand()) + NativeMotion.fadeIn(160)

@Composable
private fun updateCollapseExit(reduced: Boolean): ExitTransition =
    if (reduced) ExitTransition.None else shrinkVertically(NativeMotion.collapse()) + NativeMotion.fadeOut(120)

private fun updateStatusBadge(state: AppUpdateState): Pair<String, Int>? = when (state.phase) {
    AppUpdatePhase.UP_TO_DATE -> "已是最新" to 1
    AppUpdatePhase.AVAILABLE,
    AppUpdatePhase.DOWNLOADING,
    AppUpdatePhase.VERIFYING -> state.release?.let { "新版 ${it.versionName}" to 2 }
    AppUpdatePhase.READY_TO_INSTALL -> "待安装" to 1
    AppUpdatePhase.IDLE,
    AppUpdatePhase.CHECKING,
    AppUpdatePhase.ERROR -> null
}

@Composable
private fun updateBadgeColor(tone: Int): Color {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    return when (tone) {
        1 -> tones.leaf
        2 -> c.brand
        else -> c.muted
    }
}

internal fun updateSectionErrorText(state: AppUpdateState): String? = when (state.phase) {
    AppUpdatePhase.ERROR -> state.errorMessage ?: "更新失败"
    AppUpdatePhase.READY_TO_INSTALL,
    AppUpdatePhase.AVAILABLE,
    AppUpdatePhase.IDLE -> state.errorMessage
    else -> null
}

internal fun launchInstallOrPermission(context: Context, updater: NativeAppUpdater, file: File) {
    if (updater.canRequestPackageInstalls()) {
        if (!launchApkInstaller(context, file)) {
            updater.reportInstallerLaunchFailed()
        }
    } else {
        updater.markAwaitingInstallPermission()
        if (!openUnknownSourcesSettings(context)) {
            updater.clearAwaitingInstallPermission()
            if (!launchApkInstaller(context, file)) {
                updater.reportInstallerLaunchFailed()
            }
        }
    }
}

private fun triggerManualInstall(context: Context, updater: NativeAppUpdater) {
    val file = updater.requestInstallNow() ?: return
    launchInstallOrPermission(context, updater, file)
}

@Composable
private fun CompactGlassCircleButton(
    contentDescriptionText: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val style = LocalNativeStyle.current
    val progress = liquidGlassThemeProgress()
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val pressScale = rememberPressScale(pressed, NativeMotion.PressIcon, enabled = enabled)
    val commitRelease = NativePressFeedback(source, enabled = enabled, haptic = NativeButtonHaptic.Utility)
    val surfaceColor = c.surface.copy(alpha = 0.52f - 0.10f * progress)
    val baseModifier = modifier
        .size(44.dp)
        .nativeScale(pressScale)
    val styledModifier = if (isModernStyle(style)) {
        baseModifier
            .clip(Capsule())
            .background(c.surface, Capsule())
            .border(0.75.dp, c.border.copy(alpha = 0.55f), Capsule())
    } else {
        baseModifier.drawBackdrop(
            backdrop = LocalNativeBackdrop.current,
            shape = { Capsule() },
            effects = {
                vibrancy()
                blur(2.dp.toPx())
                lens(10.dp.toPx(), 20.dp.toPx())
            },
            onDrawSurface = { drawRect(surfaceColor) },
        )
    }
    Box(
        modifier = styledModifier
            .clickable(
                enabled = enabled,
                interactionSource = source,
                indication = null,
                role = Role.Button,
                onClick = {
                    commitRelease()
                    onClick()
                },
            )
            .semantics { contentDescription = contentDescriptionText },
        contentAlignment = Alignment.Center,
    ) {
        NativeIcon("close", c.ink.copy(alpha = 0.78f), size = 16.dp, strokeWidth = 2.1f)
    }
}

@Composable
private fun RollingPercentOdometer(
    percent: Int,
    color: Color,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val clamped = percent.coerceIn(0, 100)
    val label = "$clamped%"
    val style = remember(color) {
        nativeTextStyle(
            color = color,
            sizeSp = 16f,
            lineHeightSp = 20f,
            weight = FontWeight.Bold,
            align = TextAlign.End,
            tabularNums = true,
        )
    }
    if (reduced) {
        BasicText(
            text = label,
            modifier = modifier,
            style = style,
            maxLines = 1,
            softWrap = false,
        )
        return
    }
    val hundreds: Char? = if (clamped >= 100) '1' else null
    val tens: Char? = if (clamped >= 10) ('0' + ((clamped / 10) % 10)) else null
    val ones: Char = '0' + (clamped % 10)
    Row(
        modifier = modifier
            .clipToBounds()
            .clearAndSetSemantics { text = AnnotatedString(label) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hundreds != null) {
            key("hundreds") { OdometerDigitSlot(digit = hundreds, style = style) }
        }
        if (tens != null) {
            key("tens") { OdometerDigitSlot(digit = tens, style = style) }
        }
        key("ones") { OdometerDigitSlot(digit = ones, style = style) }
        BasicText(
            text = "%",
            style = style,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun OdometerDigitSlot(
    digit: Char,
    style: TextStyle,
) {
    var current by remember { mutableStateOf(digit) }
    var outgoing by remember { mutableStateOf<Char?>(null) }
    var lastTickMs by remember { mutableLongStateOf(0L) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(digit) {
        if (digit == current) return@LaunchedEffect
        val now = SystemClock.uptimeMillis()
        val fast = lastTickMs != 0L && (now - lastTickMs) < 160L
        lastTickMs = now
        outgoing = current
        current = digit
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = if (fast) {
                tween(durationMillis = 120, easing = FastOutSlowInEasing)
            } else {
                spring(dampingRatio = 0.88f, stiffness = 520f, visibilityThreshold = 0.005f)
            },
        )
        outgoing = null
    }
    Box(
        modifier = Modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        outgoing?.let { old ->
            BasicText(
                text = old.toString(),
                modifier = Modifier.graphicsLayer {
                    val p = progress.value.coerceIn(0f, 1f)
                    translationY = -size.height * 0.85f * p
                    alpha = 1f - p
                },
                style = style,
                maxLines = 1,
                softWrap = false,
            )
        }
        BasicText(
            text = current.toString(),
            modifier = Modifier.graphicsLayer {
                val p = progress.value.coerceIn(0f, 1f)
                translationY = size.height * 0.85f * (1f - p)
                alpha = p
            },
            style = style,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun LiquidProgressCapsule(
    visualPhase: UpdateCapsulePhase,
    progressFraction: Float?,
    downloadedBytes: Long,
    totalBytes: Long,
    bytesPerSecond: Long,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val dark = LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()
    val modern = isModernStyle(LocalNativeStyle.current)

    val targetFraction = when (visualPhase) {
        UpdateCapsulePhase.CONNECTING -> 0f
        UpdateCapsulePhase.DOWNLOADING -> (progressFraction ?: 0f).coerceIn(0f, 1f)
        UpdateCapsulePhase.VERIFYING,
        UpdateCapsulePhase.VERIFIED -> 1f
    }
    val fillFractionState: State<Float> = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = if (reduced) {
            snap()
        } else {
            spring(
                dampingRatio = 1.0f,
                stiffness = 220f,
                visibilityThreshold = 0.0005f,
            )
        },
        label = "liquidCapsuleFill",
    )
    val verifiedTintState: State<Float> = animateFloatAsState(
        targetValue = if (visualPhase == UpdateCapsulePhase.VERIFIED) 1f else 0f,
        animationSpec = if (reduced) snap() else tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "liquidCapsuleVerifiedTint",
    )
    val checkDrawAnim = remember { Animatable(0f) }
    val checkPopScale = remember { Animatable(1f) }
    LaunchedEffect(visualPhase, reduced) {
        if (visualPhase == UpdateCapsulePhase.VERIFIED) {
            if (reduced) {
                checkDrawAnim.snapTo(1f)
                checkPopScale.snapTo(1f)
            } else {
                checkDrawAnim.snapTo(0f)
                checkPopScale.snapTo(0.82f)
                launch { checkPopScale.animateTo(1f, NativeMotion.pop(0.001f)) }
                checkDrawAnim.animateTo(1f, tween(durationMillis = 220, easing = FastOutSlowInEasing))
            }
        } else {
            checkDrawAnim.snapTo(0f)
            checkPopScale.snapTo(1f)
        }
    }

    // Strictly 0 rememberInfiniteTransition calls when reduced == true or in VERIFIED beat.
    val isIndeterminateDownload = visualPhase == UpdateCapsulePhase.DOWNLOADING && progressFraction == null
    val needsInfinite = !reduced && (
        visualPhase == UpdateCapsulePhase.CONNECTING ||
            visualPhase == UpdateCapsulePhase.DOWNLOADING ||
            visualPhase == UpdateCapsulePhase.VERIFYING
        )
    val cometState: State<Float>?
    val sheenState: State<Float>?
    val bloomPulseState: State<Float>?
    val scanState: State<Float>?
    if (needsInfinite) {
        val infinite = rememberInfiniteTransition(label = "liquidCapsuleLoop")
        cometState = if (visualPhase == UpdateCapsulePhase.CONNECTING || isIndeterminateDownload) {
            infinite.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1350, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "capsuleConnectingComet",
            )
        } else {
            null
        }
        sheenState = if (visualPhase == UpdateCapsulePhase.DOWNLOADING && !isIndeterminateDownload) {
            infinite.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1800, easing = ProgressSheenEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "capsuleDownloadSheen",
            )
        } else {
            null
        }
        bloomPulseState = if (visualPhase == UpdateCapsulePhase.DOWNLOADING && !isIndeterminateDownload) {
            infinite.animateFloat(
                initialValue = 0.36f,
                targetValue = 0.50f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = ProgressSheenEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "capsuleBloomPulse",
            )
        } else {
            null
        }
        scanState = if (visualPhase == UpdateCapsulePhase.VERIFYING) {
            infinite.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1050, easing = ProgressCometEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "capsuleVerifyScan",
            )
        } else {
            null
        }
    } else {
        cometState = null
        sheenState = null
        bloomPulseState = null
        scanState = null
    }

    val troughColor = if (modern) {
        lerp(c.surface, c.brand, if (dark) 0.10f else 0.05f)
    } else {
        lerp(c.surface, c.brand, if (dark) 0.14f else 0.08f).copy(alpha = if (dark) 0.54f else 0.64f)
    }
    val surfaceModifier = if (modern) {
        modifier
            .height(50.dp)
            .clip(Capsule())
            .background(troughColor, Capsule())
    } else {
        modifier
            .height(50.dp)
            .drawBackdrop(
                backdrop = LocalNativeBackdrop.current,
                shape = { Capsule() },
                effects = {
                    vibrancy()
                    blur(4.dp.toPx())
                    lens(10.dp.toPx(), 22.dp.toPx())
                },
                onDrawSurface = { drawRect(troughColor) },
            )
    }

    val metaText = remember(downloadedBytes, totalBytes, bytesPerSecond) {
        formatUpdateTransferMeta(downloadedBytes, totalBytes, bytesPerSecond)
    }
    val percent = remember(progressFraction) {
        progressFraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
    }

    Box(
        modifier = surfaceModifier
            .drawWithCache {
                val w = size.width
                val h = size.height
                val radius = h / 2f
                val corner = CornerRadius(radius, radius)
                val capsulePath = Path().apply {
                    if (w > 0f && h > 0f) {
                        addRoundRect(RoundRect(0f, 0f, w, h, corner))
                    }
                }
                val checkSrc = NativeIcons.path("check")
                val checkMeasure = PathMeasure().apply { setPath(checkSrc, false) }
                val checkTotalLen = checkMeasure.length
                val checkDst = Path()
                val checkStroke = Stroke(width = 2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val checkIconPx = 22.dp.toPx()

                val rimWidth = if (modern) 0.75.dp.toPx() else 1.dp.toPx()
                val rimBrush = if (modern) {
                    Brush.linearGradient(
                        colors = listOf(
                            c.brand.copy(alpha = if (dark) 0.36f else 0.24f),
                            c.border.copy(alpha = if (dark) 0.72f else 0.60f),
                        ),
                        start = Offset.Zero,
                        end = Offset(w, h),
                    )
                } else {
                    Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = if (dark) 0.26f else 0.72f),
                            c.brand.copy(alpha = if (dark) 0.30f else 0.22f),
                            Color.White.copy(alpha = if (dark) 0.14f else 0.45f),
                        ),
                        start = Offset.Zero,
                        end = Offset(w, h),
                    )
                }
                val bevelBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (dark) 0.20f else 0.24f),
                        Color.Transparent,
                    ),
                    startY = 0f,
                    endY = (h * 0.45f).coerceAtLeast(1f),
                )
                val bottomBounceBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = 0.16f),
                    ),
                    startY = h * 0.78f,
                    endY = h.coerceAtLeast(1f),
                )
                val connectingBrush = Brush.horizontalGradient(
                    colors = listOf(
                        c.brand.copy(alpha = 0.12f),
                        c.brand.copy(alpha = 0.34f),
                        c.brand.copy(alpha = 0.12f),
                    ),
                )
                val meniscusWidth = 1.5.dp.toPx()
                val meniscusBrush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.08f),
                        Color.White.copy(alpha = 0.70f),
                        Color.White.copy(alpha = 0.08f),
                    ),
                    startY = 0f,
                    endY = h.coerceAtLeast(1f),
                )
                val skewX = h * 0.364f // tan(20 deg)

                onDrawBehind {
                    if (w <= 0f || h <= 0f) return@onDrawBehind

                    if (visualPhase == UpdateCapsulePhase.CONNECTING || isIndeterminateDownload) {
                        clipPath(capsulePath) {
                            if (reduced || cometState == null) {
                                val pillW = (w * 0.36f).coerceIn(h, w)
                                drawRoundRect(
                                    color = c.brand.copy(alpha = 0.22f),
                                    topLeft = Offset.Zero,
                                    size = Size(pillW, h),
                                    cornerRadius = corner,
                                )
                            } else {
                                val t = cometState.value.coerceIn(0f, 1f)
                                val head = ProgressCometEasing.transform(t)
                                val tailT = ((t - 0.28f) / 0.72f).coerceIn(0f, 1f)
                                val tail = ProgressCometEasing.transform(tailT)
                                val startX = (tail * w).coerceIn(0f, w)
                                val endX = (head * w).coerceIn(startX, w)
                                val pillW = endX - startX
                                if (pillW > 1f) {
                                    drawRoundRect(
                                        brush = connectingBrush,
                                        topLeft = Offset(startX, 0f),
                                        size = Size(pillW, h),
                                        cornerRadius = corner,
                                    )
                                }
                            }
                        }
                    } else {
                        val frac = fillFractionState.value.coerceIn(0f, 1f)
                        val fillW = (w * frac).coerceIn(0f, w)
                        val tintT = verifiedTintState.value.coerceIn(0f, 1f)
                        val baseColor = if (tintT > 0.001f) lerp(c.brand, tones.leaf, tintT) else c.brand
                        val tailColor = lerp(baseColor, Color.Black, 0.12f)
                        val leadColor = lerp(baseColor, Color.White, 0.22f)

                        if (fillW > 0.5f) {
                            clipPath(capsulePath) {
                                val fillBrush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0.0f to tailColor,
                                        0.72f to baseColor,
                                        1.0f to leadColor,
                                    ),
                                    startX = 0f,
                                    endX = fillW.coerceAtLeast(1f),
                                )
                                drawRect(
                                    brush = fillBrush,
                                    topLeft = Offset.Zero,
                                    size = Size(fillW, h),
                                )
                                // Top cylindrical glass bevel + bottom internal bounce rim.
                                drawRect(
                                    brush = bevelBrush,
                                    topLeft = Offset.Zero,
                                    size = Size(fillW, h * 0.45f),
                                )
                                drawRect(
                                    brush = bottomBounceBrush,
                                    topLeft = Offset(0f, h * 0.78f),
                                    size = Size(fillW, h * 0.22f),
                                )

                                if (visualPhase == UpdateCapsulePhase.DOWNLOADING) {
                                    // Soft breathing radial luminous leading-edge bloom + 1.5dp meniscus highlight.
                                    if (frac in 0.03f..0.985f) {
                                        val bloomAlpha = if (reduced) 0.28f else (bloomPulseState?.value ?: 0.42f)
                                        val bloomRadius = (h * 0.85f).coerceAtLeast(1f)
                                        val bloomBrush = Brush.radialGradient(
                                            colors = listOf(
                                                Color.White.copy(alpha = bloomAlpha),
                                                leadColor.copy(alpha = bloomAlpha * 0.60f),
                                                Color.Transparent,
                                            ),
                                            center = Offset(fillW, h * 0.5f),
                                            radius = bloomRadius,
                                        )
                                        drawCircle(
                                            brush = bloomBrush,
                                            radius = bloomRadius,
                                            center = Offset(fillW, h * 0.5f),
                                        )
                                        drawRect(
                                            brush = meniscusBrush,
                                            topLeft = Offset((fillW - meniscusWidth * 0.5f).coerceAtLeast(0f), 0f),
                                            size = Size(meniscusWidth, h),
                                        )
                                    }

                                    // 20-degree diagonal glass specular sheen clipped to filled region.
                                    if (fillW > h * 0.6f) {
                                        val bandW = (w * 0.26f).coerceAtLeast(h * 1.2f)
                                        clipRect(left = 0f, top = 0f, right = fillW, bottom = h) {
                                            if (!reduced && sheenState != null) {
                                                val x = -bandW + (fillW + bandW * 2f) * sheenState.value
                                                val sheenBrush = Brush.linearGradient(
                                                    colors = listOf(
                                                        Color.Transparent,
                                                        Color.White.copy(alpha = 0.24f),
                                                        Color.Transparent,
                                                    ),
                                                    start = Offset(x - bandW * 0.5f, 0f),
                                                    end = Offset(x + bandW * 0.5f + skewX, h),
                                                )
                                                drawRect(
                                                    brush = sheenBrush,
                                                    topLeft = Offset.Zero,
                                                    size = Size(fillW, h),
                                                )
                                            } else if (reduced) {
                                                val x = fillW * 0.52f
                                                val staticSheen = Brush.linearGradient(
                                                    colors = listOf(
                                                        Color.Transparent,
                                                        Color.White.copy(alpha = 0.14f),
                                                        Color.Transparent,
                                                    ),
                                                    start = Offset(x - bandW * 0.5f, 0f),
                                                    end = Offset(x + bandW * 0.5f + skewX, h),
                                                )
                                                drawRect(
                                                    brush = staticSheen,
                                                    topLeft = Offset.Zero,
                                                    size = Size(fillW, h),
                                                )
                                            }
                                        }
                                    }
                                } else if (visualPhase == UpdateCapsulePhase.VERIFYING && !reduced && scanState != null) {
                                    // Dual-layer 20-degree crystalline scan shimmer across 100%-held capsule.
                                    val haloW = (w * 0.42f).coerceAtLeast(h * 1.8f)
                                    val coreW = (w * 0.18f).coerceAtLeast(h * 0.7f)
                                    val center = -haloW + (w + haloW * 2f) * scanState.value
                                    val haloBrush = Brush.linearGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            Color.White.copy(alpha = 0.16f),
                                            Color.Transparent,
                                        ),
                                        start = Offset(center - haloW * 0.5f, 0f),
                                        end = Offset(center + haloW * 0.5f + skewX, h),
                                    )
                                    val coreBrush = Brush.linearGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            Color.White.copy(alpha = 0.44f),
                                            Color.Transparent,
                                        ),
                                        start = Offset(center - coreW * 0.5f, 0f),
                                        end = Offset(center + coreW * 0.5f + skewX, h),
                                    )
                                    drawRect(brush = haloBrush, topLeft = Offset.Zero, size = size)
                                    drawRect(brush = coreBrush, topLeft = Offset.Zero, size = size)
                                } else if (visualPhase == UpdateCapsulePhase.VERIFIED) {
                                    val seg = checkDrawAnim.value.coerceIn(0f, 1f)
                                    val pop = checkPopScale.value
                                    if (seg > 0.01f && checkTotalLen > 0f) {
                                        checkDst.reset()
                                        checkMeasure.getSegment(0f, checkTotalLen * seg, checkDst, true)
                                        val iconScale = (checkIconPx / 24f) * pop
                                        val left = (w - 24f * iconScale) * 0.5f
                                        val top = (h - 24f * iconScale) * 0.5f
                                        withTransform({
                                            translate(left = left, top = top)
                                            scale(scaleX = iconScale, scaleY = iconScale, pivot = Offset.Zero)
                                        }) {
                                            drawPath(
                                                path = checkDst,
                                                color = c.onBrand,
                                                style = checkStroke,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Hairline diagonal specular rim.
                    drawRoundRect(
                        brush = rimBrush,
                        topLeft = Offset(rimWidth * 0.5f, rimWidth * 0.5f),
                        size = Size(w - rimWidth, h - rimWidth),
                        cornerRadius = CornerRadius(radius - rimWidth * 0.5f, radius - rimWidth * 0.5f),
                        style = Stroke(width = rimWidth),
                    )
                }
            }
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (visualPhase == UpdateCapsulePhase.VERIFIED) {
                    contentDescription = "校验完成"
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when (visualPhase) {
            UpdateCapsulePhase.CONNECTING -> {
                BasicText(
                    text = "正在连接…",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    style = nativeTextStyle(
                        color = c.ink,
                        sizeSp = 14f,
                        lineHeightSp = 18f,
                        weight = FontWeight.SemiBold,
                        align = TextAlign.Center,
                    ),
                )
            }

            UpdateCapsulePhase.DOWNLOADING -> {
                // Uncovered ink layer (clipped to right of liquid front at draw time, 0 recomposition).
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            val splitX = size.width * fillFractionState.value.coerceIn(0f, 1f)
                            if (splitX < size.width) {
                                clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
                                    this@drawWithContent.drawContent()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    DownloadCapsuleLabels(
                        metaText = metaText,
                        percent = percent,
                        metaColor = c.ink.copy(alpha = 0.80f),
                        percentColor = c.ink,
                        reduced = reduced,
                    )
                }
                // Covered onBrand layer (clipped to left of liquid front at draw time, hidden from semantics).
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clearAndSetSemantics {}
                        .drawWithContent {
                            val splitX = size.width * fillFractionState.value.coerceIn(0f, 1f)
                            if (splitX > 0f) {
                                clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
                                    this@drawWithContent.drawContent()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    DownloadCapsuleLabels(
                        metaText = metaText,
                        percent = percent,
                        metaColor = c.onBrand.copy(alpha = 0.92f),
                        percentColor = c.onBrand,
                        reduced = reduced,
                    )
                }
            }

            UpdateCapsulePhase.VERIFYING -> {
                BasicText(
                    text = "校验安装包…",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    style = nativeTextStyle(
                        color = c.onBrand,
                        sizeSp = 14.5f,
                        lineHeightSp = 19f,
                        weight = FontWeight.SemiBold,
                        align = TextAlign.Center,
                    ),
                )
            }

            UpdateCapsulePhase.VERIFIED -> {
                // Checkmark path is rendered progressively in onDrawBehind.
            }
        }
    }
}

@Composable
private fun DownloadCapsuleLabels(
    metaText: String,
    percent: Int?,
    metaColor: Color,
    percentColor: Color,
    reduced: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = metaText,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            style = nativeTextStyle(
                color = metaColor,
                sizeSp = 12.5f,
                lineHeightSp = 16f,
                weight = FontWeight.Medium,
                tabularNums = true,
            ),
        )
        if (percent != null) {
            RollingPercentOdometer(
                percent = percent,
                color = percentColor,
                reduced = reduced,
            )
        }
    }
}

@Composable
private fun BrowserFallbackLink(
    visible: Boolean,
    downloadUrl: String?,
    versionCode: Long = 0L,
    reduced: Boolean,
    topPadding: Dp = 8.dp,
) {
    val context = LocalContext.current
    val safeDownloadUrl = downloadUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
    var cachedUrl by remember { mutableStateOf(safeDownloadUrl) }
    var cachedCode by remember { mutableLongStateOf(versionCode) }
    if (safeDownloadUrl != null) cachedUrl = safeDownloadUrl
    if (versionCode > 0L) cachedCode = versionCode

    AnimatedVisibility(
        visible = visible && !cachedUrl.isNullOrBlank(),
        enter = updateExpandEnter(reduced),
        exit = updateCollapseExit(reduced),
    ) {
        val rawUrl = cachedUrl?.takeIf { it.startsWith("https://", ignoreCase = true) } ?: return@AnimatedVisibility
        val url = if (cachedCode > 0L && !rawUrl.contains('?')) "$rawUrl?v=$cachedCode" else rawUrl
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topPadding),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .clip(Capsule())
                    .clickable(role = Role.Button) { nativeOpenLink(context, url) }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                NText("改用浏览器下载", size = 12, muted = true, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun MorphingUpdateActionBar(
    state: AppUpdateState,
    activeRelease: AppUpdateRelease?,
    updater: NativeAppUpdater,
    showDismissButton: Boolean,
    onDismiss: (() -> Unit)?,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val feedback = LocalNativeFeedback.current
    val strength = LocalNativeStrength.current

    var prevPhase by remember(updater) { mutableStateOf(state.phase) }
    var verifiedBeat by remember(updater) { mutableStateOf(false) }
    val enteringVerifiedBeat = !reduced &&
        prevPhase == AppUpdatePhase.VERIFYING &&
        state.phase == AppUpdatePhase.READY_TO_INSTALL
    val showVerifiedBeat = verifiedBeat || enteringVerifiedBeat

    LaunchedEffect(state.phase, reduced) {
        val wasVerifying = prevPhase == AppUpdatePhase.VERIFYING
        prevPhase = state.phase
        if (wasVerifying && state.phase == AppUpdatePhase.READY_TO_INSTALL && !reduced) {
            verifiedBeat = true
            if (strength > 0) feedback?.play("confirm", strength)
            delay(VERIFIED_BEAT_DURATION_MS)
            verifiedBeat = false
        } else if (state.phase != AppUpdatePhase.READY_TO_INSTALL) {
            verifiedBeat = false
        }
    }

    val slot = when {
        showVerifiedBeat ||
            state.phase == AppUpdatePhase.DOWNLOADING ||
            state.phase == AppUpdatePhase.VERIFYING -> MorphActionSlot.CAPSULE
        state.phase == AppUpdatePhase.READY_TO_INSTALL -> MorphActionSlot.READY
        state.phase == AppUpdatePhase.AVAILABLE && activeRelease != null -> MorphActionSlot.AVAILABLE
        state.phase == AppUpdatePhase.ERROR && activeRelease != null -> MorphActionSlot.ERROR_RETRY
        else -> MorphActionSlot.CHECK
    }

    AnimatedContent(
        targetState = slot,
        transitionSpec = {
            val enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(150)
            val exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(100)
            (enter togetherWith exit).using(
                SizeTransform(clip = false) { _, _ -> snap() },
            )
        },
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp),
        label = "morphingUpdateAction",
    ) { targetSlot ->
        when (targetSlot) {
            MorphActionSlot.CHECK -> {
                val checkingNow = state.checking || state.phase == AppUpdatePhase.CHECKING
                NButton(
                    label = if (checkingNow) "检查中…" else "检查更新",
                    onClick = { updater.checkForUpdate(manual = true) },
                    enabled = !checkingNow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    haptic = NativeButtonHaptic.Submit,
                )
            }

            MorphActionSlot.AVAILABLE -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showDismissButton && onDismiss != null) {
                        NButton(
                            label = "稍后",
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Utility,
                        )
                    }
                    NButton(
                        label = "立即更新",
                        onClick = { activeRelease?.let(updater::startDownloadAndInstall) },
                        enabled = !state.checking && activeRelease != null,
                        primary = true,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        haptic = NativeButtonHaptic.Submit,
                    )
                }
            }

            MorphActionSlot.CAPSULE -> {
                val capsulePhase = resolveCapsulePhase(state, showVerifiedBeat)
                val showCancel = state.phase == AppUpdatePhase.DOWNLOADING && !showVerifiedBeat
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LiquidProgressCapsule(
                        visualPhase = capsulePhase,
                        progressFraction = state.progressFraction,
                        downloadedBytes = state.downloadedBytes,
                        totalBytes = state.totalBytes,
                        bytesPerSecond = state.bytesPerSecond,
                        reduced = reduced,
                        modifier = Modifier.weight(1f),
                    )
                    AnimatedVisibility(
                        visible = showCancel,
                        enter = if (reduced) {
                            EnterTransition.None
                        } else {
                            expandHorizontally(NativeMotion.select(), expandFrom = Alignment.End) +
                                scaleIn(NativeMotion.pop(), 0.72f) +
                                NativeMotion.fadeIn(160)
                        },
                        exit = if (reduced) {
                            ExitTransition.None
                        } else {
                            shrinkHorizontally(NativeMotion.collapse(), shrinkTowards = Alignment.End) +
                                scaleOut(NativeMotion.exit(120), 0.72f) +
                                NativeMotion.fadeOut(110)
                        },
                    ) {
                        Box(Modifier.padding(start = 10.dp)) {
                            CompactGlassCircleButton(
                                contentDescriptionText = "取消下载",
                                onClick = { updater.cancelDownload() },
                                enabled = showCancel,
                            )
                        }
                    }
                }
            }

            MorphActionSlot.READY -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showDismissButton && onDismiss != null) {
                        NButton(
                            label = "稍后",
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Utility,
                        )
                    }
                    NButton(
                        label = "立即安装",
                        onClick = { triggerManualInstall(context, updater) },
                        enabled = !state.checking,
                        primary = true,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        haptic = NativeButtonHaptic.Submit,
                    )
                }
            }

            MorphActionSlot.ERROR_RETRY -> {
                val checkingNow = state.checking || state.phase == AppUpdatePhase.CHECKING
                val retryAllowed = activeRelease != null && activeRelease.downloadUrl.isNotBlank()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showDismissButton && onDismiss != null) {
                        NButton(
                            label = "稍后",
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Utility,
                        )
                    } else {
                        NButton(
                            label = if (checkingNow) "检查中…" else "重新检查",
                            onClick = { updater.checkForUpdate(manual = true) },
                            enabled = !checkingNow,
                            primary = !retryAllowed,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Utility,
                        )
                    }
                    if (retryAllowed) {
                        NButton(
                            label = "重试",
                            onClick = { updater.startDownloadAndInstall(activeRelease) },
                            enabled = !checkingNow,
                            primary = true,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Submit,
                        )
                    } else if (showDismissButton) {
                        NButton(
                            label = if (checkingNow) "检查中…" else "重新检查",
                            onClick = { updater.checkForUpdate(manual = true) },
                            enabled = !checkingNow,
                            primary = true,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            haptic = NativeButtonHaptic.Submit,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun NativeUpdateSection(store: NativeStore) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val updater = store.updater
    val version = remember(updater) { updater.currentVersion() }
    val u by updater.state.collectAsState()
    val rel = u.release

    val badge = updateStatusBadge(u)
    val errorText = updateSectionErrorText(u)
    var cachedError by remember { mutableStateOf(errorText) }
    if (errorText != null) cachedError = errorText

    val currentNotes = rel?.notes.orEmpty()
    var lastNotes by remember { mutableStateOf(currentNotes) }
    if (currentNotes.isNotEmpty()) lastNotes = currentNotes
    val showNotes = currentNotes.isNotEmpty() && (
        u.phase == AppUpdatePhase.AVAILABLE ||
            u.phase == AppUpdatePhase.DOWNLOADING ||
            u.phase == AppUpdatePhase.VERIFYING ||
            u.phase == AppUpdatePhase.READY_TO_INSTALL ||
            u.phase == AppUpdatePhase.ERROR
        )

    val showBrowserLink = rel != null &&
        rel.downloadUrl.startsWith("https://", ignoreCase = true) &&
        u.showBrowserFallback

    MeSectionHeader("版本与更新", "spark")
    NCard(animateSize = true, verticalSpacing = 0.dp) {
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

        AnimatedVisibility(
            visible = errorText != null,
            enter = updateExpandEnter(reduced),
            exit = updateCollapseExit(reduced),
        ) {
            val text = errorText ?: cachedError
            if (!text.isNullOrBlank()) {
                NText(
                    text = text,
                    size = 13,
                    color = c.danger,
                    maxLines = 2,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        // Release notes sit above the 50dp morphing bar and stay mounted across AVAILABLE -> READY (0px jump on tap).
        AnimatedVisibility(
            visible = showNotes,
            enter = updateExpandEnter(reduced),
            exit = updateCollapseExit(reduced),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                lastNotes.forEach { note ->
                    NText("· $note", 13, muted = true)
                }
            }
        }

        MorphingUpdateActionBar(
            state = u,
            activeRelease = rel,
            updater = updater,
            showDismissButton = false,
            onDismiss = null,
            reduced = reduced,
            modifier = Modifier.padding(top = 12.dp),
        )

        BrowserFallbackLink(
            visible = showBrowserLink,
            downloadUrl = rel?.downloadUrl,
            versionCode = rel?.versionCode ?: 0L,
            reduced = reduced,
            topPadding = 8.dp,
        )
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
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val updater = store.updater
    val s by store.state.collectAsState()
    val u by updater.state.collectAsState()
    val foreground = LocalNativeForegroundEpoch.current
    var handledInstallSignal by remember(updater) { mutableLongStateOf(u.installSignal) }
    var sawActiveVerifying by remember(updater) { mutableStateOf(false) }

    LaunchedEffect(u.phase) {
        if (u.phase == AppUpdatePhase.VERIFYING) {
            sawActiveVerifying = true
        } else if (u.phase != AppUpdatePhase.READY_TO_INSTALL) {
            sawActiveVerifying = false
        }
    }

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
            val shouldWaitForBeat = !reduced && sawActiveVerifying
            sawActiveVerifying = false
            val apkPath = u.verifiedApkPath
            if (!apkPath.isNullOrBlank()) {
                if (shouldWaitForBeat) delay(VERIFIED_INSTALL_DELAY_MS)
                launchInstallOrPermission(context, updater, File(apkPath))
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
        val promptBadge: Pair<String, Color>? = when {
            active.mandatory -> "必须更新" to c.danger
            u.phase == AppUpdatePhase.READY_TO_INSTALL -> "待安装" to tones.leaf
            else -> null
        }
        val promptErrorText = updateSectionErrorText(u)
        var cachedPromptError by remember { mutableStateOf(promptErrorText) }
        if (promptErrorText != null) cachedPromptError = promptErrorText

        val promptNotes = remember(active.notes) { active.notes.take(3) }
        val showPromptNotes = promptNotes.isNotEmpty() && promptErrorText == null
        val showBrowserLink = active.downloadUrl.startsWith("https://", ignoreCase = true) &&
            u.showBrowserFallback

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
                            .animateContentSize(
                                animationSpec = if (reduced) snap() else NativeMotion.expand(),
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 24.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) {
                                NText(
                                    text = "新版本 ${active.versionName}",
                                    size = 15,
                                    bold = true,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            AnimatedContent(
                                targetState = promptBadge,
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
                                label = "updatePromptBadge",
                            ) { badge ->
                                if (badge != null) {
                                    NTag(badge.first, color = badge.second)
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = promptErrorText != null,
                            enter = updateExpandEnter(reduced),
                            exit = updateCollapseExit(reduced),
                        ) {
                            val err = promptErrorText ?: cachedPromptError
                            if (!err.isNullOrBlank()) {
                                NText(
                                    text = err,
                                    size = 12,
                                    color = c.danger,
                                    maxLines = 2,
                                    modifier = Modifier
                                        .padding(top = 6.dp)
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = showPromptNotes,
                            enter = updateExpandEnter(reduced),
                            exit = updateCollapseExit(reduced),
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                promptNotes.forEach { note ->
                                    NText("· $note", 12, muted = true)
                                }
                            }
                        }

                        MorphingUpdateActionBar(
                            state = u,
                            activeRelease = active,
                            updater = updater,
                            showDismissButton = !active.mandatory,
                            onDismiss = { updater.dismissPrompt() },
                            reduced = reduced,
                            modifier = Modifier.padding(top = 10.dp),
                        )

                        BrowserFallbackLink(
                            visible = showBrowserLink,
                            downloadUrl = active.downloadUrl,
                            versionCode = active.versionCode,
                            reduced = reduced,
                            topPadding = 6.dp,
                        )
                    }
                }
            }
        }
    }
}

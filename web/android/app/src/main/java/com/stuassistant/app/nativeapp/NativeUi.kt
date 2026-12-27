package com.stuassistant.app.nativeapp

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.NativeFeedbackSink
import com.stuassistant.app.R
import com.stuassistant.app.glass.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

data class NativeColors(
    val bg: Color,
    val surface: Color,
    val ink: Color,
    val muted: Color,
    val brand: Color,
    val danger: Color,
    val border: Color,
    val onBrand: Color = Color.White,
) {
    val card: Color get() = surface
    val line: Color get() = border
}

val LocalNativeColors = compositionLocalOf {
    NativeColors(
        Color(0xFFFFF0F1),
        Color(0xFFFFFCFC),
        Color(0xFF35212D),
        Color(0xFF76636D),
        Color(0xFF6756B9),
        Color(0xFFAB3A47),
        Color(0xFFE8DCE0),
    )
}
internal data class CachedTimetableDoc(val raw: JSONObject?, val doc: AcademicTimetableDoc?)
internal val LocalNativeTimetableDoc = compositionLocalOf<CachedTimetableDoc?> { null }
@Composable
internal fun rememberNormalizedTimetable(raw: JSONObject?): AcademicTimetableDoc? {
    val cached = LocalNativeTimetableDoc.current
    if (cached != null && cached.raw === raw) return cached.doc
    return remember(raw) { AcademicTimetable.normalize(raw) }
}
val LocalNativeBackdrop = staticCompositionLocalOf<Backdrop> { error("Native backdrop owner missing") }
val LocalNativeFeedback = staticCompositionLocalOf<NativeFeedbackSink?> { null }
val LocalNativeStrength = staticCompositionLocalOf { 100 }
val LocalNativeConnect = staticCompositionLocalOf<() -> Unit> { {} }
val LocalNativePalette = staticCompositionLocalOf { NATIVE_DEFAULT_PALETTE }
val LocalNativeStyle = staticCompositionLocalOf { NATIVE_DEFAULT_STYLE }
val LocalNativeForegroundEpoch = staticCompositionLocalOf { 0 }

val NativeFontFamily = FontFamily(
    Font(R.font.stu_regular, FontWeight.Normal),
    Font(R.font.stu_semibold, FontWeight.SemiBold),
    Font(R.font.stu_bold, FontWeight.Bold),
)

/**
 * Unified CJK + Latin typography builder.
 * Disables Android's uneven legacy font padding and centers glyphs within their line box so
 * Schibsted Grotesk digits/Latin letters and system CJK characters share an exact optical center.
 */
internal fun nativeTextStyle(
    color: Color,
    sizeSp: Float,
    lineHeightSp: Float = sizeSp * 1.48f,
    weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start,
    decoration: TextDecoration = TextDecoration.None,
    tabularNums: Boolean = false,
): TextStyle = TextStyle(
    color = color,
    fontSize = sizeSp.sp,
    lineHeight = lineHeightSp.sp,
    fontWeight = weight,
    fontFamily = NativeFontFamily,
    textAlign = align,
    textDecoration = decoration,
    fontFeatureSettings = if (tabularNums) "tnum" else null,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None,
    ),
)

@Composable
fun NTitle(
    text: String,
    size: Int = 28,
    lineHeight: Float = size * 1.22f,
    maxLines: Int = 2,
) {
    BasicText(
        text = text,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        style = nativeTextStyle(
            color = LocalNativeColors.current.ink,
            sizeSp = size.toFloat(),
            lineHeightSp = lineHeight,
            weight = FontWeight.Bold,
        ),
    )
}

/** Opt-in semantic feedback; visual press interactions do not imply vibration. */
@Composable
fun nHapticFeedback(kind: String): () -> Unit {
    val engine = LocalNativeFeedback.current
    val strength by rememberUpdatedState(LocalNativeStrength.current)
    val active = remember(engine, kind) { booleanArrayOf(false) }
    DisposableEffect(active) { active[0] = true; onDispose { active[0] = false } }
    return remember(engine, kind, active) { { if (active[0] && strength > 0) engine?.play(kind, strength) } }
}

@Composable
fun nSelectionFeedback(): () -> Unit = nHapticFeedback("selection")

@Composable
fun NText(
    text: String,
    size: Int = 15,
    bold: Boolean = false,
    muted: Boolean = false,
    color: Color? = null,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
    align: TextAlign = TextAlign.Start,
    tabularNums: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val resolvedColor = color ?: if (muted) c.muted else c.ink
    BasicText(
        text = text,
        modifier = modifier,
        maxLines = maxLines,
        softWrap = softWrap,
        overflow = TextOverflow.Ellipsis,
        style = nativeTextStyle(
            color = resolvedColor,
            sizeSp = size.toFloat(),
            lineHeightSp = size * if (bold) 1.38f else 1.54f,
            weight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
            align = align,
            tabularNums = tabularNums,
        ),
    )
}

@Composable
fun NTag(
    text: String,
    color: Color = LocalNativeColors.current.brand,
    filled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val bg = if (filled) color else color.copy(alpha = 0.12f)
    val fg = if (filled) Color.White else color
    Box(
        modifier = modifier
            .clip(Capsule())
            .background(bg)
            .then(
                if (!filled) Modifier.border(0.75.dp, color.copy(alpha = 0.20f), Capsule())
                else Modifier,
            )
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            style = nativeTextStyle(
                color = fg,
                sizeSp = 11.5f,
                lineHeightSp = 14f,
                weight = FontWeight.SemiBold,
                tabularNums = true,
            ),
        )
    }
}

@Composable
fun NIconBadge(
    icon: String,
    tint: Color = LocalNativeColors.current.brand,
    sizeDp: Int = 36,
    iconDp: Int = 18,
    filled: Boolean = false,
) {
    val shape = RoundedRectangle((sizeDp * 0.34f).dp)
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(shape)
            .background(if (filled) tint else tint.copy(alpha = 0.12f))
            .then(
                if (!filled) Modifier.border(0.75.dp, tint.copy(alpha = 0.18f), shape)
                else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        NativeIcon(
            name = icon,
            color = if (filled) LocalNativeColors.current.onBrand else tint,
            size = iconDp.dp,
            strokeWidth = 1.9f,
        )
    }
}

@Composable
fun NPage(
    title: String,
    eyebrow: String = "",
    actions: (@Composable RowScope.() -> Unit)? = null,
    contentKey: Any? = null,
    contentForward: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (contentKey == null) {
        NPageShell(title = title, eyebrow = eyebrow, actions = actions, scroll = rememberScrollState()) {
            content()
        }
    } else {
        NPage(
            title = title,
            eyebrow = eyebrow,
            actions = actions,
            contentKey = contentKey,
            contentForward = contentForward,
        ) { _ ->
            content()
        }
    }
}

@Composable
fun <T : Any> NPage(
    title: String,
    eyebrow: String = "",
    actions: (@Composable RowScope.() -> Unit)? = null,
    contentKey: T,
    contentForward: Boolean = true,
    content: @Composable ColumnScope.(T) -> Unit,
) {
    NPage(
        contentKey = contentKey,
        titleFor = { title },
        eyebrowFor = { eyebrow },
        actionsFor = { actions },
        contentForward = contentForward,
        content = content,
    )
}

private class SubPaneAnim(startAlpha: Float, startTxDp: Float) {
    val alpha: Animatable<Float, AnimationVector1D> = Animatable(startAlpha)
    val txDp: Animatable<Float, AnimationVector1D> = Animatable(startTxDp)
}

private data class SubPaneSlot<T : Any>(
    val key: T,
    val startAlpha: Float,
    val endAlpha: Float,
    val startTxDp: Float,
    val endTxDp: Float,
    val initialVelTxDp: Float = 0f,
    val initialVelAlpha: Float = 0f,
    val animated: Boolean,
    val isExiting: Boolean,
)

private data class SubPanePlan<T : Any>(
    val active: SubPaneSlot<T>,
    val exiting: SubPaneSlot<T>? = null,
    val exitingOnTop: Boolean = false,
    val generation: Int = 0,
) {
    val isAnimating: Boolean get() = active.animated || exiting != null
}

private class SubPaneHolder<T : Any>(initialKey: T) {
    var plan: SubPanePlan<T> = SubPanePlan(
        active = SubPaneSlot(
            key = initialKey,
            startAlpha = 1f,
            endAlpha = 1f,
            startTxDp = 0f,
            endTxDp = 0f,
            animated = false,
            isExiting = false,
        ),
    )
    var activeAnim: SubPaneAnim = SubPaneAnim(1f, 0f)
    var exitingAnim: SubPaneAnim? = null
}

private val SubPaneExitEase = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

/**
 * Full-viewport sub-page transition container where each keyed panel owns its own header
 * (title + actions) and its own independent [ScrollState].
 *
 * Uses a velocity-continuous critically-damped two-slot kernel instead of `AnimatedContent`:
 * - Reverses smoothly mid-flight (`main -> sub -> Back`) from exact live position & velocity.
 * - Settles immediately when `contentKey` changes while the outer tab is dormant/entering so
 *   cross-tab deep-links never trigger competing nested slides.
 * - Applies exact identity `graphicsLayer` (`CompositingStrategy.Auto`) at rest (0 offscreen layers).
 */
@Composable
fun <T : Any> NPage(
    contentKey: T,
    titleFor: (T) -> String,
    eyebrowFor: (T) -> String = { "" },
    actionsFor: (T) -> (@Composable RowScope.() -> Unit)? = { null },
    contentForward: Boolean = true,
    preserveScrollKeys: Set<T> = emptySet(),
    content: @Composable ColumnScope.(T) -> Unit,
) {
    val reduced = LocalLiquidGlassReducedMotion.current
    val pxPerDp = LocalDensity.current.density
    val outerActive = LocalNativePageActive.current
    val outerVisible = LocalNativePageVisible.current
    val rich = LocalNativeRichMotion.current && !reduced
    val preservedScrolls = remember {
        object : LinkedHashMap<T, ScrollState>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<T, ScrollState>?): Boolean = size > 8
        }
    }
    val holder = remember { SubPaneHolder(contentKey) }
    var settleTick by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE")
    val observedSettle = settleTick

    val prevPlan = holder.plan
    val nextPlan: SubPanePlan<T> = Snapshot.withoutReadObservation {
        if (prevPlan.active.key == contentKey) {
            if (reduced && prevPlan.isAnimating) {
                SubPanePlan(
                    active = SubPaneSlot(contentKey, 1f, 1f, 0f, 0f, animated = false, isExiting = false),
                    exiting = null,
                    exitingOnTop = false,
                    generation = prevPlan.generation + 1,
                )
            } else {
                prevPlan
            }
        } else if (reduced || !outerVisible) {
            SubPanePlan(
                active = SubPaneSlot(contentKey, 1f, 1f, 0f, 0f, animated = false, isExiting = false),
                exiting = null,
                exitingOnTop = false,
                generation = prevPlan.generation + 1,
            )
        } else {
            val actAlpha = if (prevPlan.active.animated) holder.activeAnim.alpha.value.coerceIn(0f, 1f) else 1f
            val actTx = if (prevPlan.active.animated) holder.activeAnim.txDp.value else 0f
            val actVelTx = if (prevPlan.active.animated) holder.activeAnim.txDp.velocity else 0f
            val actVelAlpha = if (prevPlan.active.animated) holder.activeAnim.alpha.velocity else 0f

            val prevEx = prevPlan.exiting
            val prevExAnim = holder.exitingAnim
            val exAlpha = if (prevEx != null && prevExAnim != null) prevExAnim.alpha.value.coerceIn(0f, 1f) else 0f
            val exTx = if (prevEx != null && prevExAnim != null) prevExAnim.txDp.value else 0f
            val exVelTx = if (prevEx != null && prevExAnim != null) prevExAnim.txDp.velocity else 0f
            val exVelAlpha = if (prevEx != null && prevExAnim != null) prevExAnim.alpha.velocity else 0f

            val exitEndTx = if (contentForward) -12f else 24f
            val exitOnTop = !contentForward
            val gen = prevPlan.generation + 1

            if (prevEx != null && prevEx.key == contentKey && prevExAnim != null) {
                val demoted = if (actAlpha > 0.005f) {
                    SubPaneSlot(
                        key = prevPlan.active.key,
                        startAlpha = actAlpha,
                        endAlpha = 0f,
                        startTxDp = actTx,
                        endTxDp = exitEndTx,
                        initialVelTxDp = actVelTx,
                        initialVelAlpha = actVelAlpha,
                        animated = true,
                        isExiting = true,
                    )
                } else null
                SubPanePlan(
                    active = SubPaneSlot(
                        key = contentKey,
                        startAlpha = exAlpha,
                        endAlpha = 1f,
                        startTxDp = exTx,
                        endTxDp = 0f,
                        initialVelTxDp = exVelTx,
                        initialVelAlpha = exVelAlpha,
                        animated = true,
                        isExiting = false,
                    ),
                    exiting = demoted,
                    exitingOnTop = exitOnTop,
                    generation = gen,
                )
            } else {
                val retainedEx = when {
                    prevEx != null && exAlpha > actAlpha && exAlpha > 0.005f ->
                        SubPaneSlot(
                            key = prevEx.key,
                            startAlpha = exAlpha,
                            endAlpha = 0f,
                            startTxDp = exTx,
                            endTxDp = exitEndTx,
                            initialVelTxDp = exVelTx,
                            animated = true,
                            isExiting = true,
                        )
                    actAlpha > 0.005f ->
                        SubPaneSlot(
                            key = prevPlan.active.key,
                            startAlpha = actAlpha,
                            endAlpha = 0f,
                            startTxDp = actTx,
                            endTxDp = exitEndTx,
                            initialVelTxDp = actVelTx,
                            animated = true,
                            isExiting = true,
                        )
                    else -> null
                }
                val enterStartTx = if (contentForward) 24f else -12f
                val enterStartAlpha = if (contentForward) 0f else 0.50f
                SubPanePlan(
                    active = SubPaneSlot(
                        key = contentKey,
                        startAlpha = enterStartAlpha,
                        endAlpha = 1f,
                        startTxDp = enterStartTx,
                        endTxDp = 0f,
                        animated = true,
                        isExiting = false,
                    ),
                    exiting = retainedEx,
                    exitingOnTop = exitOnTop,
                    generation = gen,
                )
            }
        }
    }

    val nextActiveAnim: SubPaneAnim
    val nextExitingAnim: SubPaneAnim?
    if (nextPlan.generation != prevPlan.generation) {
        nextActiveAnim = if (nextPlan.active.animated) {
            SubPaneAnim(nextPlan.active.startAlpha, nextPlan.active.startTxDp)
        } else {
            SubPaneAnim(1f, 0f)
        }
        nextExitingAnim = nextPlan.exiting?.let { SubPaneAnim(it.startAlpha, it.startTxDp) }
    } else {
        nextActiveAnim = holder.activeAnim
        nextExitingAnim = holder.exitingAnim
    }

    SideEffect {
        holder.plan = nextPlan
        holder.activeAnim = nextActiveAnim
        holder.exitingAnim = nextExitingAnim
    }

    LaunchedEffect(nextPlan.generation) {
        if (!nextPlan.isAnimating) return@LaunchedEffect
        val gen = nextPlan.generation
        kotlinx.coroutines.coroutineScope {
            if (nextPlan.active.animated) {
                val act = nextPlan.active
                launch {
                    nextActiveAnim.txDp.animateTo(
                        targetValue = act.endTxDp,
                        animationSpec = NativeMotion.subpageTransition(visibilityThreshold = 0.08f),
                        initialVelocity = act.initialVelTxDp,
                    )
                }
                launch {
                    if (kotlin.math.abs(act.initialVelAlpha) > 0.05f) {
                        nextActiveAnim.alpha.animateTo(
                            targetValue = act.endAlpha,
                            animationSpec = spring(dampingRatio = 1.0f, stiffness = 780f, visibilityThreshold = 0.004f),
                            initialVelocity = act.initialVelAlpha,
                        )
                    } else {
                        nextActiveAnim.alpha.animateTo(
                            targetValue = act.endAlpha,
                            animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                        )
                    }
                }
            }
            val ex = nextPlan.exiting
            if (ex != null && nextExitingAnim != null) {
                launch {
                    kotlinx.coroutines.coroutineScope {
                        val slide = launch {
                            nextExitingAnim.txDp.animateTo(
                                targetValue = ex.endTxDp,
                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 700f, visibilityThreshold = 0.10f),
                                initialVelocity = ex.initialVelTxDp,
                            )
                        }
                        nextExitingAnim.alpha.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 155, easing = SubPaneExitEase),
                        )
                        slide.cancel()
                    }
                    if (holder.plan.generation == gen && holder.plan.exiting != null) {
                        holder.plan = holder.plan.copy(exiting = null, exitingOnTop = false)
                        holder.exitingAnim = null
                        settleTick++
                    }
                }
            }
        }
        if (holder.plan.generation == gen && holder.plan.isAnimating) {
            holder.plan = holder.plan.copy(
                active = holder.plan.active.copy(
                    startAlpha = 1f,
                    endAlpha = 1f,
                    startTxDp = 0f,
                    endTxDp = 0f,
                    initialVelTxDp = 0f,
                    initialVelAlpha = 0f,
                    animated = false,
                ),
                exiting = null,
                exitingOnTop = false,
            )
            holder.exitingAnim = null
            settleTick++
        }
    }

    val slots = remember(nextPlan, nextActiveAnim, nextExitingAnim) {
        buildList(2) {
            nextPlan.exiting?.let { ex ->
                if (nextExitingAnim != null) add(ex to nextExitingAnim)
            }
            add(nextPlan.active to nextActiveAnim)
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        for ((slot, anim) in slots) {
            val state = slot.key
            key(state) {
                val isActivePane = !slot.isExiting
                val paneScroll = if (state in preserveScrollKeys) {
                    remember(state) { preservedScrolls.getOrPut(state) { ScrollState(0) } }
                } else {
                    remember(state) { ScrollState(0) }
                }
                val layerZ = if (slot.isExiting) {
                    if (nextPlan.exitingOnTop) 1f else 0f
                } else {
                    if (nextPlan.exitingOnTop) 0f else 1f
                }
                val paneModifier = Modifier
                    .fillMaxSize()
                    .zIndex(layerZ)
                    .graphicsLayer {
                        if (!slot.animated) {
                            pageHinge(0f, true, false)
                            alpha = 1f
                            translationX = 0f
                            translationY = 0f
                            scaleX = 1f
                            scaleY = 1f
                            compositingStrategy = CompositingStrategy.Auto
                        } else {
                            alpha = anim.alpha.value.coerceIn(0f, 1f)
                            translationX = anim.txDp.value * pxPerDp
                            pageHinge(anim.txDp.value, true, rich)
                            translationY = 0f
                            scaleX = 1f
                            scaleY = 1f
                            compositingStrategy = CompositingStrategy.Auto
                        }
                    }
                    .then(
                        if (!isActivePane) {
                            Modifier
                                .focusProperties {
                                    canFocus = false
                                    onEnter = { cancelFocusChange() }
                                }
                                .clearAndSetSemantics {}
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                    }
                                }
                        } else {
                            Modifier
                        },
                    )
                Box(paneModifier) {
                    CompositionLocalProvider(LocalNativePageActive provides (outerActive && isActivePane)) {
                        NPageShell(
                            title = titleFor(state),
                            eyebrow = eyebrowFor(state),
                            actions = actionsFor(state),
                            scroll = paneScroll,
                        ) {
                            content(state)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NPageShell(
    title: String,
    eyebrow: String,
    actions: (@Composable RowScope.() -> Unit)?,
    scroll: ScrollState,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalNativeColors.current
    val topEdgeDepth = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 40.dp

    Box(
        Modifier
            .fillMaxSize()
            .imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .nativeTopSoftEdge(scroll, topEdgeDepth)
                .verticalScroll(scroll)
                .statusBarsPadding()
                .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 124.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (title.isNotBlank() || eyebrow.isNotBlank() || actions != null) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (eyebrow.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(Capsule())
                                    .background(c.brand.copy(alpha = 0.78f)),
                            )
                            NText(eyebrow, 13, bold = true, muted = true, maxLines = 2,
                                modifier = Modifier.weight(1f))
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.weight(1f)) {
                            NTitle(title, size = 28)
                        }
                        if (actions != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                content = actions,
                            )
                        }
                    }
                }
            }
            content()
        }
    }
}

/** Truth Bell L1 Badge: automatically switches between Light Porcelain and Dark Obsidian. */
@Composable
fun NativeLogo(size: Int = 64) {
    val dark = LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()
    val resId = if (dark) R.drawable.truth_bell_badge_dark else R.drawable.truth_bell_badge_light
    Image(
        painter = painterResource(id = resId),
        contentDescription = null,
        modifier = Modifier
            .size(size.dp)
            .clearAndSetSemantics {},
    )
}

enum class NativeButtonHaptic(val press: String, val release: String) {
    Navigation("navigate_press", "navigate_release"),
    Submit("press", "release"),
    Utility("utility_press", "utility_release"),
    Destructive("destructive_press", "destructive_release"),
}

/**
 * Authentic Kyant Liquid Glass capsule button (`vibrancy() + blur(2.dp) + lens(12.dp, 24.dp)`
 * + `InteractiveHighlight` + elastic drag stretch) paired with unified optical CJK/Latin typography.
 */
@Composable
fun NButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    haptic: NativeButtonHaptic = if (primary) NativeButtonHaptic.Submit else NativeButtonHaptic.Utility,
    showsStatus: Boolean = false,
) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val progress = liquidGlassThemeProgress()
    val targetSurfaceColor = if (primary) {
        c.brand.copy(alpha = if (enabled) 0.86f else 0.35f)
    } else {
        c.surface.copy(alpha = if (enabled) (0.48f - 0.10f * progress) else 0.20f)
    }
    val targetTextColor = if (primary) {
        c.onBrand.copy(alpha = if (enabled) 1f else 0.65f)
    } else {
        // A progress label must stay readable while its action is disabled.
        c.ink.copy(alpha = when {
            enabled -> 1f
            showsStatus -> 0.78f
            else -> 0.45f
        })
    }
    val colorSpec = if (reduced) snap<Color>() else tween<Color>(140)
    val surfaceColor by animateColorAsState(targetSurfaceColor, colorSpec, label = "nButtonSurface")
    val textColor by animateColorAsState(targetTextColor, colorSpec, label = "nButtonText")
    NativeGlassButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        haptic = haptic,
        surfaceColor = surfaceColor,
    ) {
        // Symbols must fit a 48 dp capsule even at 200% text size. The caller supplies
        // the full accessible action name, independent of the icon geometry.
        val directionalIcon = when (label) {
            "↑" -> "arrow-up"
            "‹" -> "chevron-left"
            "›" -> "chevron-right"
            else -> null
        }
        if (directionalIcon != null) {
            NativeIcon(directionalIcon, textColor, size = 16.dp, strokeWidth = 2.2f)
        } else {
            NativeButtonLabel(label, textColor, showsStatus && !reduced)
        }
    }
}

@Composable
private fun NativeButtonLabel(text: String, color: Color, animate: Boolean) {
    var style = nativeTextStyle(
        color = color,
        sizeSp = 15f,
        lineHeightSp = 20f,
        weight = FontWeight.SemiBold,
        align = TextAlign.Center,
    )
    var label = text
    var modifier: Modifier = Modifier
    if (animate) {
        // Keep a single text node. Grow before replacing a short label and shrink
        // after replacing a long one. A minimum width never crops the visible text.
        val measurer = rememberTextMeasurer(cacheSize = 3)
        val target = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toFloat()
        var visible by remember { mutableStateOf(text) }
        val width = remember { Animatable(target) }
        val opacity = remember { Animatable(1f) }
        LaunchedEffect(text, target) {
            val switching = visible != text
            val delay = if (switching && target < width.value) 96 else 0
            if (target != width.value) launch { width.animateTo(target, tween(130, delay)) }
            if (switching) {
                opacity.animateTo(.78f, tween(96))
                visible = text
            }
            if (opacity.value < 1f) opacity.animateTo(1f, tween(100))
        }
        label = visible
        style = style.copy(color = color.copy(alpha = color.alpha * opacity.value))
        modifier = Modifier
            .widthIn(min = with(LocalDensity.current) { width.value.toDp() })
            .clearAndSetSemantics { contentDescription = text }
    }
    BasicText(
        text = label,
        modifier = modifier,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        style = style,
    )
}

/** All application LiquidButtons share one two-phase gesture owner, including step buttons and slot cards. */
@Composable
internal fun NativeGlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    haptic: NativeButtonHaptic,
    surfaceColor: Color,
    shape: Shape = Capsule(),
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val commitRelease = NativePressFeedback(source, enabled, haptic)
    if (LocalNativeStyle.current == "modern") {
        val c = LocalNativeColors.current
        val reduced = LocalLiquidGlassReducedMotion.current
        val pressed by source.collectIsPressedAsState()
        val scale = rememberPressScale(pressed, NativeMotion.PressRow, enabled)
        val borderColor by animateColorAsState(
            targetValue = c.border.copy(alpha = if (enabled) 0.52f else 0.22f),
            animationSpec = if (reduced) snap() else tween(140),
            label = "nButtonModernBorder",
        )
        Row(
            modifier = modifier
                .nativeScale(scale)
                .clip(shape)
                .background(surfaceColor, shape)
                .border(0.75.dp, borderColor, shape)
                .clickable(
                    interactionSource = source,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = { commitRelease(); onClick() },
                )
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        return
    }
    LiquidButton(
        { commitRelease(); onClick() },
        LocalNativeBackdrop.current,
        modifier = modifier,
        enabled = enabled,
        interactionSource = source,
        surfaceColor = surfaceColor,
        shape = shape,
        content = content,
    )
}

/** Opt in only interactive cards; keep their existing size, content and surface recipe. */
@Composable
internal fun Modifier.nativeCardAction(
    onClick: () -> Unit,
    enabled: Boolean = true,
    haptic: NativeButtonHaptic = NativeButtonHaptic.Navigation,
    shape: Shape = RoundedRectangle(20.dp),
): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    var tapPulse by remember { mutableStateOf(false) }
    val pulseJob = remember { arrayOfNulls<Job>(1) }
    val reduced = LocalLiquidGlassReducedMotion.current
    val colors = LocalNativeColors.current
    val origin = remember(source) { mutableStateOf(Offset.Unspecified) }
    val commitRelease = NativePressFeedback(source, enabled, haptic, origin)
    val held = enabled && (pressed || tapPulse)
    val scale = animateFloatAsState(
        if (held && !reduced) .978f else 1f,
        animationSpec = when {
            reduced -> snap()
            held -> spring(dampingRatio = 1f, stiffness = 1160f, visibilityThreshold = .00035f)
            else -> spring(dampingRatio = .61f, stiffness = 495f, visibilityThreshold = .00035f)
        },
        label = "card press",
    )
    val highlight = animateFloatAsState(
        if (held) 1f else 0f,
        animationSpec = if (reduced) snap() else tween(if (held) 72 else 190),
        label = "card highlight",
    )
    return this
        .graphicsLayer {
            // A small lateral give keeps the text legible while the glass settles.
            val p = 1f - scale.value
            scaleX = 1f - .54f * p
            scaleY = 1f - 1.28f * p
        }
        .clip(shape)
        .campusPressLight(origin, highlight, colors.ink, colors.brand, liquidGlassThemeProgress(),
            glass = !isModernStyle(LocalNativeStyle.current) && !reduced)
        .clickable(enabled = enabled, role = Role.Button, interactionSource = source, indication = null) {
            commitRelease()
            pulseJob[0]?.cancel()
            // Preserve a short tap but do not keep the card depressed after a long hold.
            tapPulse = !pressed
            if (tapPulse) pulseJob[0] = scope.launch { delay(72); tapPulse = false }
            onClick()
        }
}

private data class NativeAcceptedPress(
    val interaction: PressInteraction.Press,
    val profile: NativeButtonHaptic,
    val strength: Int,
)

/** A gesture locks its profile and strength; commit pairs release before a callback can dispose it. */
@Composable
internal fun NativePressFeedback(
    source: MutableInteractionSource,
    enabled: Boolean = true,
    haptic: NativeButtonHaptic = NativeButtonHaptic.Submit,
    pressOrigin: MutableState<Offset>? = null,
): () -> Unit {
    val engine = LocalNativeFeedback.current
    val strength by rememberUpdatedState(LocalNativeStrength.current)
    val latestEnabled by rememberUpdatedState(enabled)
    val profile by rememberUpdatedState(haptic)
    val pressed = remember(source, engine) { arrayOfNulls<NativeAcceptedPress>(1) }
    val release = remember(source, engine) {
        {
            val accepted = pressed[0]
            pressed[0] = null
            if (accepted != null && strength > 0) engine?.play(accepted.profile.release, accepted.strength)
        }
    }
    DisposableEffect(pressed) { onDispose { pressed[0] = null } }
    LaunchedEffect(source, engine, pressOrigin) {
        source.interactions.collect { interaction ->
            if (interaction is PressInteraction.Press && latestEnabled) pressOrigin?.value = interaction.pressPosition
            when (interaction) {
                is PressInteraction.Press -> if (latestEnabled && strength > 0 && pressed[0] == null) {
                    pressed[0] = NativeAcceptedPress(interaction, profile, strength)
                    engine?.play(profile.press, strength)
                }
                is PressInteraction.Release -> if (pressed[0]?.interaction === interaction.press) release()
                is PressInteraction.Cancel -> if (pressed[0]?.interaction === interaction.press) pressed[0] = null
                else -> Unit
            }
        }
    }
    return release
}

/**
 * Card surface modifier supporting both Liquid Glass ("glass") and Modern ("modern") material styles.
 */
@Composable
fun Modifier.nativeGlassCard(
    radiusDp: Int = 22,
    tint: Color? = null,
    elevated: Boolean = true,
): Modifier = if (LocalNativeStyle.current == "modern") {
    nativeOpaqueCard(radiusDp, tint, elevated)
} else {
    nativeTranslucentCard(radiusDp, tint, elevated)
}

@Composable
private fun Modifier.nativeOpaqueCard(
    radiusDp: Int,
    tint: Color?,
    elevated: Boolean,
): Modifier {
    val c = LocalNativeColors.current
    val dark = LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()
    val shape = RoundedCornerShape(radiusDp.dp)
    val fill = tint ?: c.surface
    val borderColor = if (tint != null) {
        c.border.copy(alpha = 0.22f)
    } else if (dark) {
        c.border.copy(alpha = 0.85f)
    } else {
        c.border.copy(alpha = 0.65f)
    }
    val shadowAmbient = Color.Black.copy(alpha = if (dark) 0.24f else 0.05f)
    val shadowSpot = Color.Black.copy(alpha = if (dark) 0.32f else 0.08f)
    return this
        .then(
            if (elevated) {
                Modifier.shadow(
                    elevation = if (dark) 6.dp else 4.dp,
                    shape = shape,
                    ambientColor = shadowAmbient,
                    spotColor = shadowSpot,
                )
            } else {
                Modifier
            },
        )
        .clip(shape)
        .background(fill, shape)
        .border(0.75.dp, borderColor, shape)
}

@Composable
private fun Modifier.nativeTranslucentCard(
    radiusDp: Int = 22,
    tint: Color? = null,
    elevated: Boolean = true,
): Modifier {
    val c = LocalNativeColors.current
    val progress = liquidGlassThemeProgress()
    val shape = RoundedRectangle(radiusDp.dp)
    val shadowTint = lerp(c.brand, Color(0xFF080F24), .58f + .32f * progress)
        .copy(alpha = .14f + .18f * progress)
    return this
        .then(
            if (elevated) {
                Modifier.shadow(
                    elevation = (3f + 2f * progress).dp,
                    shape = shape,
                    ambientColor = shadowTint,
                    spotColor = shadowTint,
                )
            } else {
                Modifier
            },
        )
        .clip(shape)
        .campusGlassFinish(shape, tint ?: c.surface, c.brand, progress, elevated, tinted = tint != null)
}

@Composable
fun NCard(
    modifier: Modifier = Modifier,
    animateSize: Boolean = false,
    verticalSpacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = LocalLiquidGlassReducedMotion.current
    Column(
        modifier
            .fillMaxWidth()
            .nativeGlassCard(22)
            .then(
                if (animateSize) {
                    Modifier.animateContentSize(
                        animationSpec = if (reduced) snap() else NativeMotion.expand(),
                    )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = if (verticalSpacing > 0.dp) Arrangement.spacedBy(verticalSpacing) else Arrangement.Top,
        content = content,
    )
}

@Composable
fun NRow(
    title: String,
    subtitle: String = "",
    trailing: String = "",
    trailingIcon: String = "chevron-right",
    leadingIcon: String? = null,
    leadingTint: Color? = null,
    onClick: (() -> Unit)? = null,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val reduced = LocalLiquidGlassReducedMotion.current
    val pressScale by animateFloatAsState(
        if (onClick != null && pressed && !reduced) 0.985f else 1f,
        if (reduced) snap() else spring(dampingRatio = 0.74f, stiffness = 660f),
        label = "nrow-scale",
    )
    val c = LocalNativeColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .then(
                if (onClick != null) {
                    Modifier.clickable(role = Role.Button, interactionSource = source, indication = null, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leadingIcon != null) {
            NIconBadge(icon = leadingIcon, tint = leadingTint ?: c.brand, sizeDp = 36, iconDp = 18)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            NText(title, 15, bold = true)
            if (subtitle.isNotBlank()) NText(subtitle, 13, muted = true)
        }
        if (trailing.isNotEmpty()) {
            NText(
                trailing,
                13,
                muted = true,
                maxLines = 1,
                softWrap = false,
                tabularNums = true,
                modifier = Modifier.widthIn(max = 150.dp),
            )
        }
        if (onClick != null) NativeIcon(trailingIcon, c.muted, size = 17.dp)
    }
}

@Composable
fun NIconButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: String = "trash",
    tint: Color? = null,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val reduced = LocalLiquidGlassReducedMotion.current
    val scale by animateFloatAsState(
        if (enabled && pressed && !reduced) 0.88f else 1f,
        if (reduced) snap() else spring(dampingRatio = 0.62f, stiffness = 580f),
        label = "icon-btn-scale",
    )
    val ink = (tint ?: LocalNativeColors.current.ink).copy(alpha = if (enabled) 1f else .4f)
    Box(
        Modifier
            .size(44.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, interactionSource = source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        NativeIcon(icon, ink, size = 18.dp)
    }
}

/**
 * Authentic Kyant Liquid Glass segmented control (`LiquidBottomTabs` + `LiquidBottomTab`):
 * preserves refractive `vibrancy() + blur(8.dp) + lens(24.dp, 24.dp)` container and the
 * press-expand chromatic-aberration moving glass lens (`lens(10.dp, 14.dp, chromaticAberration = true)`).
 */
@Composable
fun NChips(
    options: List<Pair<String, String>>,
    value: String,
    onSelect: (String) -> Unit,
) = NChips(options, value, onSelect, haptic = null)

@Composable
fun NChips(
    options: List<Pair<String, String>>,
    value: String,
    onSelect: (String) -> Unit,
    haptic: String?,
) {
    if (options.isEmpty()) return
    val current by rememberUpdatedState(value)
    val callback by rememberUpdatedState(onSelect)
    val tick = nHapticFeedback(haptic ?: "selection")
    val c = LocalNativeColors.current
    val dark = LocalLiquidGlassDarkTheme.current ?: isSystemInDarkTheme()
    val modern = isModernStyle(LocalNativeStyle.current)
    NativeStyledTabs(
        selectedTabIndex = { options.indexOfFirst { it.first == current }.coerceAtLeast(0) },
        onTabSelected = { i ->
            options.getOrNull(i)?.first?.let {
                if (it != current) {
                    if (haptic != null) tick()
                    callback(it)
                }
            }
        },
        backdrop = LocalNativeBackdrop.current,
        tabsCount = options.size,
        modifier = Modifier.fillMaxWidth().semantics { isTraversalGroup = true },
        isLightTheme = !dark,
        accentColor = c.brand,
        compact = true,
    ) {
        options.forEach { (key, label) ->
            val isSelected = key == current
            val onClick = {
                if (key != current) {
                    if (haptic != null) tick()
                    callback(key)
                }
            }
            val itemModifier = Modifier.semantics {
                selected = isSelected
                contentDescription = label
            }
            val labelContent: @Composable ColumnScope.() -> Unit = {
                BasicText(
                    text = label,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    style = nativeTextStyle(
                        color = if (isSelected) c.brand else c.ink,
                        sizeSp = 15f,
                        lineHeightSp = 20f,
                        weight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        align = TextAlign.Center,
                    ),
                )
            }
            if (modern) {
                NativeStyledTab(onClick = onClick, modifier = itemModifier, content = labelContent)
            } else {
                LiquidBottomTab(onClick = onClick, modifier = itemModifier, content = labelContent)
            }
        }
    }
}

@Composable
fun NField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    password: Boolean = false,
    multiline: Boolean = false,
    enabled: Boolean = true,
    placeholder: String = "",
    minHeight: Int = 48,
    autoFocus: Boolean = false,
) {
    val c = LocalNativeColors.current
    val progress = liquidGlassThemeProgress()
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(autoFocus) {
        if (autoFocus && enabled) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    val fieldShape = RoundedRectangle(14.dp)
    val borderColor = if (focused) c.brand.copy(alpha = 0.72f) else c.border.copy(alpha = 0.80f - 0.15f * progress)
    val borderWidth = if (focused) 1.5.dp else 1.dp
    val fieldBg = c.surface.copy(alpha = 0.76f - 0.20f * progress)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label.isNotEmpty()) NText(label, 13, bold = true, muted = true)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight.dp)
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }
                .clip(fieldShape)
                .background(fieldBg)
                .border(borderWidth, borderColor, fieldShape)
                .lightTrace(focused, fieldShape, active = focused)
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .semantics { contentDescription = label },
            textStyle = nativeTextStyle(
                color = c.ink,
                sizeSp = 15.5f,
                lineHeightSp = 23f,
            ),
            singleLine = !multiline,
            keyboardOptions = KeyboardOptions(
                keyboardType = when {
                    password -> KeyboardType.Password
                    label.contains("邮箱") -> KeyboardType.Email
                    label.contains("服务器") -> KeyboardType.Uri
                    else -> KeyboardType.Text
                },
                autoCorrectEnabled = false,
            ),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            cursorBrush = SolidColor(c.brand),
            decorationBox = { input ->
                Box(contentAlignment = if (multiline) Alignment.TopStart else Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        BasicText(
                            placeholder,
                            style = nativeTextStyle(
                                color = c.muted.copy(alpha = 0.72f),
                                sizeSp = 15f,
                                lineHeightSp = 22f,
                            ),
                        )
                    }
                    input()
                }
            },
        )
    }
}

@Composable
fun NError(text: String?, retry: (() -> Unit)? = null) {
    if (text.isNullOrEmpty()) return
    val c = LocalNativeColors.current
    val shape = RoundedRectangle(14.dp)
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.danger.copy(alpha = 0.09f))
            .border(1.dp, c.danger.copy(alpha = 0.24f), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        BasicText(
            text,
            style = nativeTextStyle(color = c.danger, sizeSp = 13.5f, lineHeightSp = 20f, weight = FontWeight.Medium),
        )
        if (retry != null) NButton("重试", retry, haptic = NativeButtonHaptic.Submit)
    }
}

@Composable
fun NLoading() {
    NText("正在读取…", 14, muted = true)
}

@Composable
fun NDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(0.75.dp)
            .background(LocalNativeColors.current.border.copy(alpha = 0.72f)),
    )
}

/**
 * Unified Liquid Glass date / week step switcher shared by Items (事项) and Timetable (课表).
 * Keeps identical 20dp glass container geometry, 48dp refractive step buttons, 17sp tabular
 * number-pop title, and an inline brand capsule pill to jump back to Today / This Week without
 * vertical layout shifts.
 */
@Composable
internal fun NativeStepSwitcherBar(
    title: String,
    order: Long,
    previousLabel: String,
    nextLabel: String,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    canPrevious: Boolean = true,
    canNext: Boolean = true,
    idleSubtitle: String,
    resetLabel: String? = null,
    resetPrefix: String? = null,
    onReset: (() -> Unit)? = null,
) {
    val c = LocalNativeColors.current
    val progress = liquidGlassThemeProgress()
    Row(
        Modifier
            .fillMaxWidth()
            .nativeGlassCard(20)
            .lightTrace(order, RoundedRectangle(20.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NativeStepIconButton(previousLabel, "chevron-left", enabled = canPrevious, progress = progress, onClick = onPrevious)
        Column(
            Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            CalendarCounter(
                title,
                order,
                nativeTextStyle(
                    color = c.ink,
                    sizeSp = 17f,
                    lineHeightSp = 22f,
                    weight = FontWeight.Bold,
                    tabularNums = true,
                ),
                duration = 240,
            )
            Box(Modifier.heightIn(min = 20.dp), contentAlignment = Alignment.Center) {
                if (resetLabel != null && onReset != null) {
                    val backTick = nSelectionFeedback()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!resetPrefix.isNullOrBlank()) {
                            NText(
                                resetPrefix,
                                11,
                                muted = true,
                                maxLines = 1,
                                softWrap = false,
                                tabularNums = true,
                            )
                        }
                        Box(
                            Modifier
                                .clip(Capsule())
                                .background(c.brand.copy(alpha = 0.11f))
                                .clickable(role = Role.Button) {
                                    backTick()
                                    onReset()
                                }
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        ) {
                            BasicText(
                                resetLabel,
                                maxLines = 1,
                                softWrap = false,
                                style = nativeTextStyle(
                                    color = c.brand,
                                    sizeSp = 11.5f,
                                    lineHeightSp = 14f,
                                    weight = FontWeight.SemiBold,
                                ),
                            )
                        }
                    }
                } else {
                    NText(idleSubtitle, 11, muted = true, maxLines = 1, softWrap = false, tabularNums = true)
                }
            }
        }
        NativeStepIconButton(nextLabel, "chevron-right", enabled = canNext, progress = progress, onClick = onNext)
    }
}

@Composable
private fun NativeStepIconButton(
    label: String,
    icon: String,
    enabled: Boolean,
    progress: Float,
    onClick: () -> Unit,
) {
    val c = LocalNativeColors.current
    NativeGlassButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
        enabled = enabled,
        haptic = NativeButtonHaptic.Navigation,
        surfaceColor = c.surface.copy(alpha = if (enabled) (0.48f - 0.10f * progress) else 0.18f),
    ) {
        NativeIcon(icon, c.ink.copy(alpha = if (enabled) 1f else 0.35f), size = 16.dp, strokeWidth = 2.1f)
    }
}

fun nativeOpenLink(context: android.content.Context, url: String) {
    if (com.stuassistant.app.BuildConfig.LOCAL_PREVIEW) return
    runCatching {
        val uri = Uri.parse(url)
        if (uri.scheme in listOf("https", "http")) {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@Composable
fun NOpenLink(label: String, url: String, trailing: String = "") {
    if (com.stuassistant.app.BuildConfig.LOCAL_PREVIEW) {
        NText(label, 14, muted = true)
        return
    }
    val context = LocalContext.current
    NRow(label, trailing = trailing, trailingIcon = "external", onClick = { nativeOpenLink(context, url) })
}

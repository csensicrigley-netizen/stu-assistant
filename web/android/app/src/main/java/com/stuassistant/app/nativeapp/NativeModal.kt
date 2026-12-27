package com.stuassistant.app.nativeapp

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.RoundedRectangle
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.UnevenRoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion

/** The interaction contract follows web/src/components/Sheet.tsx, in the same Compose window. */
internal class NativeSheetEntry(
    val title: MutableState<String>,
    val dismiss: MutableState<() -> Unit>,
    val content: MutableState<@Composable ColumnScope.() -> Unit>,
    val parent: NativeSheetEntry?,
    val centered: Boolean = false,
    val exited: MutableState<() -> Unit> = mutableStateOf({}),
) {
    val focus = FocusRequester()
    var containsFocus = false
    var hasBeenPresented = false
    var requested by mutableStateOf(true)
    var initialScrim = 0f
    var scrimProgress: State<Float>? by mutableStateOf(null)
    val visibleScrim get() = (scrimProgress?.value ?: initialScrim).coerceIn(0f, 1f)
}

class NativeSheetController {
    // Activity observes this list to suppress page and navigation accessibility/focus.
    internal val entries = mutableStateListOf<NativeSheetEntry>()
    internal val backgroundFocus = mutableListOf<FocusRequester>()
    private var focusToRestore: FocusRequester? = null

    internal fun add(entry: NativeSheetEntry) {
        // A retained exiting parent's content cannot open a new live child modal.
        if (entry.parent?.requested == false) return
        if (entries.isEmpty()) {
            // A replacement may arrive before the previous frame's focus restoration.
            focusToRestore = backgroundFocus.firstOrNull { it.saveFocusedChild() } ?: focusToRestore
        } else {
            entries.last().takeIf { it.containsFocus }?.focus?.saveFocusedChild()
            // Sample once, at the handoff. Waiting for a new panel's glass capture
            // must not expose the bright page underneath the outgoing one.
            entry.initialScrim = entries.maxOf { it.visibleScrim }
        }
        entries.add(entry)
    }

    internal fun release(entry: NativeSheetEntry) {
        entries.forEach { candidate ->
            var ancestor: NativeSheetEntry? = candidate
            while (ancestor != null) {
                if (ancestor === entry) { candidate.requested = false; break }
                ancestor = ancestor.parent
            }
        }
    }

    internal fun isActive(entry: NativeSheetEntry): Boolean =
        entry.requested && entries.lastOrNull() === entry

    internal fun requestDismiss(entry: NativeSheetEntry): Boolean {
        if (!isActive(entry)) return false
        release(entry)
        entry.dismiss.value()
        return true
    }

    internal fun finishRemoval(entry: NativeSheetEntry) {
        if (!entry.requested && entries.remove(entry)) entry.exited.value()
    }

    internal fun restoreBackgroundFocus() {
        if (entries.isNotEmpty()) return
        val target = focusToRestore
        focusToRestore = null
        if (target != null && target in backgroundFocus) target.restoreFocusedChild()
    }
}

val LocalNativeSheets = staticCompositionLocalOf { NativeSheetController() }
private val LocalNativeSheetParent = staticCompositionLocalOf<NativeSheetEntry?> { null }

/** Also intercept the initial pointer pass so retained/hidden children cannot click through. */
private fun Modifier.blockSheetPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/**
 * Apply to the page and navigation sibling containers, never the modal host or backdrop source.
 * Each group saves the actual Compose descendant, rather than the AndroidComposeView itself.
 */
@Composable
fun Modifier.nativeSheetBackground(controller: NativeSheetController): Modifier {
    val requester = remember(controller) { FocusRequester() }
    val modal = controller.entries.isNotEmpty()
    DisposableEffect(controller, requester) {
        controller.backgroundFocus.add(requester)
        onDispose { controller.backgroundFocus.remove(requester) }
    }
    return this
        .focusProperties { onEnter = { if (controller.entries.isNotEmpty()) cancelFocusChange() } }
        .focusRequester(requester)
        .focusRestorer()
        .focusGroup()
        .then(if (modal) Modifier.clearAndSetSemantics {}.blockSheetPointers() else Modifier)
}

/** Register outside the page's capture layer; no Android Dialog/Popup creates another window. */
@Composable
fun NSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val controller = LocalNativeSheets.current
    val parent = LocalNativeSheetParent.current
    val entry = remember(controller, parent) {
        NativeSheetEntry(mutableStateOf(title), mutableStateOf(onDismiss), mutableStateOf(content), parent)
    }
    SideEffect {
        entry.title.value = title
        entry.dismiss.value = onDismiss
        entry.content.value = content
    }
    DisposableEffect(controller, entry) {
        controller.add(entry)
        // The host retains the visual entry until its exit finishes. Keeping entries
        // nonempty also keeps Activity's navigation and background focus blocked.
        onDispose { controller.release(entry) }
    }
}

/** Centered dialog using the same retained modal stack and parent lifetime. */
@Composable
fun NDialog(
    title: String,
    onDismiss: () -> Unit,
    onExited: () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val controller = LocalNativeSheets.current
    val parent = LocalNativeSheetParent.current
    val entry = remember(controller, parent) {
        NativeSheetEntry(mutableStateOf(title), mutableStateOf(onDismiss), mutableStateOf(content), parent, centered = true)
    }
    SideEffect {
        entry.title.value = title
        entry.dismiss.value = onDismiss
        entry.content.value = content
        entry.exited.value = onExited
    }
    DisposableEffect(controller, entry) {
        controller.add(entry)
        onDispose { controller.release(entry) }
    }
}

@Composable
fun NativeSheetHost(controller: NativeSheetController, backdrop: Backdrop) {
    val entries = controller.entries.toList()
    val top = entries.lastOrNull()
    val topRequested = top?.requested == true
    val focusManager = LocalFocusManager.current
    BackHandler(enabled = top != null) { top?.let(controller::requestDismiss) }

    LaunchedEffect(controller, top, topRequested) {
        if (top == null) {
            // Wait for the background focus group to attach and check the live stack again.
            withFrameNanos { }
            controller.restoreBackgroundFocus()
        } else if (!top.requested && top.containsFocus && controller.entries.lastOrNull() === top) {
            // No background or underlying-sheet focus until the top's exit completes.
            focusManager.clearFocus(force = true)
        }
    }

    if (entries.isNotEmpty()) {
        Box(Modifier.fillMaxSize().blockSheetPointers().drawBehind {
            // The stack covers the page once. Nested sheets keep the same backdrop brightness.
            val progress = entries.maxOf { it.visibleScrim }
            drawRect(Color.Black.copy(alpha = 0.32f * progress))
        })
    }
    // Keep underlying content composed: it may itself register the next NSheet in the stack.
    entries.forEach { entry ->
        key(entry) {
            val reduced = LocalLiquidGlassReducedMotion.current
            val requested = entry.requested
            val motion = remember(entry) {
                NativeDialogMotion(entry.centered, entry.initialScrim, visibleImmediately = reduced && requested)
            }
            LaunchedEffect(requested, reduced) {
                if (requested) {
                    motion.enter(reduced)
                } else {
                    motion.exit(reduced, covered = controller.entries.any { it.requested })
                    controller.finishRemoval(entry)
                }
            }
            val active = entry === top && requested
            if (entry.centered) NativeDialogLayer(entry, active, backdrop, controller, motion)
            else NativeSheetLayer(entry, active, backdrop, controller, motion)
        }
    }
}

/** The actual focus group is subcomposed during layout. A host-level frame may
 * arrive before it is attached, especially when opening the first sheet. */
@Composable
private fun SheetFocusEffect(controller: NativeSheetController, entry: NativeSheetEntry, active: Boolean) {
    LaunchedEffect(controller, entry, active) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        if (!controller.isActive(entry)) return@LaunchedEffect
        if (!entry.containsFocus) {
            val restored = entry.hasBeenPresented && entry.focus.restoreFocusedChild()
            if (!restored) entry.focus.requestFocus(FocusDirection.Enter)
        }
        entry.hasBeenPresented = true
    }
}

/** A sibling can take over between DOWN and UP, before the old layer recomposes. */
private fun Modifier.modalInput(controller: NativeSheetController, entry: NativeSheetEntry, active: Boolean) =
    then(if (active) Modifier else Modifier.clearAndSetSemantics {})
        .pointerInput(controller, entry) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (!controller.isActive(entry)) event.changes.forEach { it.consume() }
                }
            }
        }

@Composable
private fun Modifier.modalFocus(controller: NativeSheetController, entry: NativeSheetEntry): Modifier {
    val focusManager = LocalFocusManager.current
    return this
        .focusProperties {
            onEnter = { if (!controller.isActive(entry)) cancelFocusChange() }
            onExit = { if (controller.isActive(entry)) cancelFocusChange() }
        }
        .focusRequester(entry.focus)
        .onFocusChanged { entry.containsFocus = it.hasFocus }
        .focusRestorer()
        .onPreviewKeyEvent { event ->
            if (!controller.isActive(entry)) true else when (event.key) {
                Key.Escape -> {
                    if (event.type == KeyEventType.KeyDown) controller.requestDismiss(entry)
                    true
                }
                Key.Tab -> {
                    if (event.type == KeyEventType.KeyDown) {
                        val direction = if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next
                        if (!focusManager.moveFocus(direction) && controller.isActive(entry)) {
                            // Wrap within this modal without visiting a background node.
                            focusManager.clearFocus(force = true)
                            entry.focus.requestFocus(if (event.isShiftPressed) FocusDirection.Up else FocusDirection.Down)
                        }
                    }
                    true
                }
                else -> false
            }
        }
        .focusGroup()
        .semantics {
            dialog()
            paneTitle = entry.title.value
            isTraversalGroup = true
            dismiss { controller.requestDismiss(entry) }
        }
}

@Composable
private fun NativeDialogLayer(
    entry: NativeSheetEntry,
    active: Boolean,
    backdrop: Backdrop,
    controller: NativeSheetController,
    motion: NativeDialogMotion,
) {
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    // Keep the scrim and system Back responsive during capture, but don't allow a
    // second tap to activate an as-yet invisible button at the same coordinates.
    val revealed by remember(motion) { derivedStateOf { motion.opacity.value > 0f } }
    SideEffect { entry.scrimProgress = motion.scrim.asState() }
    Box(
        Modifier.fillMaxSize().modalInput(controller, entry, active)
            .preferredFrameRate(if (motion.isRunning) FrameRateCategory.High else FrameRateCategory.Default),
    ) {
        Box(
            Modifier.fillMaxSize()
                .focusProperties { canFocus = false }
                .clearAndSetSemantics {}
                .clickable(
                    enabled = active,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { controller.requestDismiss(entry) },
                ),
        )
        BoxWithConstraints(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 24.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            SheetFocusEffect(controller, entry, active && revealed)
            CompositionLocalProvider(LocalNativeBackdrop provides backdrop, LocalNativeSheetParent provides entry,
                LocalNativeDialogStart provides motion.startedAtNanos) {
                NativeStyledDialogSurface(
                    backdrop,
                    modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth().heightIn(max = maxHeight)
                        .graphicsLayer {
                            alpha = motion.opacity.value
                            scaleX = if (reducedMotion) 1f else .92f + .08f * motion.arrival.value - .035f * motion.departure.value
                            scaleY = scaleX
                            translationY = if (reducedMotion) 0f else (28f * (1f - motion.arrival.value) + 12f * motion.departure.value).dp.toPx()
                        }
                        .then(if (revealed) Modifier else Modifier.clearAndSetSemantics {}.blockSheetPointers())
                        .modalFocus(controller, entry)
                        .pointerInput(active) { detectTapGestures(onTap = {}) },
                    shape = RoundedRectangle(36.dp),
                    frosted = true,
                ) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        entry.content.value(this)
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeSheetLayer(
    entry: NativeSheetEntry,
    active: Boolean,
    backdrop: Backdrop,
    controller: NativeSheetController,
    motion: NativeDialogMotion,
) {
    val colors = LocalNativeColors.current
    val rich = LocalNativeRichMotion.current && !LocalLiquidGlassReducedMotion.current
    val onDismiss: () -> Unit = { controller.requestDismiss(entry) }
    val drag = rememberNativeSheetDrag(active = active, open = entry.requested, onDismiss = onDismiss)
    val displayedScrim = remember(motion, drag) {
        derivedStateOf { motion.scrim.value * drag.scrimFraction }
    }
    SideEffect { entry.scrimProgress = displayedScrim }
    val dragging by remember(drag) { derivedStateOf { drag.offsetPx > .5f } }
    val sheetAnimating = motion.isRunning || dragging
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .preferredFrameRate(if (sheetAnimating) FrameRateCategory.High else FrameRateCategory.Default)
            .modalInput(controller, entry, active),
    ) {
        SheetFocusEffect(controller, entry, active)
        Box(
            Modifier.fillMaxSize()
                .focusProperties { canFocus = false }
                .clearAndSetSemantics {}
                .clickable(
                    enabled = active,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
        CompositionLocalProvider(LocalNativeBackdrop provides backdrop, LocalNativeSheetParent provides entry) {
            NativeStyledDialogSurface(
                backdrop,
                modifier = Modifier.align(Alignment.BottomCenter)
                    // Include IME padding in the layer's own-height exit distance.
                    .graphicsLayer {
                        val y = (1f - motion.arrival.value.coerceIn(0f, 1f)) * size.height + drag.offsetPx
                        translationY = if (kotlin.math.abs(y) < 0.05f) 0f else y
                        // Subtle perspective on the way in. Keep the sheet flush with the
                        // bottom edge, then leave all geometry to the finger during drag.
                        val lift = if (rich && drag.offsetPx == 0f) (1f - motion.arrival.value).coerceIn(0f, 1f) else 0f
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.5f, 1f)
                        cameraDistance = maxOf(18f * density, size.height * 5f)
                        rotationX = -6f * lift
                        scaleX = 1f - .036f * lift
                        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Auto
                    }
                    .imePadding()
                    .widthIn(max = 600.dp).fillMaxWidth().heightIn(max = maxHeight * .88f)
                    .modalFocus(controller, entry)
                    // Consume taps on otherwise empty panel space instead of hitting its scrim.
                    .pointerInput(Unit) { detectTapGestures(onTap = {}) },
                shape = UnevenRoundedRectangle(
                    topStart = 48.dp, topEnd = 48.dp, bottomEnd = 0.dp, bottomStart = 0.dp,
                    style = RoundedCornerStyle.Continuous,
                ),
            ) {
                Box(
                    Modifier.fillMaxWidth().height(24.dp).clearAndSetSemantics {}
                        .nativeSheetDragHandle(drag, active),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(40.dp, 5.dp).graphicsLayer {
                        val pull = if (rich) (drag.offsetPx / 90.dp.toPx()).coerceIn(0f, 1f) else 0f
                        scaleX = 1f + pull * .36f
                        scaleY = 1f - pull * .24f
                    }.background(colors.border, RoundedRectangle(3.dp)))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .nativeSheetDragHandle(drag, active)
                        .padding(start = 20.dp, end = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).semantics { heading() }) { NText(entry.title.value, 24, true) }
                    NButton("关闭", onDismiss, haptic = NativeButtonHaptic.Utility)
                }
                val contentScroll = rememberScrollState()
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false)
                        .nativeTopSoftEdge(contentScroll).nativeSheetDragContent(drag, active)
                        .verticalScroll(contentScroll).navigationBarsPadding()
                        .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    entry.content.value(this)
                }
            }
        }
    }
}

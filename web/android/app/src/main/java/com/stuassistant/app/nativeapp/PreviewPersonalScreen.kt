package com.stuassistant.app.nativeapp

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.shapes.Capsule
import com.stuassistant.app.BuildConfig
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion

/** The preview has no account, update or export routes. All enabled preferences are real. */
@Composable
internal fun PreviewPersonalScreen(store: NativeStore, s: NativeState, onNavigate: (String) -> Unit) {
    val c = LocalNativeColors.current
    val feedback = nHapticFeedback("toggle")
    val selected = remember(s.palette) { NATIVE_PALETTES.first { it.key == normalizeNativePalette(s.palette) } }
    var expanded by rememberSaveable { mutableStateOf(false) }
    NPage("我的", actions = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            NativeIcon("shield", c.brand, size = 17.dp)
            NText("本地预览", 13, muted = true)
        }
    }) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                NText("校园色", 17, bold = true)
                Spacer(Modifier.width(8.dp))
                NText(
                    "${selected.label} · ${selected.subtitle}", 13, color = c.brand, bold = true,
                    align = TextAlign.End, modifier = Modifier.weight(1f),
                )
            }
            NativePaletteGrid(selected.key) { key ->
                if (key != selected.key) {
                    store.setAppearance(palette = key)
                    feedback()
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compactLabel = (maxWidth - 8.dp) / 3 / LocalDensity.current.fontScale < 76.dp
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NText("深浅模式", 16, bold = true)
                NChips(
                    listOf("system" to if (compactLabel) "系统" else "跟随系统", "light" to "浅色", "dark" to "深色"),
                    s.theme, { store.setAppearance(theme = it) }, "toggle",
                )
                Spacer(Modifier.height(2.dp))
                NText("界面材质", 16, bold = true)
                NChips(
                    listOf("glass" to "液态玻璃", "modern" to "简约"),
                    s.style, { store.setAppearance(style = it) }, "toggle",
                )
            }
        }
        NativeFeedbackSettings(store, s)
        NCard(animateSize = true, verticalSpacing = 8.dp) {
            NRow(
                title = "安排今天",
                subtitle = "添加日程或拖动事项",
                leadingIcon = "items",
                onClick = { onNavigate("items:today") },
            )
            NDivider()
            NRow(
                title = "关于预览版",
                leadingIcon = "info",
                subtitle = BuildConfig.VERSION_NAME,
                trailingIcon = if (expanded) "chevron-up" else "chevron-down",
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                NText("课程、通知、成绩和作业均为示例。新建的事项和偏好仅保留在这份预览版中，卸载后会清除。", 14)
                NText("预览版没有联网权限，无法登录、同步或接收更新。正式版的数据不受影响。", 14, muted = true)
            }
        }
    }
}

/** The touch targets stay stationary as the selected swatch animates inside them. */
@Composable
internal fun PreviewPaletteSwatches(selectedKey: String, onSelect: (String) -> Unit) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        val scale = LocalDensity.current.fontScale
        val columns = if (maxWidth >= maxOf(48.dp, 26.dp * scale) * NATIVE_PALETTES.size) 6 else 3
        val inline = columns == 3 && maxWidth / columns >= 46.dp + 26.dp * scale
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NATIVE_PALETTES.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { option ->
                        val active = option.key == selectedKey
                        val source = remember(option.key) { MutableInteractionSource() }
                        val pressed by source.collectIsPressedAsState()
                        val beadScale by animateFloatAsState(
                            targetValue = when {
                                pressed && !reduced -> .85f
                                active -> 1f
                                else -> .93f
                            },
                            animationSpec = if (reduced) snap() else NativeMotion.pop(.001f),
                            label = "campus-color",
                        )
                        val bead: @Composable () -> Unit = {
                            val surface = remember(option.key) {
                                Brush.linearGradient(
                                    listOf(
                                        lerp(option.swatchAccent, Color.White, .21f),
                                        option.swatchBrand,
                                        lerp(option.swatchBrand, Color.Black, .16f),
                                    ),
                                )
                            }
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .graphicsLayer { scaleX = beadScale; scaleY = beadScale }
                                    .then(if (active) Modifier.border(2.dp, c.brand, CircleShape) else Modifier)
                                    .padding(4.dp)
                                    .background(surface, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (active) NativeIcon("check", Color.White, size = 19.dp, strokeWidth = 2.5f)
                            }
                        }
                        val label: @Composable () -> Unit = {
                            NText(option.label, 12, bold = active, color = if (active) c.brand else c.ink)
                        }
                        Box(
                            Modifier.weight(1f)
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = active,
                                    interactionSource = source,
                                    indication = null,
                                    role = Role.RadioButton,
                                ) { if (!active) onSelect(option.key) }
                                .semantics { contentDescription = "${option.label}，${option.subtitle}" },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (inline) {
                                Row(
                                    Modifier.clearAndSetSemantics {},
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) { bead(); label() }
                            } else {
                                Column(
                                    Modifier.clearAndSetSemantics {},
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) { bead(); label() }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PreviewAppearanceButton(onOpen: () -> Unit) {
    val c = LocalNativeColors.current
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .nativeCardAction(onOpen, shape = Capsule())
            .semantics(mergeDescendants = true) { contentDescription = "本地预览，打开外观与触感" }
            .nativeGlassCard(24, elevated = false)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        NativeIcon("palette", c.brand, size = 18.dp)
        NText("预览", 13, bold = true, color = c.ink)
    }
}

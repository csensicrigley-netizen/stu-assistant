package com.stuassistant.app.nativeapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle

/** 日程确认页的时间冲突提示。冲突只作提醒，不阻止保存；[title] 是与新日程重叠的已有安排。 */
@Composable
internal fun AgendaConflictNotice(
    title: String,
    overlapMinutes: Int,
    alternative: String?,
    onReschedule: () -> Unit,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val shape = RoundedRectangle(18.dp)
    val spoken = buildString {
        append("时间冲突，与${title}重叠 $overlapMinutes 分钟，仍可保存")
        if (alternative == null) append("。暂无推荐时段，可手动修改时间")
    }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .background(c.surface, shape)
            .background(tones.amber.copy(alpha = 0.08f), shape)
            .border(1.dp, tones.amber.copy(alpha = 0.32f), shape),
    ) {
        // 窄屏或大字号时按钮换到下一行，保证时间完整显示。
        val stacked = maxWidth / LocalDensity.current.fontScale < 320.dp
        val tight = maxWidth / LocalDensity.current.fontScale < 171.dp

        val info: @Composable (Modifier) -> Unit = { modifier ->
            Row(
                modifier.clearAndSetSemantics {
                    contentDescription = spoken
                    liveRegion = LiveRegionMode.Polite
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NativeIcon("info", tones.amber, size = 18.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    NText(if (tight) "冲突 $overlapMinutes 分钟" else "冲突 $overlapMinutes 分钟 · 可保存", 13, bold = true, tabularNums = true)
                    NText("与「$title」重叠", 12, muted = true, maxLines = 1)
                    if (alternative == null) NText("暂无推荐时段，可手动改时间", 12, muted = true)
                }
            }
        }

        val action: @Composable (String, Modifier) -> Unit = { time, modifier ->
            val buttonShape = RoundedRectangle(14.dp)
            Box(
                modifier
                    .heightIn(min = 48.dp)
                    .nativeCardAction(onReschedule, shape = buttonShape)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "改到 $time"
                        role = Role.Button
                        onClick(label = "改期") { onReschedule(); true }
                    }
                    .background(tones.soft, buttonShape)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (stacked) {
                    NText(
                            "改到 $time", if (tight) 12 else 14, bold = true, color = tones.softInk,
                        align = TextAlign.Center, tabularNums = true,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                } else {
                    Column(
                        Modifier.clearAndSetSemantics {},
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        NText("改到", 11, color = tones.softInk)
                        NText(time, 14, bold = true, color = tones.softInk, tabularNums = true)
                    }
                }
            }
        }

        val padded = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)
        if (stacked) {
            Column(padded, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                info(Modifier.fillMaxWidth())
                alternative?.let { action(it, Modifier.fillMaxWidth()) }
            }
        } else {
            Row(
                padded,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                info(Modifier.weight(1f))
                alternative?.let { action(it, Modifier) }
            }
        }
    }
}

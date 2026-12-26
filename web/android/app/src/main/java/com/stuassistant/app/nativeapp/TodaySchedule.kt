package com.stuassistant.app.nativeapp

import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.shapes.Capsule
import org.json.JSONObject

@Composable
internal fun TodaySchedule(
    now: AcademicMoment,
    blocks: List<AcademicBlock>,
    records: List<JSONObject>?,
    state: NativeState,
    onCourse: (AcademicBlock) -> Unit,
    onNavigate: (String) -> Unit,
    onPlan: (TodayWindow) -> Unit,
) {
    val entries = remember(now.date, blocks, records, state.plans, state.exams) {
        TodayOutline.entries(now.date, blocks, records.orEmpty(), state.plans, state.exams)
    }
    val minute = now.minutes
    val upcoming = remember(entries, minute) { entries.filter { it.remainingAt(minute) } }
    val opening = remember(entries, minute, records == null, state.preview) {
        if (records == null || state.preview) null else TodayOutline.nextOpening(minute, entries)
    }
    val c = LocalNativeColors.current
    var expanded by rememberSaveable(now.date) { mutableStateOf(false) }
    val reduced = LocalLiquidGlassReducedMotion.current
    val defaultRows = upcoming.take(3)
    val visible = if (expanded) entries else defaultRows
    val turn = animateFloatAsState(if (expanded) 180f else 0f,
        if (reduced) snap() else tween(195), label = "today-expand")
    val canExpand = entries.size > upcoming.take(3).size
    if (records == null && entries.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NText(if (expanded) "今天的安排" else "接下来", 18, bold = true, modifier = Modifier.weight(1f))
            if (canExpand) {
                Row(
                    Modifier.nativeCardAction({ expanded = !expanded }, shape = Capsule())
                        .heightIn(min = 38.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    NText(if (expanded) "收起" else "全天 ${entries.size} 项", 13, color = c.brand, bold = true)
                    Box(Modifier.graphicsLayer { rotationZ = turn.value }) {
                        NativeIcon("chevron-down", c.brand, size = 14.dp)
                    }
                }
            }
        }
        NCard(verticalSpacing = 0.dp) {
            if (visible.isEmpty()) {
                Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    NativeIcon("check", currentNativeSemanticTones().leaf, size = 18.dp)
                    NText(if (entries.isEmpty()) "今天暂无安排" else "今天的安排都结束了", 14, muted = true)
                }
            }
            val first = defaultRows.firstOrNull()
            entries.forEachIndexed { index, entry ->
                val basic = entry in defaultRows
                val row: @Composable () -> Unit = {
                    Column {
                        if (if (basic) entry != first else index != 0) NDivider()
                        TodayScheduleRow(entry, minute) {
                            if (basic || expanded) when {
                                entry.course != null -> onCourse(entry.course)
                                entry.kind == TodayKind.EXAM -> onNavigate("items:academic")
                                entry.recordId != null -> onNavigate("items:today:${entry.recordId}")
                                else -> onNavigate("items:today")
                            }
                        }
                        if (!basic && entries.getOrNull(index + 1) == first && first != null) NDivider()
                    }
                }
                if (basic) row()
                else if (reduced) { if (expanded) row() }
                else AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(tween(230), expandFrom = Alignment.Top) + fadeIn(tween(145, 40)),
                    exit = shrinkVertically(tween(182), shrinkTowards = Alignment.Top) + fadeOut(tween(110)),
                ) { row() }
            }
            if (opening != null) {
                val tones = currentNativeSemanticTones()
                val shape = RoundedCornerShape(16.dp)
                val range = "${AcademicClock.clock(opening.start)}–${AcademicClock.clock(opening.end)}"
                Spacer(Modifier.height(9.dp))
                Row(
                    Modifier.fillMaxWidth()
                        .nativeCardAction({ onPlan(opening) }, shape = shape)
                        .background(tones.soft, shape).heightIn(min = 48.dp)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    NativeIcon("plus", tones.softInk, size = 16.dp)
                    if (LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale < 285f) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            NText("安排半小时", 13, bold = true, color = tones.softInk)
                            NText(range, 13, color = tones.softInk, tabularNums = true)
                        }
                    } else {
                        NText("安排半小时", 13, bold = true, color = tones.softInk, modifier = Modifier.weight(1f))
                        NText(range, 13, color = tones.softInk, tabularNums = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayScheduleRow(entry: TodayEntry, minute: Int, onTap: () -> Unit) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val past = !entry.remainingAt(minute)
    val live = entry.start != null && entry.end != null && minute in entry.start until entry.end
    val stacked = LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale < 251f
    val mark = when {
        past -> c.muted
        entry.course != null -> academicCourseColor(entry.course.course.hue)
        entry.kind == TodayKind.EXAM || entry.kind == TodayKind.DEADLINE -> tones.amber
        else -> c.brand
    }
    Row(
        Modifier.fillMaxWidth().nativeCardAction(onTap, shape = RoundedCornerShape(12.dp))
            .semantics(mergeDescendants = true) {}.padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!stacked) Column(Modifier.widthIn(min = 49.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            NText(entry.start?.let(AcademicClock::clock) ?: "全天", 15, bold = true,
                color = if (past) c.muted else c.ink, tabularNums = true)
            val end = when {
                entry.end != null -> AcademicClock.clock(entry.end)
                entry.kind == TodayKind.DEADLINE -> "截止"
                entry.kind == TodayKind.EXAM -> "考试"
                else -> ""
            }
            if (end.isNotEmpty()) NText(end, 12, muted = true, tabularNums = true)
        }
        Box(Modifier.width(3.dp).height(35.dp).background(mark, Capsule()))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (stacked) {
                val time = entry.start?.let(AcademicClock::clock) ?: "全天"
                val range = entry.end?.let { "$time–${AcademicClock.clock(it)}" } ?: time
                NText(range, 13, bold = true, muted = past, tabularNums = true)
            }
            NText(entry.title, 15, bold = true, muted = past, maxLines = 2)
            val label = when {
                entry.kind == TodayKind.EXAM -> "考试"
                stacked && entry.kind == TodayKind.DEADLINE -> "截止"
                live -> "进行中"
                entry.detail.isEmpty() && entry.kind == TodayKind.PERSONAL -> "个人事项"
                else -> ""
            }
            val detail = listOf(label, entry.detail).filter { it.isNotBlank() }.joinToString(" · ")
            if (detail.isNotBlank()) NText(detail, 12, muted = true, maxLines = 2)
        }
        NativeIcon("chevron-right", c.muted, size = 15.dp)
    }
}

package com.stuassistant.app.nativeapp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 「校园 · 常用」只读取本地校历与示例通知。 */
@Composable
internal fun CampusPreviewOverview(now: AcademicMoment, latest: List<AcademicNotice>, onSection: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CampusOverviewHeader(now, onSection)
        LatestCampusNotices(latest) { onSection("notices") }
    }
}

/** The production and offline versions share only the local academic calendar and navigation. */
@Composable
internal fun CampusOverviewHeader(now: AcademicMoment, onSection: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SemesterCard(now) { onSection("calendar") }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val slot = (maxWidth - 10.dp) / 2
            val scale = LocalDensity.current.fontScale
            val verticalIcon = slot < 58.dp + 58.dp * scale
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OverviewEntry("grid", "生活服务", verticalIcon, Modifier.weight(1f)) { onSection("life") }
                OverviewEntry("bell", "通知检索", verticalIcon, Modifier.weight(1f)) { onSection("notices") }
            }
        }
    }
}

@Composable
private fun LatestCampusNotices(latest: List<AcademicNotice>, openAll: () -> Unit) {
    val c = LocalNativeColors.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            NText("最新通知", 17, bold = true, modifier = Modifier.weight(1f))
            Row(
                Modifier
                    .nativeCardAction(openAll)
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                NText("全部通知", 13, bold = true, color = c.brand)
                NativeIcon("chevron-right", c.brand, size = 14.dp)
            }
        }
        Column(Modifier.fillMaxWidth().nativeGlassCard(20).padding(horizontal = 14.dp, vertical = 4.dp)) {
            if (latest.isEmpty()) NText("暂无校园通知", 14, muted = true, modifier = Modifier.padding(vertical = 12.dp))
            latest.forEachIndexed { index, notice ->
                if (index > 0) NDivider()
                val date = notice.publishedMs?.let { AcademicClock.monthDay(AcademicClock.moment(it).date) }
                val source = notice.section.ifBlank { AcademicRecords.source(notice.source) }
                Column(
                    Modifier.fillMaxWidth().nativeCardAction(openAll).heightIn(min = 48.dp).padding(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    NText(notice.title, 14, bold = true)
                    NText(listOfNotNull(source, date).joinToString(" · "), 12, muted = true, tabularNums = true)
                }
            }
        }
    }
}

private class SemesterSnapshot(
    val term: AcademicTerm,
    /** 不在学期内（含寒暑假）时为 null。 */
    val week: Int?,
    val headline: String,
    val phaseLabel: String?,
    val status: AcademicDayStatus,
    /** 以今天计入的本学期已过天数，未开学为 0。 */
    val elapsedDays: Int,
    val closureWeeks: Set<Int>,
    val nextLabel: String?,
    val nextDate: String,
    val nextDays: Int,
)

private fun semesterSnapshot(date: String): SemesterSnapshot {
    val today = LocalDate.parse(date)
    fun daysFromToday(to: String) = ChronoUnit.DAYS.between(today, LocalDate.parse(to)).toInt()

    // 寒暑假可能与学期最后一周的周末重叠，假期优先。
    val vacation = AcademicCalendar.terms.map { it.after }.firstOrNull { date >= it.from && date <= it.to }
    val position = if (vacation == null) AcademicCalendar.position(date) else null
    val term = position?.term
        ?: AcademicCalendar.terms.firstOrNull { it.week1Monday > date }
        ?: AcademicCalendar.terms.last()
    val headline = when {
        position != null -> "第 ${position.week} 周"
        vacation != null -> vacation.label
        date < term.week1Monday -> "开学前"
        else -> "暂无校历"
    }

    val termStarts = AcademicCalendar.terms.map {
        it.week1Monday to "${if (it.id.endsWith("1")) "秋季" else "春季"}学期开始"
    }
    val events = AcademicCalendar.milestones(date, Int.MAX_VALUE).map { it.from to it.label }
    val next = (events + termStarts).filter { it.first > date }.minByOrNull { it.first }

    val closureWeeks = (1..term.totalWeeks).filter { week ->
        val from = AcademicCalendar.monday(term, week)
        val to = AcademicCalendar.dateOf(term, week, 7)
        term.closures.any { it.from <= to && it.to >= from }
    }.toSet()

    return SemesterSnapshot(
        term = term,
        week = position?.week,
        headline = headline,
        phaseLabel = position?.phase?.label,
        status = if (vacation == null) AcademicCalendar.status(date) else AcademicDayStatus("outside"),
        elapsedDays = (1 - daysFromToday(term.week1Monday)).coerceIn(0, term.totalWeeks * 7),
        closureWeeks = closureWeeks,
        nextLabel = next?.second,
        nextDate = next?.first.orEmpty(),
        nextDays = next?.let { daysFromToday(it.first) } ?: 0,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SemesterCard(now: AcademicMoment, onOpen: () -> Unit) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val data = remember(now.date) { semesterSnapshot(now.date) }
    val shape = RoundedRectangle(22.dp)
    val closed = data.status.kind == "closed"
    val makeup = data.status.kind == "makeup"
    val nextWhen = if (data.nextLabel == null) "" else
        "${AcademicClock.monthDay(data.nextDate)} ${AcademicClock.weekdayText(AcademicClock.weekday(data.nextDate))}"
    val spoken = buildString {
        append("${AcademicClock.monthDay(now.date)}，学期进度，${data.term.label}，${data.headline}")
        data.week?.let { append("，共 ${data.term.totalWeeks} 周") }
        data.phaseLabel?.let { append("，$it") }
        if (closed) append("，${data.status.label}")
        if (makeup) append("，${data.status.note}")
        if (data.nextLabel != null) {
            append("。${data.nextLabel}在$nextWhen，还有 ${data.nextDays} 天")
        } else {
            append("。暂无后续校历节点")
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .campusStack(c.brand, 22)
            .nativeCardAction(onOpen, shape = shape)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                role = Role.Button
                onClick(label = "打开校历") { onOpen(); true }
            }
            .nativeGlassCard(22)
            .lightTrace(data.week, shape),
    ) {
        val textWidth = (maxWidth - 28.dp) / LocalDensity.current.fontScale
        val narrow = textWidth < 172.dp
        val termName = if (textWidth < 210.dp) data.term.label.replace(" 学年 ", " · ") else data.term.label
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .clearAndSetSemantics {},
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (narrow) NText(termName, 12, muted = true, tabularNums = true)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    if (!narrow) NText(termName, 12, muted = true)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        NText(
                            data.headline, if (narrow) 22 else 26, bold = true, tabularNums = true,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        data.phaseLabel?.let {
                            NTag(it, modifier = Modifier.align(Alignment.CenterVertically))
                        }
                        if (closed || makeup) {
                            NTag(
                                if (closed) data.status.label else "调休日",
                                color = tones.amber,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                        }
                    }
                }
                DateLeaf(now.date)
            }

            if (makeup) NText(data.status.note, 12, muted = true)

            WeekScale(data)

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                data.term.phases.forEach { phase ->
                    val phaseName = if (narrow) phase.label.removeSuffix("周") else phase.label
                    ScaleKey("$phaseName ${phase.from}–${phase.to}", phaseColor(phase.kind))
                }
                if (data.closureWeeks.isNotEmpty()) ScaleKey("含停课", c.muted)
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(c.border))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    NText(data.nextLabel ?: "暂无后续校历安排", 14, bold = true)
                    if (data.nextLabel != null) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            NText(nextWhen, 12, muted = true, tabularNums = true)
                            if (narrow) NText("${data.nextDays}天后", 12, bold = true, color = c.brand, tabularNums = true)
                        }
                    }
                }
                if (!narrow && data.nextLabel != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        NText("还有", 12, muted = true, modifier = Modifier.alignByBaseline())
                        NText(
                            data.nextDays.toString(), 24, bold = true, color = c.brand,
                            tabularNums = true, modifier = Modifier.alignByBaseline(),
                        )
                        NText("天", 12, muted = true, modifier = Modifier.alignByBaseline())
                    }
                }
                NativeIcon("chevron-right", c.muted, size = 16.dp)
            }
        }
    }
}

@Composable
private fun phaseColor(kind: String): Color = when (kind) {
    "practice" -> currentNativeSemanticTones().leaf
    "exam" -> currentNativeSemanticTones().amber
    else -> LocalNativeColors.current.brand
}

/** 每周一格的刻度：按阶段分组着色，本周加高并按已过天数自下而上填充。 */
@Composable
private fun WeekScale(data: SemesterSnapshot) {
    val c = LocalNativeColors.current
    val practice = phaseColor("practice")
    val teaching = phaseColor("teaching")
    val exam = phaseColor("exam")

    Canvas(Modifier.fillMaxWidth().height(30.dp)) {
        val weeks = data.term.totalWeeks
        val gap = 2.5.dp.toPx()
        val groupGap = 4.dp.toPx()
        val groups = data.term.phases.size - 1
        val cell = (size.width - gap * (weeks - 1) - groupGap * groups) / weeks
        if (cell <= 0f) return@Canvas
        val radius = CornerRadius(minOf(cell / 2f, 4.dp.toPx()))
        var x = 0f
        for (week in 1..weeks) {
            val kind = AcademicCalendar.phase(data.term, week)?.kind
            if (week > 1) {
                x += gap
                if (kind != AcademicCalendar.phase(data.term, week - 1)?.kind) x += groupGap
            }
            val color = when (kind) {
                "practice" -> practice
                "exam" -> exam
                else -> teaching
            }
            val current = week == data.week
            val top = if (current) 1.dp.toPx() else 5.dp.toPx()
            val height = if (current) 23.dp.toPx() else 16.dp.toPx()
            val filled = ((data.elapsedDays - (week - 1) * 7) / 7f).coerceIn(0f, 1f)
            drawRoundRect(color.copy(alpha = 0.18f), Offset(x, top), Size(cell, height), radius)
            if (filled > 0f) {
                val fill = height * filled
                drawRoundRect(
                    color.copy(alpha = if (current) 1f else 0.72f),
                    Offset(x, top + height - fill),
                    Size(cell, fill),
                    CornerRadius(radius.x, minOf(radius.y, fill / 2f)),
                )
            }
            if (current) {
                drawRoundRect(c.ink, Offset(x, top), Size(cell, height), radius, style = Stroke(1.25.dp.toPx()))
            }
            if (week in data.closureWeeks) {
                drawCircle(c.muted, radius = 1.75.dp.toPx(), center = Offset(x + cell / 2f, size.height - 2.dp.toPx()))
            }
            x += cell
        }
    }
}

@Composable
private fun ScaleKey(label: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(6.dp).background(color, RoundedRectangle(2.dp)))
        NText(label, 11, muted = true, tabularNums = true)
    }
}

/** 年鉴式日历页：尺寸随文字伸缩，装订环与书页只做静态绘制。 */
@Composable
private fun DateLeaf(date: String) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val day = remember(date) { LocalDate.parse(date) }
    Column(
        Modifier
            .widthIn(min = 52.dp)
            .drawBehind {
                val top = 4.dp.toPx()
                val radius = CornerRadius(10.dp.toPx())
                // 背后微微露出的下一页。
                drawRoundRect(
                    c.brand.copy(alpha = 0.16f),
                    Offset(4.dp.toPx(), top + 4.dp.toPx()),
                    Size(size.width - 8.dp.toPx(), size.height - top - 4.dp.toPx()),
                    radius,
                )
                drawRoundRect(tones.soft, Offset(0f, top), Size(size.width, size.height - top - 3.dp.toPx()), radius)
                listOf(0.3f, 0.7f).forEach { at ->
                    drawRoundRect(
                        c.brand,
                        Offset(size.width * at - 2.dp.toPx(), 0f),
                        Size(4.dp.toPx(), 10.dp.toPx()),
                        CornerRadius(2.dp.toPx()),
                    )
                }
            }
            .padding(start = 9.dp, end = 9.dp, top = 11.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NText("${day.monthValue}月", 11, color = tones.softInk)
        NText(day.dayOfMonth.toString(), 22, bold = true, color = tones.softInk, tabularNums = true)
    }
}

@Composable
private fun OverviewEntry(
    icon: String,
    title: String,
    verticalIcon: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val shape = RoundedRectangle(18.dp)
    Box(
        modifier
            .nativeCardAction(onOpen, shape = shape)
            .semantics(mergeDescendants = true) {
                contentDescription = title
                role = Role.Button
                onClick(label = "打开$title") { onOpen(); true }
            }
            .nativeGlassCard(18)
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (verticalIcon) {
            Column(
                Modifier.clearAndSetSemantics {},
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                NativeIcon(icon, c.brand, size = 21.dp)
                NText(title, 14, bold = true)
            }
        } else {
            Row(
                Modifier.clearAndSetSemantics {},
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(30.dp).background(tones.soft, RoundedRectangle(10.dp)),
                    contentAlignment = Alignment.Center,
                ) { NativeIcon(icon, c.brand, size = 18.dp) }
                NText(title, 14, bold = true)
            }
        }
    }
}

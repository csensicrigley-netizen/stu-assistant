package com.stuassistant.app.nativeapp

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.glass.liquidGlassThemeProgress

internal fun campusLightPhase(minute: Int): Int = when (minute) {
    in 330 until 540 -> 0
    in 540 until 990 -> 1
    in 990 until 1140 -> 2
    else -> 3
}

/** The last hour leading up to a class, then the class itself. Never imply
 * that tomorrow's class has started when comparing clock times across dates. */
internal fun campusWaterline(minute: Int, start: Int, end: Int): Float? = when {
    end <= start || minute < start - 60 || minute >= end -> null
    minute < start -> (minute - start + 60) / 60f
    else -> (minute - start).toFloat() / (end - start)
}

@Composable
private fun Modifier.lessonWaterline(fraction: Float?, tint: Color, reduced: Boolean): Modifier {
    if (fraction == null) return this
    val fill = animateFloatAsState(fraction, if (reduced) snap() else tween(320), label = "lesson-waterline")
    return drawWithCache {
        val thickness = 2.5.dp.toPx()
        val y = size.height - thickness / 2
        val stroke = Brush.horizontalGradient(listOf(tint.copy(alpha = .46f), tint))
        onDrawWithContent {
            drawContent()
            val tip = Offset(size.width * fill.value.coerceIn(0f, 1f), y)
            drawLine(tint.copy(alpha = .12f), Offset(0f, y), Offset(size.width, y), thickness)
            drawLine(stroke, Offset(0f, y), tip, thickness)
            drawCircle(tint, 3.dp.toPx(), tip)
            drawCircle(Color.White, 1.45.dp.toPx(), tip)
        }
    }
}

private data class CourseFocus(
    val lesson: AcademicBlock?,
    val later: AcademicNextClass?,
    val live: Boolean,
    val finished: Boolean,
    val status: AcademicDayStatus,
    val previous: AcademicBlock?,
    val exam: TodayExam?,
)

/** The illustration and time always occupy disjoint columns, even with enlarged type. */
@Composable
internal fun CampusTodayHero(
    current: AcademicBlock?,
    upcoming: AcademicBlock?,
    later: AcademicNextClass?,
    blocks: List<AcademicBlock>,
    minute: Int,
    status: AcademicDayStatus,
    upcomingExam: TodayExam?,
    onExam: () -> Unit,
    onOpen: (AcademicBlock, String?) -> Unit,
) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val night = liquidGlassThemeProgress()
    val dark = night >= .5f
    val glass = !isModernStyle(LocalNativeStyle.current)
    val phase = campusLightPhase(minute)
    val accent = when (phase) {
        0 -> lerp(c.brand, Color(0xFFFFAF70), .45f)
        2 -> lerp(c.brand, Color(0xFFFF874D), .48f)
        3 -> lerp(c.brand, Color(0xFF665FC8), .38f)
        else -> c.brand
    }
    val lesson = if (status.kind == "closed") null else current ?: upcoming
    val previous = if (current == null && lesson != null && lesson.location.isNotBlank()) {
        blocks.getOrNull(blocks.indexOf(lesson) - 1)?.takeIf {
            it.location.isNotBlank() && it.location != lesson.location && lesson.startMin - it.endMin in 0..30
        }
    } else null
    val target = CourseFocus(lesson, later, current != null, blocks.isNotEmpty(), status, previous, upcomingExam)
    val shape = RoundedRectangle(26.dp)
    val openable = lesson ?: later?.block
    val top = lerp(c.surface, accent, .032f + night * .043f)
    val horizon = lerp(c.surface, accent, .18f + night * .035f)
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .campusStack(accent, 26)
            .then(if (upcomingExam != null) Modifier.nativeCardAction(onExam, shape = shape)
            else if (openable != null) Modifier.nativeCardAction(
                { onOpen(openable, if (lesson == null) later?.date else null) }, shape = shape,
            ) else Modifier.semantics(mergeDescendants = true) {})
            .clip(shape)
            .background(Brush.linearGradient(listOf(top, lerp(top, horizon, .38f), horizon)))
            .lightTrace(openable?.key ?: upcomingExam?.exam?.id, shape)
            .then(if (glass) Modifier.campusGlassFinish(shape, c.surface, accent, night,
                elevated = true, tinted = true, edgeOnly = true)
            else Modifier.border(1.dp, c.border, shape)),
    ) {
        val fontScale = LocalDensity.current.fontScale
        // Width available per unit of text size: narrow screens and large type both shrink it.
        val textRoom = maxWidth / fontScale
        val compact = textRoom < 300.dp
        val tight = textRoom < 180.dp
        AnimatedContent(
            targetState = target,
            modifier = Modifier.fillMaxWidth(),
            contentKey = { listOf(it.lesson?.key, it.live, it.later?.date, it.later?.block?.key, it.status.kind, it.exam?.exam?.id) },
            transitionSpec = {
                if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
                else (fadeIn(tween(170, 55)) togetherWith fadeOut(tween(120)))
                    .using(SizeTransform { _, _ -> tween(210) })
            },
            label = "today-focus",
        ) { focus ->
            val block = focus.lesson ?: focus.later?.block
            val exam = focus.exam
            val examLive = exam != null && exam.days == 0 && minute >= exam.start
            val closed = focus.status.kind == "closed"
            val caption = when {
                examLive -> "考试进行中"
                exam != null && exam.days == 0 -> "今天考试 · ${AcademicClock.span(exam.start - minute)}后"
                exam != null -> "下一场考试"
                closed && !focus.status.label.endsWith("停课") -> "${focus.status.label} · 停课"
                closed -> focus.status.label
                focus.live && block != null -> "上课中 · 还剩 ${AcademicClock.span((block.endMin - minute).coerceIn(0, block.span))}"
                focus.lesson != null -> "下一节 · ${AcademicClock.span((focus.lesson.startMin - minute).coerceAtLeast(0))}后"
                focus.finished -> "今天的课已结束"
                else -> "今天没有课"
            }
            val periods = focus.lesson?.let { AcademicTimetable.periodsText(it.periods) }.orEmpty()
            val date = when {
                exam != null -> when (exam.days) {
                    0 -> "今天"
                    1 -> "明天"
                    else -> "${AcademicClock.monthDay(exam.exam.date.orEmpty())} · ${exam.days} 天后"
                }
                focus.lesson != null || focus.later == null -> ""
                focus.later.offset == 1 -> "明天"
                else -> "${AcademicClock.monthDay(focus.later.date)} · ${AcademicClock.weekdayText(focus.later.plan.weekday)}"
            }
            // Periods move into the detail view when space is short; the date of a later class stays.
            val dateLabel = if (date.isNotEmpty() && exam == null) "下次课 $date" else date
            val side = if (compact || (exam?.days == 0 && !examLive)) "" else dateLabel.ifEmpty { periods }
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 19.dp, end = 18.dp, top = 17.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val liveColor = when {
                        exam != null -> currentNativeSemanticTones().amber
                        focus.live -> currentNativeSemanticTones().leaf
                        else -> c.brand
                    }
                    Box(Modifier.size(14.dp).background(liveColor.copy(alpha = .14f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(7.dp).background(liveColor, CircleShape))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        NText(
                            if (tight) caption.replace(" · ", "\n") else caption,
                            13, bold = true, color = c.ink, tabularNums = true,
                        )
                        if (compact && dateLabel.isNotEmpty() && exam?.days != 0) {
                            NText(dateLabel, 12, muted = true, bold = true)
                        }
                    }
                    if (side.isNotEmpty()) NText(side, 12, muted = true, bold = true)
                }
                NText(
                    exam?.exam?.title ?: block?.course?.title ?: if (closed) "今天停课" else "接下来两周没有排课",
                    if (compact) 21 else 23, bold = true,
                    maxLines = 3,
                    modifier = Modifier.padding(start = 18.dp, end = 17.dp, top = 8.dp),
                )
                if (block == null && exam == null && closed) {
                    NText("接下来两周没有排课", 14, muted = true,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
                }
                val level = focus.lesson?.let { campusWaterline(minute, it.startMin, it.endMin) }
                Row(Modifier.fillMaxWidth().lessonWaterline(level, c.brand, reduced), verticalAlignment = Alignment.Bottom) {
                    if (block != null || exam != null) {
                        val largeType = fontScale > 1.35f
                        Column(
                            Modifier.padding(start = 18.dp, top = 6.dp, bottom = if (compact) 11.dp else 15.dp)
                                .widthIn(max = (150 * fontScale.coerceIn(1f, 1.4f)).dp),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            NTitle(
                                block?.start ?: AcademicClock.clock(checkNotNull(exam).start),
                                size = if (largeType) 28 else if (compact) 32 else 38,
                                lineHeight = if (largeType) 34f else if (compact) 38f else 43f,
                                maxLines = 1,
                            )
                            val end = block?.end ?: exam?.end?.let(AcademicClock::clock)
                            NText(end?.let { "至 $it" } ?: "开始考试", 15, muted = true, bold = true, tabularNums = true)
                        }
                    }
                    CampusTide(Modifier.weight(1f).height(if (compact) 88.dp else 100.dp), c.brand, dark, phase)
                }
                if (exam != null) {
                    Row(
                        Modifier.fillMaxWidth().background(c.surface.copy(alpha = .68f))
                            .padding(horizontal = 18.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        NativeIcon("pin", c.brand, size = 16.dp)
                        NText(exam.exam.location.ifBlank { "考场待定" }, 14, bold = true, modifier = Modifier.weight(1f))
                        if (exam.exam.seat.isNotBlank()) NText("座位 ${exam.exam.seat}", 13, muted = true)
                        NativeIcon("chevron-right", c.muted, size = 15.dp)
                    }
                }
                if (block != null) {
                    Column(
                        Modifier.fillMaxWidth().background(c.surface.copy(alpha = .68f))
                            .padding(horizontal = 18.dp, vertical = if (compact) 11.dp else 13.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            NativeIcon("pin", c.brand, size = 16.dp)
                            val name = block.location.ifBlank { "教室待定" }
                            // TalkBack hears the same details whether or not they fit on screen.
                            val spoken = listOf(
                                name,
                                block.teacher,
                                AcademicTimetable.periodsText(block.periods).takeIf { compact || date.isNotEmpty() }.orEmpty(),
                            ).filter { it.isNotBlank() }.joinToString("，")
                            NText(name, 14, bold = true,
                                modifier = Modifier.weight(1f).clearAndSetSemantics { text = AnnotatedString(spoken) })
                            if (!compact && block.teacher.isNotBlank()) {
                                // Already part of the location's description, so not announced twice.
                                NText(block.teacher, 13, muted = true, maxLines = 1,
                                    modifier = Modifier.widthIn(max = 92.dp).clearAndSetSemantics {})
                            }
                            NativeIcon("chevron-right", c.muted, size = 15.dp)
                        }
                        focus.previous?.let { prev ->
                            NText("换教室 · 上节在${prev.location}，课间${AcademicClock.span(block.startMin - prev.endMin)}", 12, muted = true)
                        }
                        if (focus.status.kind == "makeup" && focus.status.note.isNotBlank()) {
                            NText(focus.status.note, 12, muted = true)
                        }
                    }
                }
            }
        }
    }
}

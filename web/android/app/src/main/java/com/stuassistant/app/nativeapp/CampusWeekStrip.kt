package com.stuassistant.app.nativeapp

import androidx.compose.foundation.background

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlin.math.abs
import kotlin.math.max

private val WeekdayLabels = listOf("一", "二", "三", "四", "五", "六", "日")
private val CellCorner = 14.dp
private const val BeamMillis = 200
private const val MaxStretchCells = .6f

/** Use the actual mixed CJK/Latin typeface and Android's non-linear font scaling. */
internal fun TextMeasurer.weekLabelWidth(
    label: String,
    size: Float,
    weight: FontWeight = FontWeight.Normal,
): Int = measure(
    text = label,
    style = nativeTextStyle(Color.Unspecified, size, weight = weight, tabularNums = true),
    softWrap = false,
    maxLines = 1,
).size.width

/**
 * One leg of the selection beam, in cell units: cell i spans i..i+1.
 * The leading edge runs ahead of the trailing edge, so one progress value gives the liquid stretch.
 * A new leg starts from the current edges, which keeps an interrupted move continuous.
 */
private class BeamLeg(
    private val fromStart: Float,
    private val fromEnd: Float,
    val to: Int,
    initialProgress: Float,
) {
    val progress = Animatable(initialProgress)
    private val forward = to + .5f >= (fromStart + fromEnd) / 2f

    fun start(): Float = edge(fromStart, to.toFloat(), leading = !forward)

    fun end(): Float = edge(fromEnd, to + 1f, leading = forward)

    private fun edge(from: Float, target: Float, leading: Boolean): Float {
        val p = progress.value
        val rest = 1f - p
        val lead = 1f - rest * rest * rest
        val distance = abs(target - from)
        val fraction = when {
            leading -> lead
            distance == 0f -> 1f
            else -> max(p * p * (3f - 2f * p), lead - MaxStretchCells / distance)
        }
        return from + (target - from) * fraction
    }

    companion object {
        fun settled(index: Int) = BeamLeg(index.toFloat(), index + 1f, index, 1f)
    }
}

@Composable
internal fun CampusWeekStrip(
    plans: List<AcademicDayPlan>,
    selectedDay: Int,
    todayWeekday: Int?,
    examDays: Set<String?> = emptySet(),
    onSelectDay: (Int) -> Unit,
) {
    if (plans.isEmpty()) return

    val c = LocalNativeColors.current
    val tick = nSelectionFeedback()
    val reducedMotion = LocalLiquidGlassReducedMotion.current
    val count = plans.size
    val target = selectedDay - 1
    // Read only in the draw phase and the effect, so animation frames do not recompose.
    var leg by remember { mutableStateOf(BeamLeg.settled(target.coerceIn(0, count - 1))) }

    LaunchedEffect(target, reducedMotion) {
        if (target !in 0 until count) return@LaunchedEffect
        if (reducedMotion) {
            leg = BeamLeg.settled(target)
            return@LaunchedEffect
        }
        val current = leg
        val next = if (current.to == target) current else BeamLeg(current.start(), current.end(), target, 0f)
        leg = next
        next.progress.animateTo(1f, tween(BeamMillis, easing = LinearEasing))
    }

    // One press scale per day, shared by both layers so the selected cell also responds to touch.
    val interactions = remember(count) { List(count) { MutableInteractionSource() } }
    val pressModifiers = interactions.map { interaction ->
        val pressed by interaction.collectIsPressedAsState()
        Modifier.nativeScale(rememberPressScale(pressed, NativeMotion.PressCell))
    }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .nativeGlassCard(20)
            .padding(horizontal = 6.dp, vertical = 10.dp),
    ) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer(cacheSize = 4)
        val cellGap = if (maxWidth < 320.dp || density.fontScale > 1.15f) 2.dp else 4.dp
        val cellPx = (constraints.maxWidth - (count - 1) * with(density) { cellGap.roundToPx() }) / count
        // Reserve the inner outline even on unselected cells so selecting today never
        // changes the metrics. Both copies must also use the very same measured size.
        val digitBudget = cellPx - with(density) { 11.dp.roundToPx() }
        val dateSp = remember(measurer, digitBudget) {
            (16 downTo 10).firstOrNull {
                measurer.weekLabelWidth("88", it.toFloat(), FontWeight.SemiBold) <= digitBudget
            } ?: 10
        }
        // Base layer: resting colours, touch targets and accessibility.
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(cellGap),
        ) {
            plans.forEachIndexed { index, plan ->
                val day = index + 1
                DayTarget(
                    plan = plan,
                    dateSp = dateSp,
                    hasExam = plan.date in examDays,
                    index = index,
                    selected = selectedDay == day,
                    isToday = todayWeekday == day,
                    onClick = {
                        if (selectedDay != day) {
                            tick()
                            onSelectDay(day)
                        }
                    },
                    interaction = interactions[index],
                    pressModifier = pressModifiers[index],
                    modifier = Modifier.weight(1f),
                )
            }
        }
        // Inverted copy, visible only inside the beam, so text stays legible while the beam crosses it.
        Row(
            Modifier
                .matchParentSize()
                .clearAndSetSemantics {}
                .drawWithCache {
                    val path = Path()
                    val brush = Brush.verticalGradient(listOf(c.ink, lerp(c.ink, c.brand, .28f)))
                    val gap = cellGap.roundToPx().toFloat()
                    val pitch = (size.width + gap) / count
                    val corner = CornerRadius(CellCorner.toPx())
                    val squash = 4.dp.toPx()
                    onDrawWithContent {
                        if (target !in 0 until count) return@onDrawWithContent
                        val current = leg
                        val start = if (reducedMotion) target.toFloat() else current.start()
                        val end = if (reducedMotion) target + 1f else current.end()
                        val width = (end - start) * pitch - gap
                        val x = start * pitch
                        val left = if (layoutDirection == LayoutDirection.Rtl) size.width - x - width else x
                        val inset = (end - start - 1f).coerceIn(0f, MaxStretchCells) * squash
                        path.reset()
                        path.addRoundRect(RoundRect(left, inset, left + width, size.height - inset, corner))
                        // drawPath anti-aliases the rounded edge; clipPath alone would leave it jagged.
                        drawPath(path, brush)
                        clipPath(path) { this@onDrawWithContent.drawContent() }
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(cellGap),
        ) {
            plans.forEachIndexed { index, plan ->
                DayFace(
                    plan = plan,
                    dateSp = dateSp,
                    hasExam = plan.date in examDays,
                    index = index,
                    isToday = todayWeekday == index + 1,
                    inverted = true,
                    modifier = Modifier.weight(1f).then(pressModifiers[index]),
                )
            }
        }
    }
}

@Composable
private fun DayTarget(
    plan: AcademicDayPlan,
    dateSp: Int,
    hasExam: Boolean,
    index: Int,
    selected: Boolean,
    isToday: Boolean,
    onClick: () -> Unit,
    interaction: MutableInteractionSource,
    pressModifier: Modifier,
    modifier: Modifier,
) {
    val status = when {
        hasExam -> "有考试，${plan.blocks.size} 节课"
        plan.status.kind == "closed" -> "停课"
        plan.blocks.isEmpty() -> "没有课"
        else -> "${plan.blocks.size} 节课"
    }
    val description = buildString {
        if (isToday) append("今天，")
        append(AcademicClock.weekdayText(index + 1))
        append(' ')
        append(AcademicClock.slash(plan.date))
        append('，')
        append(status)
    }
    Box(
        modifier
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics { contentDescription = description },
    ) {
        DayFace(
            plan = plan,
            dateSp = dateSp,
            hasExam = hasExam,
            index = index,
            isToday = isToday,
            inverted = false,
            modifier = Modifier
                .fillMaxWidth()
                .then(pressModifier)
                .clearAndSetSemantics {},
        )
    }
}

/**
 * Today is an outline and selection is a solid fill, so the two stay distinct,
 * including when today is selected (the outline moves inside the beam).
 */
@Composable
private fun DayFace(
    plan: AcademicDayPlan,
    dateSp: Int,
    hasExam: Boolean,
    index: Int,
    isToday: Boolean,
    inverted: Boolean,
    modifier: Modifier,
) {
    val c = LocalNativeColors.current
    val date = plan.date.takeLast(2)
    val labelInk = when {
        inverted -> c.bg.copy(alpha = .82f)
        isToday -> c.brand
        else -> c.muted
    }
    val dateInk = when {
        inverted -> c.bg
        isToday -> c.brand
        else -> c.ink
    }
    Column(
        modifier
            .drawWithCache {
                val corner = CellCorner.toPx()
                val line = 1.5.dp.toPx()
                val inset = if (inverted) 3.dp.toPx() else line / 2f
                val ringColor = if (inverted) c.bg.copy(alpha = .6f) else c.brand.copy(alpha = .72f)
                val morning = Brush.verticalGradient(
                    listOf(c.brand.copy(alpha = .15f), c.brand.copy(alpha = .04f)),
                )
                onDrawBehind {
                    if (!isToday) return@onDrawBehind
                    if (!inverted) drawRoundRect(morning, cornerRadius = CornerRadius(corner))
                    drawRoundRect(
                        color = ringColor,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - inset * 2, size.height - inset * 2),
                        cornerRadius = CornerRadius(corner - inset),
                        style = Stroke(line),
                    )
                }
            }
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        NText(
            text = WeekdayLabels.getOrElse(index) { "" },
            size = minOf(11, dateSp - 1),
            bold = true,
            color = labelInk,
            maxLines = 1,
            softWrap = false,
            align = TextAlign.Center,
        )
        NText(
            text = date.toIntOrNull()?.toString() ?: date,
            size = dateSp,
            bold = true,
            color = dateInk,
            maxLines = 1,
            softWrap = false,
            align = TextAlign.Center,
            tabularNums = true,
        )
        Row(
            Modifier.height(6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasExam) {
                Box(Modifier.size(6.dp).background(if (inverted) c.bg else currentNativeSemanticTones().amber,
                    androidx.compose.foundation.shape.CircleShape))
            } else if (plan.status.kind == "closed") {
                ClosedMark(if (inverted) c.bg else c.danger)
            } else {
                plan.blocks.take(4).forEach { block ->
                    val courseColor = academicCourseColor(block.course.hue)
                    CourseBar(if (inverted) c.bg else courseColor)
                }
            }
        }
    }
}

@Composable
private fun CourseBar(color: Color) {
    Box(
        Modifier
            .size(width = 5.dp, height = 3.dp)
            .drawWithCache {
                val corner = CornerRadius(size.height / 2f)
                onDrawBehind { drawRoundRect(color, cornerRadius = corner) }
            },
    )
}

/** Hollow capsule with a slash: differs from course bars by shape as well as colour. */
@Composable
private fun ClosedMark(color: Color) {
    Box(
        Modifier
            .size(width = 14.dp, height = 6.dp)
            .drawWithCache {
                val line = 1.dp.toPx()
                val corner = CornerRadius(size.height / 2f)
                onDrawBehind {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(line / 2f, line / 2f),
                        size = Size(size.width - line, size.height - line),
                        cornerRadius = corner,
                        style = Stroke(line),
                    )
                    drawLine(
                        color = color,
                        start = Offset(size.width * .36f, size.height - line),
                        end = Offset(size.width * .64f, line),
                        strokeWidth = line,
                    )
                }
            },
    )
}

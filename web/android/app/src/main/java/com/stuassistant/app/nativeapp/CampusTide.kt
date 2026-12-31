package com.stuassistant.app.nativeapp

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import kotlin.math.min

/* 设计坐标系：164 × 115。1 个设计单位在默认尺寸下等于 1dp。 */
private const val TIDE_W = 164f
private const val TIDE_H = 115f
private const val TIDE_SHORE = 87f

/**
 * 「潮汐校园」：水库、远山、图书馆长廊、真理钟与倒影的静态矢量插画。
 *
 * 画面按比例缩放并贴右下角；容器更宽时，远山与水面向左延展并淡出。
 * 组件本身没有固定尺寸，调用方必须通过 [modifier] 给出宽高。
 *
 * @param dark 插画所在底色是否为深色（不一定等于系统主题）。
 * @param phase 0 清晨、1 白日、2 黄昏、3 夜景；其他值按 4 取模。
 */
@Composable
internal fun CampusTide(modifier: Modifier, accent: Color, dark: Boolean, phase: Int) {
    val time = phase.mod(4)
    val art = remember(accent, dark, time) {
        Modifier.drawWithCache {
            val scale = min(size.width / TIDE_W, size.height / TIDE_H)
            if (!(scale > 0f)) {
                onDrawBehind { }
            } else {
                val dx = size.width - TIDE_W * scale
                val dy = size.height - TIDE_H * scale
                val scene = CampusTideScene(-dx / scale, campusTideTones(accent, dark, time), time)
                onDrawBehind {
                    clipRect {
                        withTransform({
                            translate(dx, dy)
                            scale(scale, scale, Offset.Zero)
                        }) {
                            with(scene) { draw() }
                        }
                    }
                }
            }
        }
    }
    Box(modifier.then(art))
}

private class CampusTideTones(
    val warm: Color,
    val orb: Color,
    val farHill: Color,
    val nearHill: Color,
    val mist: Color,
    val water: Color,
    val deepWater: Color,
    val ripple: Color,
    val facade: Color,
    val shade: Color,
    val roof: Color,
    val glass: Color,
    val lamp: Color,
    val bell: Color,
    val leaf: Color,
    val bank: Color,
    val bird: Color,
)

private fun campusTideTones(accent: Color, dark: Boolean, phase: Int): CampusTideTones {
    val warm = when (phase) {
        0 -> Color(0xFFF2B49A)
        1 -> Color(0xFFF1C576)
        2 -> Color(0xFFF08F6A)
        else -> Color(0xFFF3D8A0)
    }
    // 远山随时段染色：清晨与黄昏偏暖，白日和夜景保持主题色。
    val warmth = when (phase) {
        0 -> 0.34f
        2 -> 0.46f
        else -> 0.06f
    }
    val night = phase == 3
    val navy = Color(0xFF14233C)
    val ink = Color(0xFF17243D)
    val hill = lerp(accent, warm, warmth)
    val leaf = lerp(accent, Color(0xFF4E9C80), 0.48f)

    return if (dark) {
        // 立面亮度有意压低，避免与卡片上的白色文字争夺注意力。
        val facade = lerp(if (night) Color(0xFF6C7FA3) else Color(0xFFB4C4DE), accent, 0.18f)
        CampusTideTones(
            warm = warm,
            orb = warm,
            farHill = hill.copy(alpha = if (night) 0.18f else 0.27f),
            nearHill = lerp(navy, hill, 0.55f).copy(alpha = 0.72f),
            mist = Color.White.copy(alpha = 0.08f),
            water = accent.copy(alpha = if (night) 0.20f else 0.28f),
            deepWater = lerp(navy, accent, 0.30f).copy(alpha = 0.62f),
            ripple = Color.White.copy(alpha = 0.24f),
            facade = facade,
            shade = lerp(facade, navy, 0.34f),
            roof = lerp(facade, Color.White, if (night) 0.16f else 0.40f),
            glass = lerp(navy, accent, if (night) 0.18f else 0.38f),
            lamp = Color(0xFFFFD391),
            bell = lerp(Color(0xFFE2AE62), warm, 0.30f),
            leaf = lerp(leaf, navy, 0.28f),
            bank = lerp(Color(0xFF0D192D), accent, 0.26f),
            bird = Color(0xFFDCE6F6).copy(alpha = if (night) 0.48f else 0.78f),
        )
    } else {
        val roof = lerp(accent, ink, 0.40f)
        CampusTideTones(
            warm = warm,
            orb = if (night) lerp(accent, ink, 0.20f) else lerp(warm, Color(0xFFE59A45), 0.20f),
            farHill = hill.copy(alpha = if (night) 0.22f else 0.18f),
            nearHill = hill.copy(alpha = if (night) 0.38f else 0.29f),
            mist = Color.White.copy(alpha = 0.72f),
            water = accent.copy(alpha = if (night) 0.22f else 0.16f),
            deepWater = accent.copy(alpha = 0.16f),
            ripple = lerp(accent, ink, 0.12f).copy(alpha = 0.36f),
            facade = lerp(Color.White, accent, if (night) 0.30f else 0.13f),
            shade = lerp(Color.White, accent, if (night) 0.52f else 0.34f),
            roof = roof,
            glass = lerp(accent, ink, if (night) 0.62f else 0.28f),
            lamp = Color(0xFFFFCB7D),
            bell = lerp(Color(0xFFBE7D35), warm, 0.18f),
            leaf = lerp(leaf, Color.White, 0.10f),
            bank = lerp(accent, ink, 0.34f),
            bird = roof.copy(alpha = 0.78f),
        )
    }
}

/** 一次尺寸/配色对应一个实例：路径与渐变在此缓存，绘制阶段只读。 */
private class CampusTideScene(
    private val left: Float,
    private val tones: CampusTideTones,
    private val phase: Int,
) {
    private val orbCenter = when (phase) {
        0 -> Offset(66f, 48f)
        1 -> Offset(114f, 24f)
        2 -> Offset(80f, 46f)
        else -> Offset(116f, 24f)
    }
    private val orbRadius = when (phase) {
        0 -> 11f
        1 -> 9.5f
        2 -> 14f
        else -> 8f
    }
    // Keep the feathered edge inside the art column at every time of day.
    private val haloRadius = min(orbRadius * 3.8f, orbCenter.y)
    private val halo = Brush.radialGradient(
        0f to tones.warm.copy(alpha = .68f),
        .43f to tones.warm.copy(alpha = .24f),
        1f to tones.warm.copy(alpha = 0f),
        center = orbCenter,
        radius = haloRadius,
    )

    /** 弯月：从圆盘中减去一个偏右上的圆。 */
    private val crescent: Path? = if (phase != 3) null else Path().apply {
        val disc = Path().apply { addOval(Rect(orbCenter, orbRadius)) }
        val bite = Path().apply {
            addOval(Rect(orbCenter + Offset(4.2f, -2.8f), orbRadius * 0.9f))
        }
        op(disc, bite, PathOperation.Difference)
    }

    private val clouds = Path().apply {
        moveTo(9f, 48f)
        cubicTo(23f, 46f, 29f, 45f, 42f, 46f)
        cubicTo(45f, 41f, 54f, 40f, 59f, 46f)
        lineTo(85f, 47f)
        cubicTo(68f, 48f, 32f, 50f, 9f, 48f)
        close()
        moveTo(124f, 33f)
        cubicTo(136f, 32f, 141f, 33f, 144f, 30f)
        cubicTo(151f, 24f, 154f, 29f, 164f, 30f)
        lineTo(164f, 34f)
        close()
    }
    private val cloudLight = fade(tones.mist, 94f)
    private val reflectionGlow = Brush.radialGradient(
        colors = listOf(tones.warm.copy(alpha = .45f), tones.warm.copy(alpha = 0f)),
        center = Offset(orbCenter.x, 92f), radius = 18f,
    )
    private val farRidge = Path().apply {
        moveTo(left, TIDE_SHORE)
        lineTo(left, 77f)
        cubicTo(left * 0.5f + 10f, 75f, 24f, 71f, 40f, 62f)
        cubicTo(50f, 56f, 57f, 50f, 68f, 51f)
        cubicTo(80f, 53f, 89f, 66f, 102f, 62f)
        cubicTo(117f, 57f, 126f, 37f, 140f, 38f)
        cubicTo(150f, 39f, 156f, 48f, TIDE_W, 50f)
        lineTo(TIDE_W, TIDE_SHORE)
        close()
    }
    private val nearRidge = Path().apply {
        moveTo(left, TIDE_SHORE)
        lineTo(left, 84f)
        cubicTo(left * 0.5f + 10f, 83f, 32f, 66f, 52f, 68f)
        cubicTo(67f, 69f, 77f, 80f, 94f, 76f)
        cubicTo(112f, 72f, 128f, 60f, 146f, 63f)
        cubicTo(154f, 64f, 159f, 70f, TIDE_W, 68f)
        lineTo(TIDE_W, TIDE_SHORE)
        close()
    }
    private val lowTide = Path().apply {
        moveTo(left, 106f)
        cubicTo(left * 0.5f + 20f, 101f, 48f, 109f, 82f, 105f)
        cubicTo(112f, 101f, 136f, 110f, TIDE_W, 104f)
        lineTo(TIDE_W, TIDE_H)
        lineTo(left, TIDE_H)
        close()
    }
    private val bank = Path().apply {
        moveTo(92f, TIDE_H)
        cubicTo(108f, 108f, 128f, 110f, 142f, 104f)
        cubicTo(150f, 100f, 157f, 99f, TIDE_W, 99f)
        lineTo(TIDE_W, TIDE_H)
        close()
    }
    private val bell = Path().apply {
        moveTo(146.4f, 72f)
        cubicTo(146.4f, 67f, 153.6f, 67f, 153.6f, 72f)
        lineTo(154.3f, 78.5f)
        quadraticTo(154.7f, 80.8f, 156f, 82.5f)
        lineTo(144f, 82.5f)
        quadraticTo(145.3f, 80.8f, 145.7f, 78.5f)
        close()
    }
    private val birds = Path().apply {
        bird(45f, 34f, 4.6f)
        bird(58f, 25f, 3.5f)
        bird(68f, 34f, 2.8f)
    }
    private val birdStroke = Stroke(width = 1.15f, cap = StrokeCap.Round)

    private val farBrush = fade(tones.farHill, 66f)
    private val nearBrush = fade(tones.nearHill, 72f)
    private val mistBrush = fade(tones.mist, 76f)
    private val waterBrush = fade(tones.water, 74f)
    private val deepBrush = fade(tones.deepWater, 100f)
    private val damBrush = Brush.horizontalGradient(
        0f to tones.shade.copy(alpha = 0f),
        1f to tones.shade,
        startX = 22f,
        endX = 58f,
    )

    /** 从画面左缘的全透明过渡到 [end] 处的目标色，无需离屏图层。 */
    private fun fade(color: Color, end: Float): Brush = Brush.horizontalGradient(
        0f to color.copy(alpha = 0f),
        1f to color,
        startX = left,
        endX = end,
    )

    private fun Path.bird(x: Float, y: Float, half: Float) {
        moveTo(x - half, y - half * 0.12f)
        quadraticTo(x - half * 0.45f, y - half * 0.65f, x, y)
        quadraticTo(x + half * 0.45f, y - half * 0.65f, x + half, y - half * 0.12f)
    }

    fun DrawScope.draw() {
        sky()
        landscape()
        water()
        dam()
        trees()
        library()
        truthBell()
        foreground()
    }

    private fun DrawScope.sky() {
        drawCircle(halo, radius = haloRadius, center = orbCenter)
        val moon = crescent
        if (moon == null) {
            drawCircle(tones.orb, radius = orbRadius, center = orbCenter)
            drawPath(clouds, cloudLight, alpha = .78f)
        } else {
            drawPath(moon, tones.orb)
            star(52f, 17f, 1.0f)
            star(78f, 30f, 0.7f)
            star(94f, 12f, 0.9f)
            star(141f, 16f, 0.65f)
            star(153f, 32f, 0.9f)
        }
        if (moon == null) drawPath(birds, tones.bird, style = birdStroke)
    }

    private fun DrawScope.star(x: Float, y: Float, radius: Float) {
        drawCircle(tones.orb.copy(alpha = 0.72f), radius = radius, center = Offset(x, y))
    }

    private fun DrawScope.landscape() {
        drawPath(farRidge, farBrush)
        drawRoundRect(mistBrush, Offset(left, 65f), Size(112f - left, 2.4f), CornerRadius(1.2f))
        drawPath(nearRidge, nearBrush)
        drawRoundRect(mistBrush, Offset(left, 77f), Size(84f - left, 2f), CornerRadius(1f))
    }

    private fun DrawScope.water() {
        drawRect(waterBrush, Offset(left, TIDE_SHORE), Size(TIDE_W - left, TIDE_H - TIDE_SHORE))

        drawRect(reflectionGlow, Offset(orbCenter.x - 18f, TIDE_SHORE), Size(36f, TIDE_H - TIDE_SHORE))
        reflection(orbCenter.x - 2f, 92f, orbRadius * .95f, Color.White, .70f)
        reflection(orbCenter.x + 3f, 97f, orbRadius * .55f, Color.White, .53f)
        // 日月倒影：宽窄交替的横条。
        reflection(orbCenter.x, 90f, orbRadius * 1.7f, tones.orb, 0.46f)
        reflection(orbCenter.x + 1.5f, 94.5f, orbRadius * 1.1f, tones.orb, 0.36f)
        reflection(orbCenter.x - 1f, 99f, orbRadius * 1.35f, tones.orb, 0.27f)
        reflection(orbCenter.x + 1f, 104f, orbRadius * 0.65f, tones.orb, 0.20f)

        // 长廊倒影：檐板一道横线，立柱向下渐短。
        slab(tones.facade.copy(alpha = 0.30f), 70f, 89f, 136f, 90.6f)
        for (i in 0 until 9) {
            val x = 71f + i * 7.75f
            val length = if (i % 2 == 0) 8.5f else 5f
            slab(tones.facade.copy(alpha = 0.18f), x, 91.5f, x + 1.8f, 91.5f + length)
        }

        reflection(150f, 94.5f, 12f, tones.bell, 0.55f)
        reflection(150f, 98f, 8f, tones.bell, 0.36f)

        ripple(30f, 93f, 46f)
        ripple(52f, 99f, 63f)
        ripple(96f, 103f, 110f)
        drawPath(lowTide, deepBrush)
        ripple(58f, 110f, 78f)
    }

    private fun DrawScope.reflection(x: Float, y: Float, width: Float, color: Color, alpha: Float) {
        drawLine(
            color.copy(alpha = alpha),
            start = Offset(x - width / 2f, y),
            end = Offset(x + width / 2f, y),
            strokeWidth = 1.4f,
            cap = StrokeCap.Round,
        )
    }

    private fun DrawScope.ripple(from: Float, y: Float, to: Float) {
        drawLine(tones.ripple, Offset(from, y), Offset(to, y), strokeWidth = 0.8f, cap = StrokeCap.Round)
    }

    /** 水库大坝：压顶线与一排泄水孔。 */
    private fun DrawScope.dam() {
        drawRect(damBrush, Offset(22f, 82.5f), Size(46f, TIDE_SHORE - 82.5f))
        slab(tones.roof.copy(alpha = 0.55f), 42f, 81.5f, 68f, 82.8f)
        for (i in 0 until 4) {
            val x = 45f + i * 5.6f
            drawRoundRect(tones.glass.copy(alpha = 0.72f), Offset(x, 83.8f), Size(2.6f, 3.2f), CornerRadius(1.3f))
        }
    }

    private fun DrawScope.trees() {
        tree(59f, 77f, 5.2f)
        tree(65.5f, 74f, 6.2f)
    }

    private fun DrawScope.tree(x: Float, y: Float, radius: Float) {
        drawLine(tones.leaf, Offset(x, y), Offset(x, TIDE_SHORE), strokeWidth = 1.2f)
        drawCircle(tones.leaf, radius = radius, center = Offset(x, y))
    }

    /** 图书馆：出挑屋盖、横向长窗与九柱长廊。 */
    private fun DrawScope.library() {
        // 上层体量与左侧楼梯间。
        slab(tones.shade, 80f, 56f, 91f, 67f)
        slab(tones.glass, 84.5f, 59f, 86.5f, 66.5f)
        slab(tones.facade, 91f, 53f, 132f, 67f)
        slab(tones.glass, 95f, 56.5f, 128f, 63f)
        for (i in 1..4) {
            val x = 95f + i * 6.6f
            slab(tones.facade, x - 0.6f, 56.5f, x + 0.6f, 63f)
        }
        slab(tones.roof, 87f, 50f, 136f, 53.2f)

        // 长廊：玻璃后退一层，立柱在前；黄昏隔间亮灯，夜景多数亮灯。
        slab(tones.glass, 70f, 70f, 136f, 83f)
        for (i in 0 until 8) {
            val lit = (phase == 2 && i % 2 == 1) || (phase == 3 && i != 2 && i != 5)
            if (lit) {
                val x = 73.8f + i * 7.75f
                slab(tones.lamp.copy(alpha = 0.90f), x, 74f, x + 4f, 83f)
            }
        }
        for (i in 0 until 9) {
            val x = 71f + i * 7.75f
            slab(tones.facade, x, 70f, x + 1.8f, 83f)
        }
        slab(tones.roof, 66f, 66f, 140f, 70f)
        slab(tones.shade, 70f, 70f, 136f, 71.4f)

        // 两级台基落到水岸。
        slab(tones.facade, 68f, 83f, 137f, 85f)
        slab(tones.shade, 65f, 85f, 140f, TIDE_SHORE + 0.4f)
    }

    /** 真理钟（抽象化）：双柱钟架、悬钟与基座。 */
    private fun DrawScope.truthBell() {
        slab(tones.shade, 138f, 88f, 162f, 91.5f)
        slab(tones.facade, 140f, 86f, 160f, 88f)
        slab(tones.roof, 141.3f, 63f, 143.5f, 86f)
        slab(tones.roof, 156.5f, 63f, 158.7f, 86f)
        slab(tones.facade, 143f, 57.5f, 157f, 60f)
        slab(tones.roof, 138f, 60f, 162f, 63.6f)
        drawLine(tones.bell, Offset(150f, 63.6f), Offset(150f, 69f), strokeWidth = 1.5f)
        drawPath(bell, tones.bell)
        slab(tones.roof.copy(alpha = 0.55f), 145.6f, 78.6f, 154.4f, 79.8f)
        drawCircle(tones.bell, radius = 1.6f, center = Offset(150f, 83.6f))
    }

    private fun DrawScope.foreground() {
        drawPath(bank, tones.bank)
        drawCircle(tones.leaf, radius = 4.8f, center = Offset(152f, 100f))
        drawCircle(tones.leaf, radius = 3.4f, center = Offset(145.5f, 103f))
        drawLine(
            tones.warm.copy(alpha = 0.62f),
            start = Offset(116f, 111f),
            end = Offset(134f, 109.5f),
            strokeWidth = 0.9f,
            cap = StrokeCap.Round,
        )
    }

    private fun DrawScope.slab(color: Color, l: Float, t: Float, r: Float, b: Float) {
        drawRect(color, topLeft = Offset(l, t), size = Size(r - l, b - t))
    }
}

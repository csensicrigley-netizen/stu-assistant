package com.stuassistant.app.nativeapp

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Saturate the edge early, so the body of a fling only repositions list content. */
internal fun edgeCoverage(scrollPx: Float, activationPx: Float): Float =
    (scrollPx / activationPx.coerceAtLeast(1f)).coerceIn(0f, 1f)

@Composable
internal fun Modifier.nativeTopSoftEdge(scroll: ScrollState, depth: Dp = 36.dp): Modifier =
    nativeTopSoftEdge(depth) { scroll.value.toFloat() }

@Composable
internal fun Modifier.nativeTopSoftEdge(scroll: LazyListState, depth: Dp = 36.dp): Modifier =
    nativeTopSoftEdge(depth) {
        if (scroll.firstVisibleItemIndex > 0) Float.POSITIVE_INFINITY else scroll.firstVisibleItemScrollOffset.toFloat()
    }

/** Only paint the short band above the list. Never read back or filter the viewport. */
@Composable
private fun Modifier.nativeTopSoftEdge(depth: Dp, scrollOffsetPx: () -> Float): Modifier {
    val paper = LocalNativeColors.current.bg
    val activation = with(LocalDensity.current) { 24.dp.toPx() }
    val amount = remember(scrollOffsetPx, activation) {
        derivedStateOf { edgeCoverage(scrollOffsetPx(), activation) }
    }
    return clipToBounds().drawWithCache {
        val band = depth.toPx().coerceIn(0f, size.height * .25f)
        val fade = Brush.verticalGradient(
            0f to paper, .18f to paper.copy(alpha = .84f), .5f to paper.copy(alpha = .28f),
            1f to paper.copy(alpha = 0f), endY = band.coerceAtLeast(1f),
        )
        val strip = Size(size.width, band)
        onDrawWithContent {
            drawContent()
            if (band > 0f && amount.value > 0f) drawRect(fade, size = strip, alpha = amount.value)
        }
    }
}

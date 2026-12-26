package com.stuassistant.app.nativeapp

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeItemsHeaderMetricsTest {
    @Test fun dateAndWeekMarkersHaveRoomAtLargeFontSizes() {
        for (scale in listOf(1f, 1.3f, 1.5f, 1.8f, 2f)) {
            val metrics = ItemsHeaderMetrics(scale)
            assertTrue(metrics.weekHeight >= (30f * scale + 5f + 8f).dp)
            assertTrue(metrics.columnHeight >= (14f * scale + 8f).dp)
            assertTrue(metrics.actionHeight <= metrics.titleHeight)
        }
    }

    @Test fun narrowScreensKeepTheDateAndBadgeRowsClearOfToolbarActions() {
        val default = ItemsHeaderMetrics(1f)
        assertEquals(0.dp, default.dateRowHeight(390.dp))
        assertEquals(42.dp, default.scopeHeight(390.dp))
        for ((width, scale) in listOf(320 to 1.3f, 360 to 1.5f, 320 to 2f)) {
            val metrics = ItemsHeaderMetrics(scale)
            assertTrue(metrics.dateRowHeight(width.dp) >= (16f * scale + 8f).dp)
        }
        assertTrue(ItemsHeaderMetrics(2f).scopeHeight(320.dp) >= 68.dp)
    }

    @Test fun narrowCardsCanShowFullTimeRangesAboveTheirTitles() {
        assertFalse(itemsTimeAboveTitle(390, 1f))
        assertFalse(itemsTimeAboveTitle(360, 1.5f))
        assertTrue(itemsTimeAboveTitle(320, 1.5f))
        assertTrue(itemsTimeAboveTitle(320, 2f))
        assertTrue(itemsTimeAboveTitle(360, 2f))
    }
}

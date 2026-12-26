package com.stuassistant.app.nativeapp

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeDialogMotionTest {
    private fun entry(
        parent: NativeSheetEntry? = null,
        onDismiss: () -> Unit = {},
        onExit: () -> Unit = {},
    ): NativeSheetEntry {
        val body: @Composable ColumnScope.() -> Unit = {}
        return NativeSheetEntry(
            mutableStateOf("Test"), mutableStateOf(onDismiss), mutableStateOf(body), parent,
            exited = mutableStateOf(onExit),
        )
    }

    @Test fun interruptedEntranceOnlySpendsTimeOnTheVisiblePart() {
        for (centered in listOf(false, true)) {
            val full = if (centered) 260 else 190
            assertEquals(0, modalExitMillis(centered, 0f, 0f, reduced = false))
            assertEquals(0, modalExitMillis(centered, 1f, 1f, reduced = true))
            assertEquals(full, modalExitMillis(centered, 1f, 1f, reduced = false))
            assertEquals(full / 2, modalExitMillis(centered, .5f, .25f, reduced = false))
            assertEquals(full / 2, modalExitMillis(centered, .1f, .5f, reduced = false))
            val durations = (0..100).map { modalExitMillis(centered, it / 100f, 0f, reduced = false) }
            assertTrue(durations.zipWithNext().all { (before, after) -> before <= after })
        }
    }

    @Test fun reducedMotionAndCloseBeforeFirstFrameNeedNoFrameClock() = runBlocking {
        for (centered in listOf(false, true)) {
            val motion = NativeDialogMotion(centered)
            motion.exit(reduced = false)
            assertEquals(0f, motion.scrim.value, 0f)
            motion.enter(reduced = true)
            assertEquals(1f, motion.arrival.value, 0f)
            assertEquals(1f, motion.opacity.value, 0f)
            assertEquals(1f, motion.scrim.value, 0f)
            motion.exit(reduced = true)
            assertEquals(0f, if (centered) motion.opacity.value else motion.arrival.value, 0f)
            assertEquals(0f, motion.scrim.value, 0f)
            assertFalse(motion.isRunning)
        }
    }

    @Test fun replacementKeepsTheCurrentShadeWhileItsGlassIsCaptured() {
        val stack = NativeSheetController()
        val leaving = entry()
        val shade = mutableStateOf(.64f)
        leaving.scrimProgress = shade
        stack.add(leaving)
        stack.release(leaving)
        val replacement = entry()
        stack.add(replacement)
        shade.value = .13f
        assertEquals(.64f, stack.entries.maxOf { it.visibleScrim }, 0f)
        val next = NativeDialogMotion(initialScrim = replacement.initialScrim)
        replacement.scrimProgress = next.scrim.asState()
        stack.finishRemoval(leaving)
        assertEquals(.64f, replacement.visibleScrim, 0f)
        assertTrue(stack.isActive(replacement))
    }

    @Test fun onlyTheTopLayerCanDismissAndRemovalRunsEachExitOnce() {
        val stack = NativeSheetController()
        var dismissals = 0
        var exits = 0
        val parent = entry()
        val child = entry(parent, onDismiss = { dismissals++ }, onExit = { exits++ })
        stack.add(parent)
        stack.add(child)
        assertFalse(stack.requestDismiss(parent))
        assertTrue(stack.requestDismiss(child))
        assertFalse(stack.requestDismiss(child))
        assertEquals(1, dismissals)
        assertEquals(0, exits)
        assertFalse(stack.isActive(parent))
        assertFalse(stack.isActive(child))
        assertEquals(2, stack.entries.size)
        stack.finishRemoval(child)
        stack.finishRemoval(child)
        assertEquals(1, exits)
        assertTrue(stack.isActive(parent))
    }

    @Test fun externalParentRemovalCannotLeaveAnInteractiveChildOrDismissItsReplacement() {
        val stack = NativeSheetController()
        val parent = entry()
        val child = entry(parent)
        stack.add(parent)
        stack.add(child)
        stack.release(parent)
        stack.add(entry(parent))
        assertEquals(2, stack.entries.size)
        val replacement = entry()
        stack.add(replacement)
        assertFalse(stack.requestDismiss(child))
        stack.finishRemoval(parent)
        stack.finishRemoval(child)
        assertEquals(listOf(replacement), stack.entries.toList())
        assertTrue(stack.isActive(replacement))
    }
}

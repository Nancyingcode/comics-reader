package io.github.kai.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderControllerInputTest {
    @Test
    fun horizontalStickTurnsOnceUntilReleasedAndIgnoresDrift() {
        val turns = mutableListOf<Int>()
        val input = ReaderControllerInput { direction, turnPage ->
            assertTrue(turnPage)
            turns.add(direction)
        }
        for (x in listOf(0.1f, 0.8f, 1f, 0.5f, 0.9f, 0f, 0.7f, -0.9f)) input.updateStick(x, 0f)
        assertEquals(listOf(1, 1, -1), turns)
        assertEquals(0f, input.scrollSpeed, 0f)
    }

    @Test
    fun verticalStickUsesTheDominantAxisAndStopsOnReleaseOrFocusLoss() {
        val input = ReaderControllerInput { _, _ -> error("Unexpected page turn") }
        input.updateStick(0.7f, -1f)
        assertEquals(-1f, input.scrollSpeed, 0f)
        input.updateStick(0f, 0.5f)
        assertTrue(input.scrollSpeed in 0.1f..0.5f)
        input.updateStick(0.1f, 0.2f)
        assertEquals(0f, input.scrollSpeed, 0f)
        input.updateStick(0f, 1f)
        input.reset()
        assertEquals(0f, input.scrollSpeed, 0f)
    }
}

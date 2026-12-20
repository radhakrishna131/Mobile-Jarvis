package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class InkMarksTest {
    private val top = InkMarks.Box(10, 100, 200, 160)
    private val middle = InkMarks.Box(10, 300, 200, 360)
    private val bottom = InkMarks.Box(10, 500, 200, 560)
    private val overlappingTop = InkMarks.Box(50, 120, 250, 180)

    @Test fun singleCaptionStaysVisibleUntilExplicitlyCleared() {
        val marks = InkMarks<String>(supersededMs = 2500, maxCaptions = 2)
        marks.addCaption("first", top, 1000)
        assertEquals(listOf("first"), marks.items())
        assertNull(marks.nextExpiry())
        assertFalse(marks.prune(1_000_000))
        assertEquals(listOf("first"), marks.items())
        assertTrue(marks.clear())
        assertTrue(marks.items().isEmpty())
        assertFalse(marks.clear())
    }

    @Test fun secondCaptionStartsFirstBubblesExpiryTimerWhileSecondPersists() {
        val marks = InkMarks<String>(supersededMs = 2500, maxCaptions = 2)
        marks.addCaption("first", top, 0)
        assertNull(marks.nextExpiry())

        // Second bubble arrives at t=1000: first expires at 3500, second has no expiry yet.
        marks.addCaption("second", middle, 1000)
        assertEquals(listOf("first", "second"), marks.items())
        assertEquals(3500L, marks.nextExpiry())
        assertFalse(marks.prune(3499))
        assertTrue(marks.prune(3500))
        assertEquals(listOf("second"), marks.items())
        assertNull(marks.nextExpiry())
        assertFalse(marks.prune(50_000))
        assertEquals(listOf("second"), marks.items())

        // Third bubble starts the second bubble's expiry timer; third stays until cleared.
        marks.addCaption("third", bottom, 60_000)
        assertEquals(listOf("second", "third"), marks.items())
        assertEquals(62_500L, marks.nextExpiry())
        assertTrue(marks.prune(62_500))
        assertEquals(listOf("third"), marks.items())
        assertNull(marks.nextExpiry())
    }

    @Test fun overlappingAndExcessCaptionsAreEvictedWhileStrokesPersist() {
        val marks = InkMarks<String>(supersededMs = 2500, maxCaptions = 2)
        marks.addStroke("pen", 0)
        marks.addCaption("a", top, 100)
        marks.addCaption("a-overlap", overlappingTop, 200)
        assertEquals(listOf("pen", "a-overlap"), marks.items())
        assertNull(marks.nextExpiry())

        marks.addCaption("b", middle, 300)
        assertEquals(listOf("pen", "a-overlap", "b"), marks.items())
        assertEquals(2800L, marks.nextExpiry())

        // Third bubble evicts oldest ("a-overlap") and starts "b"'s timer at 400 + 2500 = 2900.
        marks.addCaption("c", bottom, 400)
        assertEquals(listOf("pen", "b", "c"), marks.items())
        assertEquals(2900L, marks.nextExpiry())

        // After "b" expires, both the pen stroke and newest caption "c" remain until cleared.
        assertTrue(marks.prune(2900))
        assertEquals(listOf("pen", "c"), marks.items())
        assertNull(marks.nextExpiry())

        assertTrue(marks.clear())
        assertTrue(marks.items().isEmpty())
    }
}

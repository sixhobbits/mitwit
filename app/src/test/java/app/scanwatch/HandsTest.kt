package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hand alignment against [MockWatch]. */
class HandsTest {
    private val watch = MockWatch()
    private val asked = ArrayList<HandStep>()

    private fun align(vararg answers: HandAnswer): Boolean {
        val left = answers.toMutableList()
        return alignHands(WppSession(MockTransport(watch), timeoutMs = 200)) { asked.add(it); left.removeAt(0) }
    }

    @Test
    fun handsAlreadyInPlaceAreNotMoved() {
        assertTrue(align(HandAnswer.YES))
        assertEquals(listOf(Cmd.START_HANDS, Cmd.STOP_HANDS), watch.received)
    }

    @Test
    fun eachHandIsSelectedThenRegistered() {
        assertTrue(align(HandAnswer.NO, HandAnswer.YES, HandAnswer.YES, HandAnswer.YES))
        assertEquals(HandStep.entries, asked)
        assertEquals(listOf(1 to 1, 1 to 0, 0 to 1, 0 to 0, 2 to 1, 2 to 0), watch.handMoves)
        assertEquals(Cmd.STOP_HANDS, watch.received.last())
    }

    @Test
    fun cancellingStillStopsAndRegistersNothing() {
        assertFalse(align(HandAnswer.NO, HandAnswer.CANCEL))
        assertEquals(listOf(1 to 1), watch.handMoves)
        assertEquals(Cmd.STOP_HANDS, watch.received.last())
    }
}

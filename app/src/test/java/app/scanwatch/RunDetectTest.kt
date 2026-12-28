package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Test

class RunDetectTest {
    private val cfg = RunDetect.Config()

    /** One sample per minute from minute 0, with the given steps. */
    private fun minutes(vararg steps: Int) = steps.mapIndexed { i, s -> RunDetect.Sample(i * 60L, 60, s) }

    @Test fun sustainedCadenceIsARun() {
        val runs = RunDetect.detect(minutes(100, 150, 155, 160, 158, 152, 90), cfg)
        assertEquals(listOf(60L to 360L), runs)
    }

    @Test fun shortBurstsAndBriskWalksAreNot() {
        assertEquals(emptyList<Pair<Long, Long>>(), RunDetect.detect(minutes(150, 150, 150, 150, 100), cfg))
        assertEquals(emptyList<Pair<Long, Long>>(), RunDetect.detect(minutes(*IntArray(20) { 125 }), cfg))
    }

    @Test fun shortPausesAreBridgedLongOnesSplit() {
        val bridged = RunDetect.detect(minutes(150, 150, 150, 0, 0, 150, 150, 150), cfg)
        assertEquals(listOf(0L to 480L), bridged)
        val split = RunDetect.detect(minutes(150, 150, 150, 0, 0, 0, 150, 150, 150), cfg)
        assertEquals(emptyList<Pair<Long, Long>>(), split)
    }

    @Test fun settingsChangeTheResult() {
        val slow = minutes(*IntArray(10) { 125 })
        assertEquals(listOf(0L to 600L), RunDetect.detect(slow, cfg.copy(minCadence = 120)))
        assertEquals(emptyList<Pair<Long, Long>>(), RunDetect.detect(minutes(150, 150, 150, 150, 150), cfg.copy(minMinutes = 6)))
    }

    @Test fun longerRecordsUseStepsPerMinute() {
        // A 5-minute record with 750 steps is 150 a minute.
        assertEquals(listOf(0L to 300L), RunDetect.detect(listOf(RunDetect.Sample(0, 300, 750)), cfg))
    }
}

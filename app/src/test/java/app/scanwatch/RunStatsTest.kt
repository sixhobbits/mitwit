package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RunStatsTest {
    /** Metres north/east of a start point in Cape Town to lat/lon. */
    private fun at(north: Double, east: Double) =
        -33.9 + north / 111_320.0 to 18.4 + east / (111_320.0 * kotlin.math.cos(Math.toRadians(-33.9)))

    /**
     * 2.5 km east at 3 m/s, 120 s standing still, 2.5 km back north at 3 m/s; 1 Hz fixes
     * with ~4 m of GPS noise, plus two wild 200 m outliers.
     */
    private fun simulatedRun(): List<Fix> {
        val rnd = Random(1)
        val out = ArrayList<Fix>()
        var t = 1_700_000_000_000L
        fun add(n: Double, e: Double, speed: Float) {
            val (lat, lon) = at(n + rnd.nextDouble(-4.0, 4.0), e + rnd.nextDouble(-4.0, 4.0))
            out.add(Fix(t, lat, lon, 20.0, 5f, 3f, speed)); t += 1000
        }
        for (i in 0..833) add(0.0, i * 3.0, 3f)
        repeat(120) { add(0.0, 2502.0, rnd.nextDouble(0.0, 0.3).toFloat()) }
        for (i in 1..834) add(i * 3.0, 2502.0, 3f)
        out[300] = out[300].copy(lat = out[300].lat + 0.002)
        out[1200] = out[1200].copy(lon = out[1200].lon + 0.002)
        return out
    }

    @Test
    fun distanceMovingTimeAndSplits() {
        val s = RunStats(simulatedRun())
        assertEquals(5004.0, s.distance, 5004 * 0.02)
        assertEquals(1668.0, s.movingSecs, 1668 * 0.03)
        assertTrue("stop should be excluded, elapsed ${s.elapsedSecs}", s.elapsedSecs - s.movingSecs > 100)
        // Five full km; a remainder under 50 m isn't shown as a split.
        assertEquals(5, s.splits.count { it.dist >= 999 })
        for (sp in s.splits.take(5)) assertEquals(333.0, sp.pace, 15.0)
        assertEquals(0.0, s.gain, 0.1)
    }

    @Test
    fun standingStillAddsNoDistance() {
        val rnd = Random(2)
        val fixes = (0 until 600).map { i ->
            val (lat, lon) = at(rnd.nextDouble(-6.0, 6.0), rnd.nextDouble(-6.0, 6.0))
            Fix(1_700_000_000_000L + i * 1000L, lat, lon, null, 8f, null, rnd.nextDouble(0.0, 0.4).toFloat())
        }
        val s = RunStats(fixes)
        assertTrue("distance ${s.distance}", s.distance < 30)
    }
}

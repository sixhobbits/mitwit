package app.scanwatch

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Prints the stats for a real run dumped with the `dumpruns` adb hook, for tuning the
 * filter: ./gradlew testDebugUnitTest --tests '*RunReplayTest' -Pmitwit.testRun=/path/run-1.csv -i
 */
class RunReplayTest {
    @Test
    fun replay() {
        val path = System.getProperty("mitwit.testRun")
        assumeTrue("set -Pmitwit.testRun", path != null && File(path).exists())
        val fixes = File(path!!).readLines().drop(1).map { line ->
            val c = line.split(',')
            Fix(c[0].toLong(), c[1].toDouble(), c[2].toDouble(), c[3].toDoubleOrNull(), c[4].toFloat(), c[5].toFloatOrNull(), c[6].toFloatOrNull())
        }
        val s = RunStats(fixes)
        println("REPLAY fixes=${fixes.size} kept=${RunStats.clean(fixes).size} dist=%.0f moving=%.0f elapsed=%.0f pace=%s segs=%d paused=%d"
            .format(s.distance, s.movingSecs, s.elapsedSecs, pace(s.avgPace), s.segs.size, s.segs.count { !it.moving }))
        for (sp in s.splits) println("REPLAY split ${sp.km} %.0f m %s".format(sp.dist, pace(sp.pace)))
    }
}

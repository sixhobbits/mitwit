package app.scanwatch

import android.content.SharedPreferences

/**
 * Finds runs in the watch's minute-by-minute step counts, for runs nobody started on the
 * phone or the watch.
 *
 * The watch only tells the Withings cloud "this minute looked like running" (activity code 2),
 * and Withings builds the workout server-side. Checked against five years of Withings-labelled
 * runs, step cadence alone does as well as that code: running is roughly 150–180 steps a minute
 * for most people, brisk walking tops out around 120–130. So a run is [Config.minCadence] or
 * more steps a minute, sustained for [Config.minMinutes], with pauses of up to [MAX_PAUSE]
 * minutes (traffic lights, a stretch) bridged.
 *
 * Both numbers are user settings: a tall, slow runner may need a lower cadence, someone who
 * power-walks a higher one.
 */
object RunDetect {
    data class Config(val enabled: Boolean = true, val minCadence: Int = 130, val minMinutes: Int = 5) {
        fun save(p: SharedPreferences) = p.edit()
            .putBoolean("runDetect", enabled).putInt("runCadence", minCadence).putInt("runMinutes", minMinutes).apply()

        companion object {
            fun load(p: SharedPreferences) = Config(
                p.getBoolean("runDetect", true), p.getInt("runCadence", 130), p.getInt("runMinutes", 5),
            )
        }
    }

    /** One stored motion record: start (Unix seconds), duration in seconds, steps in it. */
    data class Sample(val t: Long, val d: Long, val steps: Int)

    const val MAX_PAUSE = 2
    val CADENCE_RANGE = 100..200
    val MINUTES_RANGE = 3..30

    /** Runs as [start, end) Unix-second pairs, in order. [samples] must be sorted by time. */
    fun detect(samples: List<Sample>, cfg: Config): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        var start = -1L
        var end = -1L
        fun close() {
            if (start >= 0 && end - start >= cfg.minMinutes * 60L) out.add(start to end)
            start = -1
        }
        for (s in samples) {
            if (s.d <= 0 || s.steps * 60.0 / s.d < cfg.minCadence) continue
            if (start >= 0 && s.t - end > MAX_PAUSE * 60L) close()
            if (start < 0) start = s.t
            end = s.t + s.d
        }
        close()
        return out
    }
}

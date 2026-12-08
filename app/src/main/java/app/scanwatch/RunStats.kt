package app.scanwatch

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One raw GPS fix. [t] is Unix milliseconds; [acc] and [altAcc] are 68% radii in metres. */
data class Fix(
    val t: Long, val lat: Double, val lon: Double, val alt: Double?,
    val acc: Float, val altAcc: Float?, val speed: Float?,
)

/** A run as listed: times in Unix seconds ([end] null while recording), distance in metres. */
data class RunRow(val id: Long, val start: Long, val end: Long?, val dist: Double, val moving: Long)

/** A km split: [secs] of moving time for [dist] metres (1000 except the last). */
class Split(val km: Int, val dist: Double, val secs: Double, val hr: Int?) {
    val pace get() = secs / dist * 1000
}

/** A stretch between two kept positions; [moving] false means auto-paused. */
class Seg(val lat0: Double, val lon0: Double, val lat1: Double, val lon1: Double, val t0: Long, val t1: Long, val dist: Double, val moving: Boolean) {
    val speed get() = dist / ((t1 - t0) / 1000.0).coerceAtLeast(0.001)
}

/**
 * Everything shown for a run, derived from raw fixes:
 *
 * 1. Drop fixes less accurate than [MAX_ACC] and jumps faster than [MAX_SPEED].
 * 2. Smooth positions with an accuracy-weighted average of neighbouring fixes.
 * 3. Only start a new segment once the position has moved [ANCHOR_M] from the last one,
 *    so standing still doesn't add distance from GPS wander.
 * 4. A segment counts (distance and moving time) when its speed is at least [PAUSE_SPEED]
 *    and the GPS's own speed agrees; otherwise it's auto-paused.
 */
class RunStats(fixes: List<Fix>, val hr: List<Point> = emptyList()) {
    val segs = ArrayList<Seg>()
    val distance: Double
    val movingSecs: Double
    val startMs = fixes.firstOrNull()?.t ?: 0L
    val endMs = fixes.lastOrNull()?.t ?: 0L
    val elapsedSecs get() = (endMs - startMs) / 1000.0
    val avgPace get() = if (distance > 0) movingSecs / distance * 1000 else 0.0
    val splits = ArrayList<Split>()
    val elevation = ArrayList<Point>()
    var gain = 0.0; private set
    val hrAvg = if (hr.isEmpty()) null else hr.sumOf { it.v } / hr.size
    val hrMax = hr.maxOfOrNull { it.v }
    /** Last fix's accuracy, for the live GPS indicator. */
    val lastAcc = fixes.lastOrNull()?.acc

    // Cumulative arrays at each segment end, for pace over any window.
    private val cumT = ArrayList<Long>()
    private val cumDist = ArrayList<Double>()
    private val cumMoving = ArrayList<Double>()

    init {
        val clean = clean(fixes)
        val smooth = smooth(clean)
        var anchor = smooth.firstOrNull()
        var speeds = ArrayList<Float>()
        for (i in 1 until smooth.size) {
            val p = smooth[i]
            val a = anchor ?: break
            p.speed?.let { speeds.add(it) }
            val d = haversine(a.lat, a.lon, p.lat, p.lon)
            if (d < ANCHOR_M) continue
            val dt = (p.t - a.t) / 1000.0
            val gps = if (speeds.isEmpty()) null else speeds.average()
            val moving = dt > 0 && d / dt >= PAUSE_SPEED && (gps == null || gps >= PAUSE_SPEED * 0.6)
            segs.add(Seg(a.lat, a.lon, p.lat, p.lon, a.t, p.t, d, moving))
            anchor = p
            speeds = ArrayList()
        }
        var dist = 0.0
        var mov = 0.0
        cumT.add(startMs); cumDist.add(0.0); cumMoving.add(0.0)
        for (s in segs) {
            if (s.moving) { dist += s.dist; mov += (s.t1 - s.t0) / 1000.0 }
            cumT.add(s.t1); cumDist.add(dist); cumMoving.add(mov)
        }
        distance = dist
        movingSecs = mov
        buildSplits()
        buildElevation(clean)
    }

    /** Pace in seconds per km over the [windowSecs] before [atMs]; null if (nearly) stopped. */
    fun paceAt(atMs: Long, windowSecs: Int = 30): Double? {
        val d = cumAt(cumDist, atMs) - cumAt(cumDist, atMs - windowSecs * 1000L)
        val m = cumAt(cumMoving, atMs) - cumAt(cumMoving, atMs - windowSecs * 1000L)
        if (m < windowSecs / 3.0 || d < 5) return null
        return (m / d * 1000).takeIf { it <= MAX_PACE }
    }

    /** Pace every 10 s (minutes per km), gaps where paused. */
    fun paceSeries(): List<Point> = (startMs until endMs step 10_000L).mapNotNull { t ->
        paceAt(t)?.let { Point(t / 1000, it / 60) }
    }

    private fun cumAt(series: List<Double>, t: Long): Double {
        if (cumT.isEmpty() || t <= cumT.first()) return 0.0
        if (t >= cumT.last()) return series.last()
        var i = cumT.binarySearch(t)
        if (i >= 0) return series[i]
        i = -i - 1
        val f = (t - cumT[i - 1]).toDouble() / (cumT[i] - cumT[i - 1])
        return series[i - 1] + (series[i] - series[i - 1]) * f
    }

    private fun buildSplits() {
        var km = 1
        var splitStartMoving = 0.0
        var splitStartT = startMs
        var cum = 0.0
        var cumMov = 0.0
        for (s in segs) {
            if (!s.moving) continue
            val segSecs = (s.t1 - s.t0) / 1000.0
            while (cum + s.dist >= km * 1000.0) {
                val f = (km * 1000.0 - cum) / s.dist
                val atMov = cumMov + segSecs * f
                val atT = s.t0 + ((s.t1 - s.t0) * f).toLong()
                splits.add(Split(km, 1000.0, atMov - splitStartMoving, hrBetween(splitStartT, atT)))
                splitStartMoving = atMov; splitStartT = atT
                km++
            }
            cum += s.dist; cumMov += segSecs
        }
        val rest = cum - (km - 1) * 1000.0
        if (rest >= 50) splits.add(Split(km, rest, cumMov - splitStartMoving, hrBetween(splitStartT, endMs)))
    }

    private fun hrBetween(fromMs: Long, toMs: Long): Int? {
        val v = hr.filter { it.t * 1000 in fromMs..toMs }
        return if (v.isEmpty()) null else (v.sumOf { it.v } / v.size).toInt()
    }

    /** Altitude smoothed over ~15 fixes; gain counts climbs once they exceed [CLIMB_M]. */
    private fun buildElevation(clean: List<Fix>) {
        val alts = clean.filter { it.alt != null && (it.altAcc == null || it.altAcc <= MAX_ALT_ACC) }
        if (alts.size < 2) return
        val sm = alts.indices.map { i ->
            val w = alts.subList(max(0, i - 7), min(alts.size, i + 8))
            alts[i].t to w.sumOf { it.alt!! } / w.size
        }
        var ref = sm.first().second
        for ((_, a) in sm) {
            if (a - ref >= CLIMB_M) { gain += a - ref; ref = a } else if (a < ref) ref = a
        }
        var next = 0L
        for ((t, a) in sm) if (t >= next) { elevation.add(Point(t / 1000, a)); next = t + 10_000 }
    }

    companion object {
        const val MAX_ACC = 20f
        const val MAX_ALT_ACC = 15f
        const val MAX_SPEED = 12.0
        const val ANCHOR_M = 4.0
        const val PAUSE_SPEED = 0.8
        const val CLIMB_M = 3.0
        const val MAX_PACE = 20 * 60.0

        /** Drops inaccurate fixes and impossible jumps (accepting the jump after 5 rejections, in case the earlier fix was the bad one). */
        fun clean(fixes: List<Fix>): List<Fix> {
            val out = ArrayList<Fix>()
            var rejected = 0
            for (f in fixes) {
                if (f.acc > MAX_ACC) continue
                val last = out.lastOrNull()
                if (last != null && rejected < 5) {
                    val dt = (f.t - last.t) / 1000.0
                    if (dt <= 0 || haversine(last.lat, last.lon, f.lat, f.lon) / dt > MAX_SPEED) { rejected++; continue }
                }
                rejected = 0
                out.add(f)
            }
            return out
        }

        private fun smooth(fixes: List<Fix>): List<Fix> = fixes.indices.map { i ->
            var w = 0.0; var lat = 0.0; var lon = 0.0
            for (j in max(0, i - 2)..min(fixes.size - 1, i + 2)) {
                val f = fixes[j]
                val wt = 1.0 / (f.acc.toDouble().coerceAtLeast(1.0).let { it * it })
                w += wt; lat += f.lat * wt; lon += f.lon * wt
            }
            fixes[i].copy(lat = lat / w, lon = lon / w)
        }

        fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).let { it * it } + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).let { it * it }
            return 2 * r * asin(sqrt(a))
        }
    }
}

/** "5:07" for seconds per km (or any seconds), "–" when unknown. */
fun pace(secs: Double?): String {
    if (secs == null || secs <= 0 || secs.isNaN()) return "–"
    val s = secs.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}

/** "1:02:05" or "21:05". */
fun clock(secs: Double): String {
    val s = secs.toInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

package app.scanwatch

import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalDate

class VitalsScreen(private val a: MainActivity, private val db: Db) {

    /** One vital: how to get a day's samples, per-day bands and a period average. */
    private abstract inner class Metric(val title: String, val unit: String, val color: Int, val decimals: Int, val better: Better) {
        /** Samples for a day view and the time window they're drawn in, or null if none. */
        abstract fun day(d: LocalDate): Triple<List<Point>, Long, Long>?
        abstract fun bands(p: Period): List<Band>
        abstract fun avg(p: Period): Double?
    }

    /** A plain time series table: the day view shows the whole day. */
    private inner class Series(title: String, val table: String, val col: String, unit: String, color: Int, decimals: Int, better: Better) :
        Metric(title, unit, color, decimals, better) {
        override fun day(d: LocalDate): Triple<List<Point>, Long, Long>? {
            val from = db.epoch(d)
            val to = db.epoch(d.plusDays(1))
            return db.points(table, col, from, to).takeIf { it.isNotEmpty() }?.let { Triple(it, from, to) }
        }
        override fun bands(p: Period) = db.bands(table, col, p.start, p.end)
        override fun avg(p: Period) = db.avg(table, col, p.start, p.end)
    }

    /**
     * Heart rate while asleep, as in the Withings app: the day view shows the night ending
     * that morning; longer periods show each night's average with its min–max range.
     */
    private inner class SleepingHr : Metric("Sleeping heart rate", "bpm", Pal.REM, 0, Better.LOWER) {
        override fun day(d: LocalDate): Triple<List<Point>, Long, Long>? {
            val n = db.mainNights(d, d.plusDays(1))[d] ?: return null
            return db.points("hr", "bpm", n.start, n.end).takeIf { it.isNotEmpty() }?.let { Triple(it, n.start, n.end) }
        }
        override fun bands(p: Period) = db.mainNights(p.start, p.end).entries.sortedBy { it.key }
            .filter { it.value.hrAvg > 0 }
            .map { (d, n) -> Band(d, n.hrAvg.toDouble(), n.hrMin.toDouble(), n.hrMax.toDouble()) }
        override fun avg(p: Period) = bands(p).takeIf { it.isNotEmpty() }?.let { b -> b.sumOf { it.avg } / b.size }
    }

    private val metrics = listOf(
        Series("Heart rate", "hr", "bpm", "bpm", Pal.HR, 0, Better.NEITHER),
        SleepingHr(),
        Series("Heart rate variability (RMSSD)", "hrv", "rmssd", "ms", Pal.HRV, 0, Better.HIGHER),
        Series("Body temperature", "temp", "c", "°C", Pal.TEMP, 2, Better.NEITHER),
        Series("Respiratory rate", "rr", "rr", "/min", Pal.RR, 0, Better.NEITHER),
        Series("Blood oxygen (SpO2)", "spo2", "pct", "%", Pal.SPO2, 0, Better.HIGHER),
    )

    fun build(p: Period, grain: Range, out: LinearLayout) {
        for (m in metrics) out.addView(a.card(m.title).apply { if (p.range == Range.DAY) day(m, p, this) else span(m, p, grain, this) })
    }

    private fun fmt(m: Metric, v: Double) = "%.${m.decimals}f".format(v)

    private fun compare(m: Metric, p: Period) =
        a.comparison(p, m::avg, { "${fmt(m, it)} ${m.unit}" }, m.better)

    private fun day(m: Metric, p: Period, c: LinearLayout) {
        val (pts, from, to) = m.day(p.start) ?: run { c.addView(a.label("No data", 14f, Pal.SUB)); return }
        val last = pts.last()
        c.addView(a.metric(fmt(m, pts.sumOf { it.v } / pts.size), m.unit, 32f))
        c.addView(a.label("Average · range ${fmt(m, pts.minOf { it.v })}–${fmt(m, pts.maxOf { it.v })} · last ${fmt(m, last.v)} at ${hhmm(last.t, db.zone)}",
            14f, Pal.SUB))
        c.addView(compare(m, p))
        c.addView(LineChart(a, pts, m.color, from, to, hourTicks(from, to), { "${hhmm(it.t, db.zone)} · ${fmt(m, it.v)} ${m.unit}" }))
    }

    /** Every 6 hours across a whole day, every 2 hours across a night. */
    private fun hourTicks(from: Long, to: Long): List<Pair<Long, String>> {
        val every = if (to - from > 16 * 3600) 6 else 2
        val out = ArrayList<Pair<Long, String>>()
        var t = (from + 3599) / 3600 * 3600
        while (t <= to) {
            val h = Instant.ofEpochSecond(t).atZone(db.zone).hour
            if (h % every == 0) out.add(t to "%02d".format(h))
            t += 3600
        }
        return out
    }

    /**
     * Week and longer: one point per [grain] bucket, the average of its daily averages, with
     * the bucket's min–max range shaded behind it when there are few enough buckets to read.
     */
    private fun span(m: Metric, p: Period, grain: Range, c: LinearLayout) {
        val daily = m.bands(p)
        if (daily.isEmpty()) { c.addView(a.label("No data", 14f, Pal.SUB)); return }
        c.addView(a.metric(fmt(m, daily.sumOf { it.avg } / daily.size), m.unit, 32f))
        c.addView(a.label("Average · range ${fmt(m, daily.minOf { it.min })}–${fmt(m, daily.maxOf { it.max })}", 14f, Pal.SUB))
        c.addView(compare(m, p))

        val from = db.epoch(p.start)
        val to = db.epoch(p.end)
        // A bucket's point sits in its middle; the first week can start before the period.
        val mid = { b: Period -> maxOf(from, (db.epoch(b.start) + db.epoch(b.end)) / 2) }
        val groups = daily.groupBy { Period.of(grain, it.day).start }
        val buckets = p.buckets(grain)
        // A day shows its own min–max; longer buckets show the spread of their daily averages,
        // since a single outlier reading would otherwise stretch the scale and flatten the trend.
        val agg = buckets.mapNotNull { b ->
            groups[b.start]?.let { ds ->
                val avg = ds.sumOf { it.avg } / ds.size
                mid(b) to (b to if (grain == Range.DAY) ds.single() else Band(b.start, avg, ds.minOf { it.avg }, ds.maxOf { it.avg }))
            }
        }.toMap()
        val ticks = buckets.mapNotNull { b -> bucketLabel(p, grain, b)?.let { mid(b) to it } }
        val bucketSecs = (db.epoch(buckets[0].end) - db.epoch(buckets[0].start))
        c.addView(LineChart(
            a, agg.map { (t, v) -> Point(t, v.second.avg) }, m.color, from, to, ticks,
            { pt -> agg.getValue(pt.t).let { (b, v) -> "${bucketName(p, b)} · ${fmt(m, v.avg)} (${if (grain == Range.DAY) "" else "days "}${fmt(m, v.min)}–${fmt(m, v.max)})" } },
            bands = if (agg.size > 62) emptyList() else agg.map { (t, v) -> Triple(t, v.second.min, v.second.max) },
            gap = 3 * bucketSecs,
        ))
    }
}

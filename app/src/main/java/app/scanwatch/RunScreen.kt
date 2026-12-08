package app.scanwatch

import android.view.Gravity
import android.widget.LinearLayout
import java.io.File
import java.time.Instant
import java.time.format.DateTimeFormatter

private val RUN_TITLE = DateTimeFormatter.ofPattern("EEE d MMM yyyy · HH:mm")

/** Runs tab: start/stop recording, the list of runs, and one run's details. */
class RunScreen(private val a: MainActivity, private val db: Db, private val mapFile: File) {

    /** The live card's text views, refreshed every second while recording. */
    var tick: (() -> Unit)? = null
        private set

    fun list(out: LinearLayout) {
        finishInterrupted()
        val live = RunService.live
        if (live != null) out.addView(liveCard(live)) else out.addView(a.card().apply {
            addView(a.label("Run", 20f, Pal.TEXT, BOLD))
            addView(a.label("Records with the phone's GPS. Your route never leaves this phone.", 14f, Pal.SUB)
                .apply { setPadding(0, a.dp(2), 0, a.dp(14)) })
            addView(a.button("Start run", true) { a.startRun() })
        })

        val runs = db.runs().filter { it.id != live?.runId }
        out.addView(a.card("Runs").apply {
            if (runs.isEmpty()) addView(a.label("No runs yet.", 14f, Pal.SUB))
            for (r in runs) addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, a.dp(8), 0, a.dp(8))
                addView(a.label(title(r.start), 16f, Pal.TEXT, MEDIUM))
                addView(a.label(listOf(
                    "%.2f km".format(r.dist / 1000), clock(r.moving.toDouble()),
                    "${pace(if (r.dist > 0) r.moving / r.dist * 1000 else null)} /km",
                ).joinToString(" · "), 14f, Pal.SUB))
                setOnClickListener { a.openRun(r.id) }
            })
        })
    }

    private fun liveCard(live: RunService.Live) = a.card().apply {
        val time = a.label("0:00", 48f, Pal.TEXT, BOLD)
        val dist = a.label("", 22f, Pal.TEXT, BOLD)
        val now = a.label("", 22f, Pal.STEPS, BOLD)
        val avg = a.label("", 22f, Pal.TEXT, BOLD)
        val gps = a.label("", 13f, Pal.SUB)
        addView(a.label("Recording", 13f, Pal.STEPS, MEDIUM))
        addView(time)
        addView(a.hrow().apply {
            setPadding(0, a.dp(8), 0, a.dp(4))
            for ((v, caption) in listOf(dist to "km", now to "Pace now /km", avg to "Avg pace /km")) addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(v)
                addView(a.label(caption, 13f, Pal.SUB))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        addView(gps.apply { setPadding(0, a.dp(4), 0, a.dp(14)) })
        addView(a.button("Hold to stop", true) {}.apply {
            setOnClickListener(null)
            setOnLongClickListener { a.stopRun(); true }
        })
        tick = {
            val s = live.stats()
            time.text = clock((System.currentTimeMillis() - live.startMs) / 1000.0)
            dist.text = "%.2f".format(s.distance / 1000)
            now.text = pace(s.paceAt(s.endMs))
            avg.text = pace(s.avgPace.takeIf { s.distance > 50 })
            gps.text = when (val acc = s.lastAcc) {
                null -> "Waiting for GPS…"
                else -> "GPS ±${acc.toInt()} m" + if (acc > RunStats.MAX_ACC) " (too weak, not counted yet)" else ""
            }
        }
        tick?.invoke()
    }

    /** Runs left open when the app was killed mid-recording end at their last fix. */
    private fun finishInterrupted() {
        for (r in db.runs()) {
            if (r.end != null || r.id == RunService.live?.runId) continue
            val fixes = db.fixes(r.id)
            val s = RunStats(fixes)
            db.finishRun(r.id, fixes.lastOrNull()?.t?.div(1000) ?: r.start, s.distance, s.movingSecs.toLong())
        }
    }

    fun detail(r: RunRow, out: LinearLayout) {
        val end = r.end ?: (System.currentTimeMillis() / 1000)
        val hr = db.points("hr", "bpm", r.start, end + 60)
        val s = RunStats(db.fixes(r.id), hr)

        out.addView(a.label("‹  Runs", 16f, Pal.TEXT, MEDIUM).apply {
            setPadding(a.dp(4), a.dp(6), 0, a.dp(10))
            setOnClickListener { a.openRun(null) }
        })
        out.addView(a.label(title(r.start), 20f, Pal.TEXT, BOLD).apply { setPadding(a.dp(4), 0, 0, a.dp(10)) })

        out.addView(a.card().apply {
            setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6))
            if (s.segs.isEmpty()) addView(a.label("No GPS track recorded.", 14f, Pal.SUB).apply { setPadding(a.dp(12), a.dp(12), 0, a.dp(12)) })
            else addView(RouteMap(a, s, mapFile.takeIf { it.exists() }).also { a.maps.add(it) }, LinearLayout.LayoutParams(-1, a.dp(320)))
            if (!mapFile.exists()) addView(a.label("Import an offline map on the Watch tab to see streets.", 13f, Pal.SUB)
                .apply { setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(6)) })
        })

        out.addView(a.card().apply {
            addView(a.hrow().apply {
                addView(a.tile("%.2f km".format(s.distance / 1000), "Distance"))
                addView(a.tile(clock(s.movingSecs), "Moving time"))
                addView(a.tile("${pace(s.avgPace.takeIf { s.distance > 0 })} /km", "Avg pace", Pal.STEPS))
            })
            addView(a.hrow().apply {
                setPadding(0, a.dp(14), 0, 0)
                addView(a.tile(clock(s.elapsedSecs), "Elapsed"))
                addView(a.tile("${s.gain.toInt()} m", "Elevation gain"))
                addView(a.tile(s.hrAvg?.let { "${it.toInt()} / ${s.hrMax!!.toInt()}" } ?: "–", "Avg / max bpm", Pal.HR))
            })
        })

        if (s.splits.isNotEmpty()) out.addView(a.card("Splits").apply {
            val fastest = s.splits.minOf { it.pace }
            for (sp in s.splits) addView(a.hrow().apply {
                setPadding(0, a.dp(6), 0, a.dp(6))
                val km = if (sp.dist >= 999) "${sp.km}" else "%.2f".format(sp.dist / 1000)
                addView(a.label(km, 15f, Pal.SUB), LinearLayout.LayoutParams(a.dp(44), -2))
                addView(a.label(pace(sp.pace), 15f, Pal.TEXT, MEDIUM), LinearLayout.LayoutParams(a.dp(56), -2))
                addView(Proportion(a, (fastest / sp.pace).toFloat(), Pal.STEPS), LinearLayout.LayoutParams(0, -2, 1f))
                addView(a.label(sp.hr?.let { "$it bpm" } ?: "", 14f, Pal.HR).apply { gravity = Gravity.END },
                    LinearLayout.LayoutParams(a.dp(70), -2))
            })
        })

        val ticks = ticks(s.startMs / 1000, s.endMs / 1000)
        val pacePts = s.paceSeries()
        if (pacePts.size > 1) out.addView(a.card("Pace /km").apply {
            addView(LineChart(a, pacePts, Pal.STEPS, s.startMs / 1000, s.endMs / 1000, ticks,
                { "${pace(it.v * 60)} /km" }, gap = 30, yFmt = { pace(it * 60) }, invert = true))
        })
        out.addView(a.card("Heart rate").apply {
            if (hr.size > 1) addView(LineChart(a, hr, Pal.HR, s.startMs / 1000, s.endMs / 1000, ticks, { "${it.v.toInt()} bpm" }, gap = 300))
            else addView(a.label("Sync the watch after your run to add heart rate.", 14f, Pal.SUB))
        })
        if (s.elevation.size > 1) out.addView(a.card("Elevation (m)").apply {
            addView(LineChart(a, s.elevation, Pal.LIGHT, s.startMs / 1000, s.endMs / 1000, ticks, { "${it.v.toInt()} m" }, gap = 120))
        })

        out.addView(a.hrow().apply {
            addView(a.button("Export GPX", true, primary = false) { a.exportGpx(r.id) },
                LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
            addView(a.button("Delete", true, primary = false) { a.confirmDeleteRun(r.id) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** About five ticks labelled in minutes from the start. */
    private fun ticks(from: Long, to: Long): List<Pair<Long, String>> {
        val mins = ((to - from) / 60).coerceAtLeast(1)
        val step = listOf(1, 2, 5, 10, 15, 30, 60).firstOrNull { mins / it <= 5 } ?: 120
        return (0..mins step step.toLong()).map { from + it * 60 to "$it′" }
    }

    private fun title(start: Long) = Instant.ofEpochSecond(start).atZone(db.zone).format(RUN_TITLE)

    companion object {
        /** GPX 1.1 with heart rate (Garmin TrackPointExtension) from the nearest watch reading within 90 s. */
        fun gpx(r: RunRow, fixes: List<Fix>, hr: List<Point>): String = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<gpx version=\"1.1\" creator=\"MitWit\" xmlns=\"http://www.topografix.com/GPX/1/1\"")
            append(" xmlns:gpxtpx=\"http://www.garmin.com/xmlschemas/TrackPointExtension/v1\">\n")
            append("<trk><name>Run ${Instant.ofEpochSecond(r.start)}</name><type>running</type><trkseg>\n")
            for (f in RunStats.clean(fixes)) {
                append("<trkpt lat=\"${f.lat}\" lon=\"${f.lon}\">")
                f.alt?.let { append("<ele>%.1f</ele>".format(java.util.Locale.ROOT, it)) }
                append("<time>${Instant.ofEpochMilli(f.t)}</time>")
                val bpm = hr.minByOrNull { kotlin.math.abs(it.t * 1000 - f.t) }?.takeIf { kotlin.math.abs(it.t * 1000 - f.t) <= 90_000 }
                if (bpm != null) append("<extensions><gpxtpx:TrackPointExtension><gpxtpx:hr>${bpm.v.toInt()}</gpxtpx:hr></gpxtpx:TrackPointExtension></extensions>")
                append("</trkpt>\n")
            }
            append("</trkseg></trk></gpx>\n")
        }
    }
}

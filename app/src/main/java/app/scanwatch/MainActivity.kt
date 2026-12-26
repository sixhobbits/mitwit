package app.scanwatch

import android.Manifest
import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.bluetooth.BluetoothDevice
import android.text.format.DateFormat
import android.view.View
import android.widget.EditText
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.time.format.DateTimeFormatter
import kotlin.math.abs

class MainActivity : Activity() {
    enum class Tab(val label: String) { ACTIVITY("Activity"), SLEEP("Sleep"), VITALS("Vitals"), RUNS("Runs"), WATCH("Watch") }

    private lateinit var db: Db
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var nav: LinearLayout
    private lateinit var syncPill: TextView
    private lateinit var todayPill: TextView
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("meta", MODE_PRIVATE) }

    private var tab = Tab.ACTIVITY
    private var period = Period.of(Range.DAY, LocalDate.now())
    private var busy: String? = null
    private val logLines = ArrayList<String>()
    private var pendingPermission: (() -> Unit)? = null
    private var pendingRequired: List<String> = emptyList()
    /** Watch action waiting for the user to turn Bluetooth on. */
    private var pendingBluetooth: (() -> Unit)? = null

    /** Run being viewed on the Runs tab; null shows the list. */
    private var openRunId: Long? = null
    private var pendingExport: Long? = null
    private val runScreen by lazy { RunScreen(this, db, mapFile) }
    /** Map views on screen; destroyed on every re-render to free their tiles. */
    internal val maps = ArrayList<org.mapsforge.map.android.view.MapView>()
    /** Offline Mapsforge map downloaded or imported on the Watch tab. */
    private val mapFile by lazy { MapService.mapFile(this) }
    private val mapIndex by lazy { MapEntry.load(this) }
    private var mapQuery = ""
    /** Refreshes the map download progress on the Watch tab. */
    private var mapTick: (() -> Unit)? = null
    private val ticker = object : Runnable {
        override fun run() {
            if (tab == Tab.RUNS && openRunId == null) runScreen.tick?.invoke()
            if (tab == Tab.WATCH) mapTick?.invoke()
            main.postDelayed(this, 1000)
        }
    }

    /** Alarms being edited; null means reload from what the last sync read off the watch. */
    private var alarms: MutableList<Alarm>? = null
    private var alarmsDirty = false
    /** The last sync when the screen was drawn. */
    private var shownSync: String? = null
    /** The watch settings page, opened from the Watch tab. */
    private var settingsOpen = false
    /** Whether the field to enter a watch secret by hand is unfolded. */
    private var secretOpen = false
    /** Watch settings being edited; null shows the saved ones. */
    private var options: WatchOptions? = null
    /** Where the hand alignment running on a worker thread waits for the user's answers. */
    private var handAnswers: LinkedBlockingQueue<HandAnswer>? = null
    private val watchSecret get() = prefs.getString("secret", "") ?: ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = Db(this)
        // Data from version 0.1 (JSON files) is re-read from the watch on the next sync.
        File(filesDir, "data").deleteRecursively()

        // Without a watch or any data there's nothing to show yet but how to connect one.
        if (watchSecret.isEmpty() && db.count("motion").first == 0L) tab = Tab.WATCH
        intent.getStringExtra("tab")?.let { t -> tab = Tab.valueOf(t.uppercase()) }
        val range = intent.getStringExtra("range")?.let { Range.valueOf(it.uppercase()) } ?: Range.DAY
        val date = intent.getStringExtra("date")?.let(LocalDate::parse) ?: LocalDate.now()
        period = Period.of(range, date)

        window.decorView.setBackgroundColor(Pal.BG)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.BG) }

        syncPill = label("Sync", 14f, Pal.TEXT, MEDIUM).apply {
            background = rounded(Pal.CHIP, dpf(16))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { startSync() }
        }
        todayPill = label("Today", 14f, Pal.TEXT, MEDIUM).apply {
            background = rounded(Pal.CHIP, dpf(16))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { open(Period.of(period.range, LocalDate.now())) }
        }
        val header = hrow().apply {
            setPadding(dp(20), dp(8), dp(16), dp(4))
            addView(label("MitWit", 22f, Pal.TEXT, BOLD), LinearLayout.LayoutParams(0, -2, 1f))
            addView(todayPill, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            addView(syncPill)
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(24))
        }
        scroll = ScrollView(this).apply { addView(body); isVerticalScrollBarEnabled = false }
        nav = hrow().apply { setBackgroundColor(Pal.CARD) }

        root.addView(header)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(nav)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            header.setPadding(dp(20), bars.top + dp(8), dp(16), dp(4))
            nav.setPadding(0, 0, 0, bars.bottom)
            insets
        }
        setContentView(root)
        RunService.onChange = { if (tab == Tab.RUNS) render() }
        MapService.onChange = { if (tab == Tab.WATCH) render() }
        render()
        if (watchSecret.isNotEmpty()) SyncJob.schedule(this)

        // adb hooks: `--es secret <s>` saves the watch secret, `--ez sync true` starts a sync,
        // `--ez settime true` sets the watch clock, `--es import <path>` imports an export zip,
        // `--ez setup true` shows the setup pages that follow pairing.
        intent.getStringExtra("secret")?.let { prefs.edit().putString("secret", it).commit() }
        if (intent.getBooleanExtra("sync", false)) startSync()
        if (intent.getBooleanExtra("settime", false)) setWatchTime()
        if (intent.getBooleanExtra("setup", false)) showSetup(SetupStep.HANDS)
        intent.getStringExtra("import")?.let { path -> importFrom { File(path).inputStream() } }
        if (intent.getBooleanExtra("dumpruns", false)) dumpRuns()
        mapHook(intent)
    }

    /** adb hook `--es map <path> [--ed lat <lat> --ed lon <lon>]`: downloads a map (or the area around a point). */
    private fun mapHook(intent: Intent) {
        val path = intent.getStringExtra("map") ?: return
        val entry = mapIndex.firstOrNull { it.path == path } ?: return log("No map $path")
        val svc = Intent(this, MapService::class.java).putExtra("path", entry.path).putExtra("bytes", entry.bytes)
        if (intent.hasExtra("lat")) svc.putExtra("lat", intent.getDoubleExtra("lat", 0.0)).putExtra("lon", intent.getDoubleExtra("lon", 0.0))
        tab = Tab.WATCH
        startForegroundService(svc)
    }

    /**
     * adb hook `--ez dumpruns true`: writes every run's raw fixes as CSV to
     * Android/data/app.scanwatch/files/runs/ so `adb pull` can fetch them for debugging.
     */
    private fun dumpRuns() {
        val dir = File(getExternalFilesDir(null), "runs").apply { mkdirs() }
        for (r in db.runs()) {
            File(dir, "run-${r.id}.csv").printWriter().use { w ->
                w.println("t_ms,lat,lon,alt,acc,alt_acc,speed")
                for (f in db.fixes(r.id)) w.println("${f.t},${f.lat},${f.lon},${f.alt ?: ""},${f.acc},${f.altAcc ?: ""},${f.speed ?: ""}")
            }
            // The watch's own minutes around the run, for comparing against GPS.
            val from = r.start - 600; val to = (r.end ?: r.start) + 600
            File(dir, "run-${r.id}-watch.csv").printWriter().use { w ->
                w.println("t,steps,dist,hr")
                val steps = db.points("motion", "steps", from, to).associate { it.t to it.v }
                val dist = db.points("motion", "dist", from, to).associate { it.t to it.v }
                val hr = db.points("hr", "bpm", from, to).associate { it.t to it.v }
                for (t in (steps.keys + dist.keys + hr.keys).sorted()) w.println("$t,${steps[t] ?: ""},${dist[t] ?: ""},${hr[t] ?: ""}")
            }
        }
        // Every workout the watch recorded, to compare this run with usual ones.
        File(dir, "workouts.csv").printWriter().use { w ->
            w.println("start,end,type,steps,dist,kcal,hr_avg")
            for (x in db.workouts(0, Long.MAX_VALUE)) w.println("${x.start},${x.end},${x.type},${x.steps},${x.dist},${x.kcal},${x.hrAvg}")
        }
        log("Runs written to $dir")
    }

    override fun onResume() {
        super.onResume()
        main.post(ticker)
        val synced = prefs.getString("lastSync", null)
        if (synced != shownSync) {
            // A background sync brought new data since this screen was drawn.
            if (!alarmsDirty) alarms = null
            render()
        }
        autoSync()
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handAnswers?.offer(HandAnswer.CANCEL)
        RunService.onChange = null
        MapService.onChange = null
        maps.forEach { it.destroyAll() }
        super.onDestroy()
    }

    /** The recording notification brings the app back on the Runs tab. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("tab")?.let { t -> tab = Tab.valueOf(t.uppercase()); openRunId = null; render() }
        if (intent.getBooleanExtra("dumpruns", false)) dumpRuns()
        mapHook(intent)
    }

    // ---- Navigation ----

    fun open(p: Period) {
        period = p
        render()
        scroll.scrollTo(0, 0)
    }

    private val swipe by lazy { gestures() }

    private fun gestures() = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (e1 == null || tab == Tab.WATCH || tab == Tab.RUNS) return false
            val dx = e2.x - e1.x
            if (abs(dx) < dp(80) || abs(dx) < abs(e2.y - e1.y) * 2 || abs(vx) < 600) return false
            if (dx < 0 && period.hasNext) open(period.shift(1)) else if (dx > 0) open(period.shift(-1))
            return true
        }
    })

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        swipe.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    /** Calendar picker; jumps to the period of the current range containing the picked day. */
    private fun pickDate() {
        val d = period.latestDay
        DatePickerDialog(this, { _, y, m, day -> open(Period.of(period.range, LocalDate.of(y, m + 1, day))) },
            d.year, d.monthValue - 1, d.dayOfMonth).apply {
            datePicker.maxDate = System.currentTimeMillis()
            show()
        }
    }

    private fun render() {
        shownSync = prefs.getString("lastSync", null)
        renderNav()
        todayPill.visibility = if (tab != Tab.WATCH && tab != Tab.RUNS && !period.containsToday) View.VISIBLE else View.GONE
        syncPill.text = busy ?: if (watchSecret.isEmpty()) "Pair a watch" else "Sync"
        syncPill.alpha = if (busy != null) 0.6f else 1f
        maps.forEach { it.destroyAll() }
        maps.clear()
        body.removeAllViews()
        mapTick = null
        if (tab == Tab.WATCH) return when {
            setupStep != null -> renderSetup()
            settingsOpen -> renderSettings()
            else -> renderWatch()
        }
        if (tab == Tab.RUNS) {
            val run = openRunId?.let(db::run)
            return if (run != null) runScreen.detail(run, body) else runScreen.list(body)
        }

        // Switching range keeps the most recent day of the period being viewed, so Year → Day
        // lands on today (or the last day of a past year), not on 1 January.
        // Day–Year get their own segments; the rarely used multi-year ranges share a fifth one that
        // opens a menu, so the common segments stay wide enough to tap easily.
        val main = listOf(Range.DAY, Range.WEEK, Range.MONTH, Range.YEAR)
        val more = if (period.multiYear) "${period.range.label} ▾" else "More ▾"
        lateinit var rangeBar: LinearLayout
        rangeBar = segmented(main.map { it.label } + more, main.indexOf(period.range).takeIf { it >= 0 } ?: main.size) { i ->
            if (i < main.size) return@segmented open(Period.of(main[i], period.latestDay))
            PopupMenu(this, rangeBar.getChildAt(i)).apply {
                menu.add(0, Range.FIVE_YEARS.ordinal, 0, "5 years")
                menu.add(0, Range.TEN_YEARS.ordinal, 1, "10 years")
                setOnMenuItemClickListener { item ->
                    open(Period.of(Range.entries[item.itemId], period.latestDay))
                    true
                }
                show()
            }
        }
        body.addView(rangeBar)
        val grains = period.range.grains
        val grain = grainFor(period.range)
        body.addView(hrow().apply {
            setPadding(0, dp(6), 0, dp(6))
            addView(arrow("‹", true) { open(period.shift(-1)) })
            addView(label("${period.title()}  ▾", 17f, Pal.TEXT, MEDIUM).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { pickDate() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(arrow("›", period.hasNext) { open(period.shift(1)) })
        })
        if (grains.size > 1) body.addView(segmented(grains.map { it.byLabel }, grains.indexOf(grain)) { i ->
            prefs.edit().putString("grain.${period.range}", grains[i].name).apply()
            render()
        }.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) } })
        when (tab) {
            Tab.ACTIVITY -> ActivityScreen(this, db).build(period, grain, body)
            Tab.SLEEP -> SleepScreen(this, db).build(period, grain, body)
            Tab.VITALS -> VitalsScreen(this, db).build(period, grain, body)
            Tab.RUNS, Tab.WATCH -> {}
        }
    }

    /** The chart bucket size picked for [range] (remembered per range), or its default. */
    private fun grainFor(range: Range): Range =
        prefs.getString("grain.$range", null)?.let { s -> range.grains.firstOrNull { it.name == s } } ?: range.defaultGrain

    private fun arrow(s: String, enabled: Boolean, go: () -> Unit) = label(s, 28f, if (enabled) Pal.TEXT else Pal.GRID).apply {
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(44))
        if (enabled) setOnClickListener { go() }
    }

    private fun renderNav() {
        nav.removeAllViews()
        for (t in Tab.entries) {
            nav.addView(label(t.label, 13f, if (t == tab) Pal.TEXT else Pal.SUB, MEDIUM).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(14))
                val marker = rounded(if (t == tab) Pal.STEPS else Color.TRANSPARENT, dpf(2)).apply { setSize(dp(28), dp(4)) }
                setCompoundDrawablesWithIntrinsicBounds(null, marker, null, null)
                compoundDrawablePadding = dp(8)
                setOnClickListener { tab = t; settingsOpen = false; render(); scroll.scrollTo(0, 0) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    // ---- Watch tab: sync, import, stored data ----

    private fun renderWatch() {
        if (watchSecret.isEmpty()) renderWelcome() else {
            renderWatchCard()
            renderAlarms()
        }
        body.addView(card("Import Withings data").apply {
            addView(label("Pick the data_….zip export from Withings (Settings → Download my data). Re-importing is safe.", 14f, Pal.SUB)
                .apply { setPadding(0, 0, 0, dp(12)) })
            addView(button("Choose export file", busy == null) {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
                }, PICK_ZIP)
            })
        })
        renderMapCard()
        renderLog()
        body.addView(card("Stored on this phone").apply {
            for ((name, table) in listOf("Steps & distance" to "motion", "Sleep stages" to "sleep_state", "Heart rate" to "hr",
                "HRV" to "hrv", "Temperature" to "temp", "Respiratory rate" to "rr", "SpO2" to "spo2")) {
                val (n, range) = db.count(table)
                addView(statRow(name, if (n == 0L) "none" else "${n.toInt().grouped()} · since ${fmtDate(range[0])}"))
            }
            addView(label("Nothing leaves this phone. The app only goes online to download a map you pick, or to check GitHub for an update when you tap the button below.", 13f, Pal.SUB)
                .apply { setPadding(0, dp(10), 0, 0) })
        })
        renderUpdateCard()
    }

    /** Shown until a watch is set up. Pairing comes first; entering a secret is for those who already have one. */
    private fun renderWelcome() = body.addView(card().apply {
        addView(label("Connect your ScanWatch", 20f, Pal.TEXT, BOLD))
        addView(label("See your steps, sleep and heart rate without the Withings app.", 15f, Pal.TEXT)
            .apply { setPadding(0, dp(4), 0, dp(16)) })
        addView(button(busy ?: "Pair a watch", busy == null) { startPairing() })
        addView(label("Needs a factory reset of the watch.", 13f, Pal.SUB).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        })
        addSecretField("I already have its secret", "This is for a watch linked to the Withings app: no reset needed. The README explains how to get its secret from a Bluetooth log.")
    })

    /** A discreet line that unfolds into a field to enter the secret of a watch. */
    private fun LinearLayout.addSecretField(title: String, help: String) {
        addView(label("$title  ${if (secretOpen) "▾" else "›"}", 14f, Pal.SUB, MEDIUM).apply {
            setPadding(0, dp(10), 0, dp(10))
            setOnClickListener { if (busy == null) { secretOpen = !secretOpen; render() } }
        })
        if (!secretOpen) return
        addView(label(help, 14f, Pal.SUB).apply { setPadding(0, 0, 0, dp(12)) })
        val input = EditText(context).apply {
            hint = "Secret"
            setTextColor(Pal.TEXT)
            setHintTextColor(Pal.SUB)
            isSingleLine = true
            background = rounded(Pal.CHIP, dpf(12))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        addView(button("Save and sync", busy == null, primary = false) { saveSecret(input.text.toString().trim()) })
    }

    /** Saves a secret entered by hand, then syncs, which shows whether it's right. */
    private fun saveSecret(secret: String) {
        if (secret.isEmpty()) return
        prefs.edit().putString("secret", secret).commit()
        openSettings(false)
        startSync()
    }

    private fun renderWatchCard() {
        val last = prefs.getString("lastSync", null)?.toLongOrNull()
        val battery = prefs.getString("battery", null)
        body.addView(card().apply {
            addView(label("ScanWatch 2", 20f, Pal.TEXT, BOLD))
            addView(label(buildList {
                add(if (last != null) "Last sync ${fmtTime(last)}" else "Never synced")
                if (battery != null) add("Battery $battery%")
            }.joinToString(" · "), 14f, Pal.SUB).apply { setPadding(0, dp(2), 0, dp(14)) })
            addView(hrow().apply {
                addView(button(busy ?: "Sync now", busy == null) { startSync() },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
                addView(button("⚙", true, primary = false) { openSettings(true) }.apply { contentDescription = "Watch settings" },
                    LinearLayout.LayoutParams(dp(56), -2))
            })
        })
    }

    private fun renderLog() {
        if (logLines.isNotEmpty()) body.addView(card("Log").apply {
            addView(label(logLines.takeLast(40).joinToString("\n"), 12f, Pal.SUB).apply { typeface = Typeface.MONOSPACE })
        })
    }

    // ---- Setup after pairing ----

    private enum class SetupStep { HANDS, GOAL }

    /** The setup page to show on the Watch tab, null when there's none. Saved, so closing the app doesn't lose it. */
    private var setupStep: SetupStep?
        get() = prefs.getString("setup", null)?.let { s -> SetupStep.entries.firstOrNull { it.name == s } }
        set(step) = prefs.edit().putString("setup", step?.name).apply()

    private fun showSetup(step: SetupStep?) {
        setupStep = step
        tab = Tab.WATCH
        openSettings(false)
    }

    /** Two pages, each of which can be skipped: everything here is also under ⚙. */
    private fun renderSetup() {
        val step = setupStep ?: return
        body.addView(label("Set up your watch · ${step.ordinal + 1}/${SetupStep.entries.size}", 20f, Pal.TEXT, BOLD).apply {
            setPadding(dp(4), dp(6), 0, dp(12))
        })
        when (step) {
            SetupStep.HANDS -> body.addView(card("Hands").apply {
                addView(label("Check that the hands are aligned, so the watch shows the right time. They will turn to 12, " +
                    "and you can correct them with the crown if they're off.", 15f, Pal.TEXT).apply { setPadding(0, 0, 0, dp(16)) })
                addView(button(busy ?: "Align hands", busy == null) { startAligning { showSetup(SetupStep.GOAL) } })
                addView(skip("Skip") { showSetup(SetupStep.GOAL) })
            })
            SetupStep.GOAL -> body.addView(card("Daily step goal").apply {
                val o = options ?: savedOptions()
                addGoal(o)
                addView(label("This also sets the watch to ${java.util.Locale.forLanguageTag(o.language).getDisplayLanguage(java.util.Locale.ENGLISH)}, " +
                    "${if (o.metric) "kilometres" else "miles"} and a ${if (o.clock24) "24" else "12"}-hour clock. " +
                    "You can change all of it later with ⚙ on the Watch tab.", 14f, Pal.SUB).apply { setPadding(0, 0, 0, dp(16)) })
                addView(button(busy ?: "Save to watch", busy == null) { saveOptions(o) { showSetup(null) } })
                addView(skip("Skip") { showSetup(null) })
            })
        }
        renderLog()
    }

    private fun skip(s: String, go: () -> Unit) = button(s, busy == null, primary = false, go = go).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    // ---- Watch settings page ----

    private fun openSettings(open: Boolean) {
        settingsOpen = open
        secretOpen = false
        options = null
        render()
        scroll.scrollTo(0, 0)
    }

    /** The settings last saved to the watch, or the phone's own if none were. */
    internal fun savedOptions(): WatchOptions = prefs.getString("options", null)?.let(WatchOptions::fromJson)
        ?: WatchOptions.fromPhone(java.util.Locale.getDefault(), DateFormat.is24HourFormat(this))

    private fun edit(new: WatchOptions) {
        if (busy == null) { options = new; render() }
    }

    /** The step goal between − and + buttons. */
    private fun LinearLayout.addGoal(o: WatchOptions) = addView(hrow().apply {
        fun step(by: Int) = edit(o.copy(stepGoal = (o.stepGoal + by).coerceIn(WatchOptions.GOALS)))
        addView(button("−", busy == null, primary = false) { step(-500) }.apply { contentDescription = "Lower the goal" },
            LinearLayout.LayoutParams(dp(56), -2))
        addView(label(o.stepGoal.grouped(), 22f, Pal.TEXT, BOLD).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(button("+", busy == null, primary = false) { step(500) }.apply { contentDescription = "Raise the goal" },
            LinearLayout.LayoutParams(dp(56), -2))
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

    private fun renderSettings() {
        val o = options ?: savedOptions()
        fun LinearLayout.choice(title: String, names: List<String>, selected: Int, pick: (Int) -> Unit) {
            addView(label(title, 14f, Pal.SUB).apply { setPadding(0, dp(6), 0, dp(6)) })
            addView(segmented(names, selected, pick), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        body.addView(label("‹  Watch", 16f, Pal.TEXT, MEDIUM).apply {
            setPadding(dp(4), dp(6), 0, dp(10))
            setOnClickListener { openSettings(false) }
        })
        body.addView(card("Display and goal").apply {
            val languages = WatchOptions.LANGUAGES
            choice("Language", languages.map { it.uppercase() }, languages.indexOf(o.language)) { edit(o.copy(language = languages[it])) }
            choice("Distance", listOf("km", "miles"), if (o.metric) 0 else 1) { edit(o.copy(metric = it == 0)) }
            choice("Clock", listOf("24 h", "12 h"), if (o.clock24) 0 else 1) { edit(o.copy(clock24 = it == 0)) }
            addView(label("Daily step goal", 14f, Pal.SUB).apply { setPadding(0, dp(6), 0, dp(6)) })
            addGoal(o)
            addView(button(busy ?: "Save to watch", busy == null) { saveOptions(o) })
        })
        body.addView(card("Time").apply {
            addView(label("Every sync sets the watch to the phone's time.", 14f, Pal.SUB).apply { setPadding(0, 0, 0, dp(12)) })
            addView(hrow().apply {
                addView(button("Align hands", busy == null, primary = false) { startAligning() },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
                addView(button("Set time now", busy == null, primary = false) { setWatchTime() }, LinearLayout.LayoutParams(0, -2, 1f))
            })
        })
        body.addView(card("Watch secret").apply {
            addView(label("Saved (…${watchSecret.takeLast(4)}). It's used to recognise and log in to your watch.", 14f, Pal.SUB)
                .apply { setPadding(0, 0, 0, dp(12)) })
            addView(button("Replace watch", busy == null, primary = false) { startPairing() })
            addView(label("Your history stays in the app. MitWit will no longer be able to sync the current watch.", 13f, Pal.SUB)
                .apply { setPadding(0, dp(8), 0, dp(8)) })
            addSecretField("Enter another secret", "This replaces the saved one. Without a copy of it, MitWit can't sync the watch it belongs to.")
        })
        renderLog()
    }

    /** Aligns the hands with the watch connected throughout, then sets the time so they show it. Runs [onDone] unless cancelled. */
    private fun startAligning(onDone: () -> Unit = {}) = withWatch {
        val answers = LinkedBlockingQueue<HandAnswer>()
        handAnswers = answers
        background("Connecting…") {
            val client = WatchClient(this, ::log)
            client.session(watchSecret) {
                log("Moving the hands…")
                val done = alignHands(client.wppSession()) { step -> askAboutHands(step, answers) }
                WatchSettings(client, ::log).setTime()
                log(if (done) "Hands aligned" else "Hand alignment cancelled")
                if (done) main.post(onDone)
            }
        }
    }

    /** Shows the question for [step] and waits for the answer; no answer in [HAND_MINUTES] cancels. Call from a worker thread. */
    private fun askAboutHands(step: HandStep, answers: LinkedBlockingQueue<HandAnswer>): HandAnswer {
        val (title, text) = when (step) {
            HandStep.CHECK -> "Are all hands in place?" to
                "Wait for the hands to stop. The hour and minute hands should both point at 12, and the small activity hand at 100%."
            HandStep.HOUR -> "Hand 1/3: Hour hand (short hand)" to
                "Turn the crown on the watch until the short hand points at 12.\n\n$CROWN_TIP"
            HandStep.MINUTE -> "Hand 2/3: Minute hand (long hand)" to
                "Turn the crown until the long hand points at 12.\n\n$CROWN_TIP"
            HandStep.ACTIVITY -> "Hand 3/3: Activity hand (small dial)" to
                "Turn the crown until the hand of the small dial points at 100%.\n\n$CROWN_TIP"
        }
        log(title)
        var dialog: android.app.AlertDialog? = null
        main.post {
            if (isFinishing || isDestroyed) { answers.offer(HandAnswer.CANCEL); return@post }
            dialog = android.app.AlertDialog.Builder(this).setTitle(title).setMessage(text).setCancelable(false)
                .setPositiveButton(if (step == HandStep.CHECK) "Yes" else "Done") { _, _ -> answers.offer(HandAnswer.YES) }
                .setNegativeButton("Cancel") { _, _ -> answers.offer(HandAnswer.CANCEL) }
                .apply { if (step == HandStep.CHECK) setNeutralButton("No, adjust") { _, _ -> answers.offer(HandAnswer.NO) } }
                .show()
        }
        val answer = answers.poll(HAND_MINUTES, TimeUnit.MINUTES) ?: HandAnswer.CANCEL
        main.post { dialog?.dismiss() }
        return answer
    }

    /** Sends [wanted] to the watch. Runs [onDone] if it accepted everything. */
    private fun saveOptions(wanted: WatchOptions, onDone: () -> Unit = {}) = withWatch {
        background("Saving settings…") {
            val client = WatchClient(this, ::log)
            val refused = client.session(watchSecret) { WatchSettings(client, ::log).writeOptions(wanted) }
            if (refused.isEmpty()) {
                prefs.edit().putString("options", wanted.toJson()).apply()
                log("Settings saved")
                main.post { options = null; onDone() }
            } else log("Not saved: the watch refused the ${refused.joinToString(" and the ")}")
        }
    }

    // ---- Updates from GitHub Releases ----

    private val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }
    /** Result of the last update check: a newer release, or a message to show. */
    private var update: Updater.Release? = null
    private var updateNote: String? = null

    private fun renderUpdateCard() = body.addView(card("App").apply {
        addView(statRow("MitWit version", version))
        updateNote?.let { addView(label(it, 14f, Pal.SUB).apply { setPadding(0, dp(4), 0, dp(12)) }) }
        val r = update
        if (r != null) addView(button("Download and install ${r.version}", busy == null) { installUpdate(r) })
        else addView(button("Check for updates", busy == null && updateNote != CHECKING, primary = false) { checkForUpdate() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    })

    private fun checkForUpdate() {
        updateNote = CHECKING
        render()
        Thread {
            val (rel, note) = try {
                val latest = Updater.latest()
                if (Updater.isNewer(latest.version, version)) latest to "Version ${latest.version} is available."
                else null to "You have the latest version (${latest.version} is the newest release)."
            } catch (e: Exception) {
                null to "Couldn't check for updates: ${e.message}"
            }
            main.post { update = rel; updateNote = note; render() }
        }.start()
    }

    /** Android only installs from apps the user has allowed; send them to that switch first. */
    private fun installUpdate(r: Updater.Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            android.widget.Toast.makeText(this, "Allow MitWit to install apps, then come back and tap install again", android.widget.Toast.LENGTH_LONG).show()
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName")))
            return
        }
        background("Downloading update…") {
            Updater.install(this, r) { pct -> log("Downloading update… $pct%") }
            log("Downloaded ${r.version}; confirm the install")
        }
    }

    // ---- Offline map ----

    private fun renderMapCard() = body.addView(card("Offline map").apply {
        val name = prefs.getString("mapName", null)
        addView(label(
            if (mapFile.exists() && name != null) "Using $name (${mapFile.length() / 1_000_000} MB). Run maps show streets from it, drawn on the phone."
            else "Runs show only the route line until you add a map. Search for your country or region and download it once.",
            14f, Pal.SUB,
        ).apply { setPadding(0, 0, 0, dp(12)) })
        MapService.error?.let { addView(label("Download failed: $it", 14f, Pal.SUB).apply { setPadding(0, 0, 0, dp(12)) }) }

        val d = MapService.current
        if (d != null) {
            addView(label("Downloading ${d.label}", 16f, Pal.TEXT, MEDIUM))
            val bar = android.widget.ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
            addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            val status = label("", 14f, Pal.SUB).apply { setPadding(0, dp(4), 0, dp(12)) }
            addView(status)
            mapTick = {
                bar.isIndeterminate = d.total == 0L
                if (d.total > 0) bar.progress = (d.done.get() * 1000 / d.total).toInt()
                status.text = d.status()
            }
            mapTick?.invoke()
            addView(button("Cancel download", true, primary = false) {
                startService(Intent(this@MainActivity, MapService::class.java).setAction(MapService.CANCEL))
            })
            return@apply
        }

        val results = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        fun show(q: String) {
            results.removeAllViews()
            for (m in MapEntry.search(mapIndex, q).take(25)) results.addView(hrow().apply {
                setPadding(0, dp(10), 0, dp(10))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(m.name, 16f, Pal.TEXT, MEDIUM))
                    if (m.region.isNotEmpty()) addView(label(m.region, 13f, Pal.SUB))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(label(mb(m.bytes), 14f, Pal.SUB))
                setOnClickListener { confirmMapDownload(m) }
            })
        }
        val search = EditText(this@MainActivity).apply {
            hint = "Search maps, e.g. South Africa"
            setTextColor(Pal.TEXT)
            setHintTextColor(Pal.SUB)
            isSingleLine = true
            background = rounded(Pal.CHIP, dpf(12))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setText(mapQuery)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    mapQuery = s.toString()
                    show(mapQuery)
                }
            })
        }
        addView(search, LinearLayout.LayoutParams(-1, -2))
        addView(results)
        show(mapQuery)
        addView(button(if (mapFile.exists()) "Or replace with a .map file" else "Or choose a .map file", busy == null, primary = false) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, PICK_MAP)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    })

    private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${bytes / 1_000_000} MB"

    private fun confirmMapDownload(m: MapEntry) {
        val km = MapService.AROUND_KM.toInt()
        android.app.AlertDialog.Builder(this)
            .setTitle(m.name + if (mapFile.exists()) " (replaces the current map)" else "")
            .setItems(arrayOf("Only ${km * 2} × ${km * 2} km around you", "Whole map (${mb(m.bytes)})")) { _, which ->
                val intent = Intent(this, MapService::class.java).putExtra("path", m.path).putExtra("bytes", m.bytes)
                if (which == 1) startForegroundService(intent)
                else withLocation { lat, lon -> startForegroundService(intent.putExtra("lat", lat).putExtra("lon", lon)) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The phone's latest known position, or a fresh GPS fix if it has none. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun withLocation(done: (Double, Double) -> Unit) = withPermissions(
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
    ) {
        val lm = getSystemService(android.location.LocationManager::class.java)
        val last = lm.allProviders.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (last != null) return@withPermissions done(last.latitude, last.longitude)
        android.widget.Toast.makeText(this, "Finding your location…", android.widget.Toast.LENGTH_SHORT).show()
        lm.getCurrentLocation(android.location.LocationManager.GPS_PROVIDER, null, mainExecutor) { l ->
            if (l != null) done(l.latitude, l.longitude)
            else android.widget.Toast.makeText(this, "Couldn't get your location", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // ---- Alarms ----

    private fun renderAlarms() = body.addView(card("Alarms").apply {
        if (alarms == null) alarms = prefs.getString("alarms", null)?.let { Alarm.listFromJson(it).toMutableList() }
        val list = alarms
        if (list == null) {
            addView(label("Sync once to read the alarms set on your watch; saving replaces the whole list.", 14f, Pal.SUB))
            return@apply
        }
        if (list.isEmpty()) addView(label("No alarms.", 14f, Pal.SUB).apply { setPadding(0, 0, 0, dp(8)) })
        list.forEachIndexed { i, a -> addView(alarmRow(list, i, a)) }
        addView(hrow().apply {
            setPadding(0, dp(8), 0, 0)
            addView(button("Add alarm", busy == null, primary = false) {
                pickTime(7, 0) { h, m -> list.add(Alarm(h, m, days = WEEKDAYS)); alarmsChanged() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            addView(button(if (alarmsDirty) "Save to watch" else "Saved", busy == null && alarmsDirty) { saveAlarms(list) },
                LinearLayout.LayoutParams(0, -2, 1f))
        })
    })

    private fun alarmRow(list: MutableList<Alarm>, i: Int, a: Alarm) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(4), 0, dp(14))
        addView(hrow().apply {
            addView(label("%02d:%02d".format(a.hour, a.minute), 34f, if (a.enabled) Pal.TEXT else Pal.SUB, BOLD).apply {
                setOnClickListener { pickTime(a.hour, a.minute) { h, m -> list[i] = a.copy(hour = h, minute = m); alarmsChanged() } }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(chip(if (a.enabled) "On" else "Off", a.enabled) { list[i] = a.copy(enabled = !a.enabled); alarmsChanged() })
            addView(chip("✕", false) { list.removeAt(i); alarmsChanged() },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        })
        val note = listOfNotNull(
            a.name.ifEmpty { null },
            if (a.days == 0) "Once" else null,
            if (a.smartWake > 0) "Smart wake ${a.smartWake} min" else null,
        )
        if (note.isNotEmpty()) addView(label(note.joinToString(" · "), 13f, Pal.SUB).apply { setPadding(0, 0, 0, dp(6)) })
        addView(hrow().apply {
            for ((d, bit) in WatchSettings.WEEK) {
                addView(chip(d, (a.days and bit) != 0) { list[i] = a.copy(days = a.days xor bit); alarmsChanged() }.apply {
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) })
            }
        })
    }

    private fun chip(s: String, on: Boolean, go: () -> Unit) = label(s, 14f, if (on) Pal.BG else Pal.SUB, MEDIUM).apply {
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = rounded(if (on) Pal.STEPS else Pal.CHIP, dpf(12))
        setOnClickListener { if (busy == null) go() }
    }

    private fun pickTime(h: Int, m: Int, done: (Int, Int) -> Unit) =
        TimePickerDialog(this, { _, hh, mm -> done(hh, mm) }, h, m, DateFormat.is24HourFormat(this)).show()

    private fun alarmsChanged() {
        alarmsDirty = true
        render()
    }

    private fun saveAlarms(list: List<Alarm>) = withBluetooth {
        val wanted = list.toList()
        background("Saving alarms…") {
            val client = WatchClient(this, ::log)
            val onWatch = client.session(watchSecret) {
                val s = WatchSettings(client, ::log)
                s.setTime()
                s.writeAlarms(wanted)
                s.readAlarms()
            }
            prefs.edit().putString("alarms", Alarm.listToJson(onWatch)).apply()
            main.post { alarms = null; alarmsDirty = false }
        }
    }

    private fun setWatchTime() = withWatch {
        background("Setting time…") {
            val client = WatchClient(this, ::log)
            client.session(watchSecret) { WatchSettings(client, ::log).setTime() }
        }
    }

    /** Explains how to reset the watch, which it needs before it accepts a new phone, then scans. */
    private fun startPairing() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Reset the watch first")
            .setMessage(
                "A watch that's still linked to an account refuses to pair. Resetting it ERASES everything on it that " +
                    "hasn't been synced yet. If the Withings app still works, sync there first.\n\n" +
                    "1. In the phone's Bluetooth settings, forget the ScanWatch if it's listed.\n" +
                    "2. On the watch, hold the button for 5 seconds until a menu appears. Keep holding if an ECG or workout screen shows first.\n" +
                    "3. Press the button until you see \"Factory Reset\", then hold it for 1 second.\n" +
                    "4. Press 5 times to confirm. This can't be undone.\n" +
                    "5. Wait for \"Hello!\". If it doesn't appear, the reset failed: do it again.\n\n" +
                    "Then hold the watch next to the phone. Pairing is experimental and may not work with your watch.",
            )
            .setPositiveButton("It's reset, scan") { _, _ -> scanAndPair() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Pairs a reset ScanWatch 2 without the Withings app: scan for nearby watches, let the
     * user pick and confirm one, associate it, then run a first sync.
     */
    private fun scanAndPair() = withBluetooth {
        background("Scanning for watches…") {
            val client = WatchClient(this, ::log)
            val candidates = client.scanForPairing()
            if (candidates.isEmpty()) log("No watch found nearby. Make sure it's reset and close by, then try again.")
            else main.post { if (!isFinishing && !isDestroyed) confirmPairing(client, candidates) }
        }
    }

    /** Shows the candidate list, then a confirmation dialog, then runs the association. */
    private fun confirmPairing(client: WatchClient, candidates: List<Pair<BluetoothDevice, Int>>) {
        val names = candidates.map { (d, rssi) ->
            "${d.address}  ${rssi} dBm${d.name?.let { "  $it" } ?: ""}"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Choose your watch")
            .setItems(names) { _, which ->
                val (device, rssi) = candidates[which]
                android.app.AlertDialog.Builder(this)
                    .setTitle("Pair ${device.address}?")
                    .setMessage("Check this is YOUR watch and that it has been reset (unlinked in the Withings app, or factory-reset). " +
                        "Signal $rssi dBm." +
                        (if (rssi < WatchClient.WEAK_PAIRING_RSSI) " That's weak for a watch next to the phone: it may be someone else's." else "") +
                        if (watchSecret.isEmpty()) "" else "\n\nThis replaces the saved secret (…${watchSecret.takeLast(4)}). Without a copy of it, MitWit can't sync the watch it belongs to.")
                    .setPositiveButton("Pair") { _, _ -> runPairing(client, device) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Associates the watch, syncs, then opens the setup pages. A secret saved by a pairing that fails partway may still work. */
    private fun runPairing(client: WatchClient, device: BluetoothDevice) {
        openSettings(false) // The Watch tab shows how it goes.
        background("Pairing…") {
            var saved = false
            val secret = try {
                client.exclusive {
                    client.connectTo(device)
                    Pairing.associate(client.wppSession(), { prefs.edit().putString("secret", it).commit(); saved = true }, ::log)
                }
            } catch (e: Exception) {
                log("Pairing failed: ${e.message}")
                if (saved) log("If the watch shows \"Hello!\", pair it again with \"Replace watch\" under ⚙. Otherwise try Sync: it may already have the new secret, which is saved.")
                return@background
            } finally {
                client.disconnect()
            }
            log("Starting the first sync…")
            try { sync(secret) } finally { main.post { showSetup(SetupStep.HANDS) } }
        }
    }

    internal fun button(s: String, enabled: Boolean, primary: Boolean = true, go: () -> Unit) =
        label(s, 16f, if (enabled && primary) Pal.BG else if (enabled) Pal.TEXT else Pal.SUB, MEDIUM).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(14))
            background = rounded(if (enabled && primary) Pal.STEPS else Pal.CHIP, dpf(14))
            if (enabled) setOnClickListener { go() }
        }

    private fun fmtTime(t: Long) = Instant.ofEpochSecond(t).atZone(db.zone).format(DateTimeFormatter.ofPattern("EEE d MMM HH:mm"))
    private fun fmtDate(t: Long) = Instant.ofEpochSecond(t).atZone(db.zone).format(DateTimeFormatter.ofPattern("d MMM yyyy"))

    private fun log(s: String) {
        android.util.Log.i("MitWit", s)
        main.post {
            logLines.add(s)
            if (busy != null) { busy = s.take(28); syncPill.text = busy }
        }
    }

    /** Runs [work] on a worker thread with the sync pill showing progress, then re-renders. */
    private fun background(title: String, work: () -> Unit) {
        if (busy != null) return
        busy = title
        logLines.clear()
        render()
        Thread {
            try { work() } catch (e: Exception) { log("Failed: ${e.message}") }
            main.post { busy = null; render() }
        }.start()
    }

    /** Runs [action] once [required] are granted, asking for them (plus [optional]) first if needed. */
    private fun withPermissions(required: List<String>, optional: List<String> = emptyList(), action: () -> Unit) {
        if (required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return action()
        pendingPermission = action
        pendingRequired = required
        requestPermissions((required + optional).toTypedArray(), 1)
    }

    /** Runs [action] once Bluetooth permissions are granted and Bluetooth is on, asking Android to turn it on if it's off. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun withBluetooth(action: () -> Unit) =
        withPermissions(listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)) {
            val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
            when {
                adapter == null -> android.widget.Toast.makeText(this, "This phone has no Bluetooth", android.widget.Toast.LENGTH_LONG).show()
                adapter.isEnabled -> action()
                else -> {
                    pendingBluetooth = action
                    startActivityForResult(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BT)
                }
            }
        }

    // ---- Runs ----

    internal fun openRun(id: Long?) {
        openRunId = id
        render()
        scroll.scrollTo(0, 0)
    }

    internal fun startRun() = withPermissions(
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        listOf(Manifest.permission.POST_NOTIFICATIONS),
    ) { startForegroundService(Intent(this, RunService::class.java)) }

    internal fun stopRun() {
        startService(Intent(this, RunService::class.java).setAction(RunService.STOP))
    }

    internal fun exportGpx(id: Long) {
        val r = db.run(id) ?: return
        pendingExport = id
        val day = Instant.ofEpochSecond(r.start).atZone(db.zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm"))
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/gpx+xml"
            putExtra(Intent.EXTRA_TITLE, "run-$day.gpx")
        }, EXPORT_GPX)
    }

    internal fun confirmDeleteRun(id: Long) {
        android.app.AlertDialog.Builder(this)
            .setMessage("Delete this run? Its GPS track is only stored on this phone.")
            .setPositiveButton("Delete") { _, _ -> db.deleteRun(id); openRun(null) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Copies the picked Mapsforge file into app storage (replacing any previous one). */
    private fun importMap(uri: android.net.Uri) {
        val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "map"
        if (!name.endsWith(".map")) {
            android.widget.Toast.makeText(this, "$name is not a Mapsforge .map file", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        background("Copying map…") {
            mapFile.parentFile!!.mkdirs()
            val tmp = File(mapFile.parentFile, "incoming.tmp")
            contentResolver.openInputStream(uri)!!.use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
            if (!tmp.renameTo(mapFile)) throw java.io.IOException("Couldn't save the map file")
            prefs.edit().putString("mapName", name).apply()
            log("Map saved: $name")
        }
    }

    private fun startSync() = withWatch {
        background("Syncing…") { sync(watchSecret) }
    }

    /** Runs [action] once Bluetooth is ready, or shows how to connect a watch if none is set up yet. */
    private fun withWatch(action: () -> Unit) {
        if (busy != null) return
        if (watchSecret.isEmpty()) showWelcome() else withBluetooth(action)
    }

    /** The Watch tab, which without a watch starts with how to connect one. */
    private fun showWelcome() {
        tab = Tab.WATCH
        openSettings(false)
    }

    /**
     * Syncs when the app is opened if the last sync is old enough. Unlike the Sync button it
     * never asks for anything: without a secret, permissions or Bluetooth it does nothing.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun autoSync() {
        if (busy != null || watchSecret.isEmpty()) return
        val lastSync = prefs.getString("lastSync", null)?.toLongOrNull() ?: 0L
        if (!autoSyncDue(System.currentTimeMillis() / 1000, lastSync, lastSyncTry)) return
        val allowed = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (!allowed || getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled != true) return
        background("Syncing…") { sync(watchSecret) }
    }

    /** One sync; call from a worker thread. */
    private fun sync(secret: String) {
        lastSyncTry = System.currentTimeMillis() / 1000
        SyncJob.schedule(this)
        Sync(WatchClient(this, ::log), db, { k, v -> prefs.edit().putString(k, v).apply() }, ::log).run(secret)
        // Show the alarms just read from the watch, unless there are unsaved edits.
        main.post { if (!alarmsDirty) alarms = null }
    }

    private fun importFrom(open: () -> java.io.InputStream) = background("Importing…") {
        open().use { Importer(db, ::log).run(it) }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        val action = pendingPermission
        pendingPermission = null
        if (pendingRequired.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) action?.invoke()
    }

    @Deprecated("Activity result API needs AndroidX; the platform callback is enough here.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == ENABLE_BT) {
            val action = pendingBluetooth
            pendingBluetooth = null
            if (resultCode == RESULT_OK) action?.invoke()
            return
        }
        val uri = data?.data
        if (requestCode == PICK_ZIP && resultCode == RESULT_OK && uri != null) {
            tab = Tab.WATCH
            importFrom { contentResolver.openInputStream(uri)!! }
        }
        if (requestCode == PICK_MAP && resultCode == RESULT_OK && uri != null) {
            tab = Tab.WATCH
            importMap(uri)
        }
        val run = pendingExport?.let(db::run)
        if (requestCode == EXPORT_GPX && resultCode == RESULT_OK && uri != null && run != null) {
            val end = run.end ?: (System.currentTimeMillis() / 1000)
            contentResolver.openOutputStream(uri)!!.use {
                it.write(RunScreen.gpx(run, db.fixes(run.id), db.points("hr", "bpm", run.start, end + 60)).toByteArray())
            }
            android.widget.Toast.makeText(this, "GPX saved", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val PICK_ZIP = 2
        const val PICK_MAP = 3
        const val EXPORT_GPX = 4
        const val ENABLE_BT = 5
        const val CHECKING = "Checking GitHub for a newer release…"
        /** Monday to Friday in the watch's day bits. */
        const val WEEKDAYS = 0x3E
        const val HAND_MINUTES = 5L
        const val CROWN_TIP = "The watch gives a short vibration for each step the crown moves the hand."
        /** When a sync was last started, in Unix seconds. Kept across screen rotations, which recreate the activity. */
        @Volatile private var lastSyncTry = 0L
    }
}

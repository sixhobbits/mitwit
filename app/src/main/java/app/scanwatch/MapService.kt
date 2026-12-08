package app.scanwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** A Mapsforge map from the bundled index (assets/maps.tsv, made by tools/map_index.py). */
data class MapEntry(val path: String, val bytes: Long) {
    val name get() = pretty(path.substringAfterLast('/').removeSuffix(".map"))
    val region get() = path.substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }.joinToString(" / ", transform = ::pretty)
    private val words = path.removeSuffix(".map").replace('-', ' ').replace('/', ' ')

    fun matches(query: List<String>) = query.all { words.contains(it) }

    companion object {
        private fun pretty(s: String) = s.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

        fun load(ctx: Context) = ctx.assets.open("maps.tsv").bufferedReader().readLines().map {
            val (p, b) = it.split('\t')
            MapEntry(p, b.toLong())
        }

        /**
         * Maps whose path contains every word of [q]; maps with more of the words in their own
         * name come first (South Africa before South Sudan in Africa), then shorter names.
         */
        fun search(all: List<MapEntry>, q: String): List<MapEntry> {
            val words = q.lowercase().split(' ', '-').filter { it.isNotEmpty() }
            if (words.isEmpty()) return emptyList()
            return all.filter { it.matches(words) }.sortedWith(compareBy(
                { m -> -words.count { m.name.lowercase().contains(it) } },
                { m -> !m.name.lowercase().startsWith(words[0]) },
                { m -> m.path.length },
            ))
        }
    }
}

/**
 * Downloads a map into app storage as a foreground service, so it carries on with the app
 * in the background. This is the only network access in the app. The file is fetched in
 * [PARTS] byte ranges at once from a mirror of download.mapsforge.org: a single connection
 * to either server from South Africa manages about 1 MB/s. With a location it fetches only
 * the area around it (see [MapCrop]).
 */
class MapService : Service() {
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) { current?.cancelled = true; return START_NOT_STICKY }
        val path = intent?.getStringExtra("path")
        if (current != null || path == null) return START_NOT_STICKY
        val box = if (intent.hasExtra("lat")) MapCrop.around(intent.getDoubleExtra("lat", 0.0), intent.getDoubleExtra("lon", 0.0), AROUND_KM) else null
        val d = Download(MapEntry(path, intent.getLongExtra("bytes", 0)), box)
        current = d
        error = null
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Map download", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTE_ID, note(d), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val notifier = object : Runnable {
            override fun run() {
                if (current !== d) return
                getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(d))
                main.postDelayed(this, 2000)
            }
        }
        main.postDelayed(notifier, 2000)
        onChange?.invoke()
        thread {
            try {
                download(d)
            } catch (e: Exception) {
                if (!d.cancelled) error = "${d.label}: ${e.message ?: e.javaClass.simpleName}"
            }
            File(filesDir, "map/download.part").delete()
            main.post {
                current = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                onChange?.invoke()
            }
        }
        return START_NOT_STICKY
    }

    private fun download(d: Download) {
        val url = URL(MIRROR + d.entry.path)
        val dir = File(filesDir, "map").apply { mkdirs() }
        val part = File(dir, "download.part")
        if (d.box != null) {
            // Only the blocks inside the box: index and header first, then a range per row of blocks.
            val crop = MapCrop { from, len ->
                val out = java.io.ByteArrayOutputStream(len)
                fetch(url, from, from + len - 1, d) { b, n -> out.write(b, 0, n) }
                if (d.cancelled) throw IOException("cancelled")
                out.toByteArray()
            }
            val (size, write) = crop.plan(crop.header(), d.box)
            checkSpace(dir, size)
            d.total = size
            RandomAccessFile(part, "rw").use { write(it, d.done) }
        } else {
            val total = open(url).run {
                requestMethod = "HEAD"
                try {
                    if (responseCode != 200) throw IOException("server returned $responseCode")
                    contentLengthLong
                } finally { disconnect() }
            }
            checkSpace(dir, total)
            d.total = total
            RandomAccessFile(part, "rw").use { it.setLength(total) }
            val chunk = (total + PARTS - 1) / PARTS
            val failures = java.util.concurrent.ConcurrentLinkedQueue<Exception>()
            (0 until PARTS).map { i ->
                thread {
                    try {
                        RandomAccessFile(part, "rw").use { f ->
                            f.seek(i * chunk)
                            fetch(url, i * chunk, minOf(total, (i + 1) * chunk) - 1, d) { b, n -> f.write(b, 0, n); d.done.addAndGet(n.toLong()) }
                        }
                    } catch (e: Exception) { failures.add(e) }
                }
            }.forEach { it.join() }
            failures.peek()?.let { if (!d.cancelled) throw it }
        }
        if (d.cancelled) return
        if (!part.renameTo(mapFile(this))) throw IOException("couldn't save the map file")
        getSharedPreferences("meta", MODE_PRIVATE).edit().putString("mapName", d.label).apply()
    }

    private fun checkSpace(dir: File, bytes: Long) {
        if (dir.usableSpace < bytes + 50_000_000) throw IOException("not enough free space (needs ${bytes / 1_000_000} MB)")
    }

    /**
     * Streams bytes [from]..[to] of [url] into [sink] in order, reconnecting where it left off
     * if the connection drops (up to 5 failures in a row).
     */
    private fun fetch(url: URL, from: Long, to: Long, d: Download, sink: (ByteArray, Int) -> Unit) {
        var pos = from
        var failures = 0
        val buf = ByteArray(64 * 1024)
        while (pos <= to && !d.cancelled) {
            val c = open(url)
            try {
                c.setRequestProperty("Range", "bytes=$pos-$to")
                if (c.responseCode != 206) throw IOException("server returned ${c.responseCode}")
                c.inputStream.use { input ->
                    while (!d.cancelled) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink(buf, n)
                        pos += n
                        failures = 0
                    }
                }
            } catch (e: IOException) {
                if (++failures >= 5 || d.cancelled) throw e
                Thread.sleep(2000L * failures)
            } finally { c.disconnect() }
        }
    }

    private fun open(url: URL) = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "MitWit")
    }

    private fun note(d: Download): Notification {
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, MainActivity::class.java).putExtra("tab", "watch").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 2, Intent(this, MapService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Downloading map: ${d.label}")
            .setContentText(d.status())
            .setProgress(1000, if (d.total > 0) (d.done.get() * 1000 / d.total).toInt() else 0, d.total == 0L)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    /** A whole map, or with [box] only that area of it. */
    class Download(val entry: MapEntry, val box: DoubleArray?) {
        val label = if (box == null) entry.name else "${entry.name}, ${AROUND_KM.toInt()} km around you"
        @Volatile var total = 0L
        val done = AtomicLong()
        @Volatile var cancelled = false
        private val started = SystemClock.elapsedRealtime()

        fun status(): String {
            if (total == 0L) return "Starting…"
            val secs = (SystemClock.elapsedRealtime() - started) / 1000.0
            val rate = done.get() / secs.coerceAtLeast(1.0)
            val left = if (rate > 0) ((total - done.get()) / rate).toLong() else 0
            return "%d of %d MB · %.1f MB/s · %s left".format(done.get() / 1_000_000, total / 1_000_000, rate / 1_000_000,
                if (left >= 60) "${left / 60} min" else "$left s")
        }
    }

    companion object {
        const val CANCEL = "cancel"
        /** Half the side of the square downloaded around you. */
        const val AROUND_KM = 50.0
        private const val MIRROR = "https://ftp-stud.hs-esslingen.de/pub/Mirrors/download.mapsforge.org/maps/v5/"
        private const val PARTS = 8
        private const val CHANNEL = "map"
        private const val NOTE_ID = 2

        fun mapFile(ctx: Context) = File(ctx.filesDir, "map/area.map")

        @Volatile var current: Download? = null
            private set
        /** Why the last download failed, until the next one starts. */
        @Volatile var error: String? = null
        /** Called on the main thread when a download starts, finishes, fails or is cancelled. */
        var onChange: (() -> Unit)? = null
    }
}

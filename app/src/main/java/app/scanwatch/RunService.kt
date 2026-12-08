package app.scanwatch

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Records a run with the phone's own GPS (LocationManager's GPS provider, not Google's
 * fused location), one fix a second, straight into the local database. Runs as a
 * foreground service so it keeps recording with the screen off.
 */
class RunService : Service(), LocationListener {
    private lateinit var db: Db
    private val main = Handler(Looper.getMainLooper())
    private var runId = 0L
    private var lastNotified = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stop(); return START_NOT_STICKY }
        if (live != null) return START_NOT_STICKY
        db = Db(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Run recording", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTE_ID, note("Waiting for GPS…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        val now = System.currentTimeMillis()
        runId = db.startRun(now / 1000)
        live = Live(runId, now)
        getSystemService(LocationManager::class.java)
            .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        main.post { onChange?.invoke() }
        return START_NOT_STICKY
    }

    override fun onLocationChanged(l: Location) {
        val alt = when {
            l.hasMslAltitude() -> l.mslAltitudeMeters
            l.hasAltitude() -> l.altitude
            else -> null
        }
        val altAcc = when {
            l.hasMslAltitude() && l.hasMslAltitudeAccuracy() -> l.mslAltitudeAccuracyMeters
            l.hasVerticalAccuracy() -> l.verticalAccuracyMeters
            else -> null
        }
        val f = Fix(l.time, l.latitude, l.longitude, alt, if (l.hasAccuracy()) l.accuracy else 999f, altAcc,
            if (l.hasSpeed()) l.speed else null)
        db.addFix(runId, f)
        val lv = live ?: return
        synchronized(lv.fixes) { lv.fixes.add(f) }
        val now = System.currentTimeMillis()
        if (now - lastNotified >= 5000) {
            lastNotified = now
            val s = lv.stats()
            getSystemService(NotificationManager::class.java)
                .notify(NOTE_ID, note("%.2f km · %s · %s /km".format(s.distance / 1000, clock((now - lv.startMs) / 1000.0), pace(s.avgPace))))
        }
    }

    private fun stop() {
        getSystemService(LocationManager::class.java).removeUpdates(this)
        live?.let { lv ->
            val s = lv.stats()
            db.finishRun(lv.runId, System.currentTimeMillis() / 1000, s.distance, s.movingSecs.toLong())
        }
        live = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        main.post { onChange?.invoke() }
    }

    override fun onDestroy() {
        if (live != null) stop()
        super.onDestroy()
    }

    private fun note(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).putExtra("tab", "runs").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Recording run")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    /** The run in progress; fixes are also in the database. */
    class Live(val runId: Long, val startMs: Long) {
        val fixes = ArrayList<Fix>()
        fun stats() = RunStats(synchronized(fixes) { fixes.toList() })
    }

    companion object {
        const val STOP = "stop"
        private const val CHANNEL = "run"
        private const val NOTE_ID = 1
        @Volatile var live: Live? = null
            private set
        /** Called on the main thread when a recording stops. */
        var onChange: (() -> Unit)? = null
    }
}

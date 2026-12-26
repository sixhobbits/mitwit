package app.scanwatch

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * Syncs once a day while the app is closed, at a time Android picks, so the watch's limited
 * memory doesn't fill up when the app isn't opened for days. If the watch can't be reached,
 * the next day's sync catches up: the watch keeps about a week of data.
 */
class SyncJob : JobService() {
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val prefs = getSharedPreferences("meta", MODE_PRIVATE)
        val secret = prefs.getString("secret", "") ?: ""
        val allowed = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (secret.isEmpty() || !allowed) return false
        worker = Thread {
            try {
                Db(this).use { db ->
                    Sync(WatchClient(this, ::log), db, { k, v -> prefs.edit().putString(k, v).apply() }, ::log).run(secret)
                }
            } catch (e: Exception) {
                log("Failed: ${e.message}")
            }
            jobFinished(params, false)
        }.apply { start() }
        return true
    }

    /** Android needs the job to stop early; the next day's sync catches up. */
    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return false
    }

    private fun log(s: String) { Log.i("MitWit", "Background sync: $s") }

    companion object {
        const val ID = 1
        private const val DAY_MS = 24 * 3_600_000L

        /** Schedules the daily sync, unless it already is: scheduling again would restart its day. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, SyncJob::class.java))
                    .setPeriodic(DAY_MS)
                    .setPersisted(true) // Survives a restart of the phone.
                    .build(),
            )
        }
    }
}

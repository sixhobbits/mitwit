package app.scanwatch

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for a newer MitWit and installs its APK with PackageInstaller.
 * Nothing runs on its own: both steps start from buttons on the Watch tab.
 */
object Updater {
    private const val RELEASES = "https://github.com/sixhobbits/mitwit/releases"

    data class Release(val version: String, val apkUrl: String)

    /**
     * The latest published release. GitHub redirects releases/latest to the release's tag
     * page; reading the tag from that redirect avoids the API, whose 60-requests-an-hour
     * limit per IP is easily used up on shared networks. Releases are tagged vX.Y with the
     * APK attached as mitwit-X.Y.apk.
     */
    fun latest(): Release {
        val c = URL("$RELEASES/latest").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        try {
            if (c.responseCode !in 301..302) throw IOException("GitHub returned ${c.responseCode}")
            val tag = c.getHeaderField("Location")?.substringAfter("/releases/tag/", "")?.takeIf { it.isNotEmpty() }
                ?: throw IOException("No release published yet")
            val version = tag.removePrefix("v")
            return Release(version, "$RELEASES/download/$tag/mitwit-$version.apk")
        } finally {
            c.disconnect()
        }
    }

    /** Compares dotted versions number by number, so 0.10 is newer than 0.9. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * Streams the APK into an install session and commits it; Android then asks the user to
     * confirm (see [UpdateReceiver]). The update keeps the app's data since it's signed with
     * the same key.
     */
    fun install(ctx: Context, r: Release, progress: (Int) -> Unit) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply { setAppPackageName(ctx.packageName) }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                val c = URL(r.apkUrl).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                try {
                    if (c.responseCode != 200) throw IOException("Download returned ${c.responseCode}")
                    val bytes = c.contentLengthLong
                    session.openWrite("mitwit.apk", 0, bytes).use { out ->
                        c.inputStream.use { input ->
                            val buf = ByteArray(1 shl 16)
                            var done = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val pct = if (bytes > 0) (done * 100 / bytes).toInt() else 0
                                if (pct / 10 != lastPct / 10) { lastPct = pct; progress(pct) }
                            }
                        }
                        session.fsync(out)
                    }
                } finally {
                    c.disconnect()
                }
                val status = PendingIntent.getBroadcast(
                    ctx, id, Intent(ctx, UpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(id)
            throw e
        }
    }
}

/** Receives the install session's status: shows Android's confirmation, or the error. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    ?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> Toast.makeText(ctx, "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}", Toast.LENGTH_LONG).show()
        }
    }
}

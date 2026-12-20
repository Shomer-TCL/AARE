package net.prototux.aare.cert

import android.content.Context
import android.util.Log
import net.prototux.aare.DiagLog
import net.prototux.aare.Prefs
import net.prototux.aare.service.ProjectionService
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Keeps the Google-issued certificate usable, for head units that accept no other. Headless: no
 * screen, no notification.
 *
 * A downloaded certificate comes from an Android Auto build and expires a few months later. The
 * repository's version is checked at most once a day (at once when the phone has no Google
 * certificate yet), never while a car is connected: a newer certificate replaces the downloaded
 * one and is offered first. Called at boot and when a session starts or ends.
 */
object CertificateUpdates {
    private const val TAG = "AareCertUpdate"
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    /** Without any Google certificate, try again this soon after a failure. */
    private const val RETRY_MS = 60 * 60 * 1000L

    private val checking = AtomicBoolean(false)

    /** Do the on-disk eligibility check on the same worker as the existing update. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        if (ProjectionService.connected || !checking.compareAndSet(false, true)) return
        try {
            thread(isDaemon = true, name = "aare-cert-update") {
                try {
                    if (!ProjectionService.connected) {
                        val prefs = Prefs(app)
                        val have = CertificateStore(app).hasGoogleCertificate()
                        val since = System.currentTimeMillis() - prefs.certUpdateLastCheckMs
                        if (since !in 0 until (if (have) DAY_MS else RETRY_MS) && !ProjectionService.connected) {
                            update(app, prefs)
                        }
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "certificate update eligibility check failed: ${e.message}")
                } finally {
                    checking.set(false)
                }
            }
        } catch (e: RuntimeException) {
            checking.set(false)
            Log.i(TAG, "could not schedule certificate update: ${e.message}")
        }
    }

    private fun update(context: Context, prefs: Prefs) {
        val certs = CertificateStore(context)
        runCatching {
            val latest = CertificateDownload.latestVersion()
            prefs.certUpdateLastCheckMs = System.currentTimeMillis()
            if (latest == certs.downloadedVersion()) return
            val download = CertificateDownload.fetch()
            val longest = certs.entries().filter { it.isGoogleIssued }.maxOfOrNull { it.notAfter }
            if (!replaces(CertificateDownload.notAfter(download.certPem), longest)) {
                DiagLog.add("certificate update: version ${download.version} lasts no longer than the one on the phone; kept")
                return
            }
            val entry = certs.importDownloaded(download)
            prefs.certificateIndex = certs.indexOf(entry.name)
            DiagLog.add("certificate update: imported \"${entry.name}\", valid until ${entry.notAfter}")
        }.onFailure {
            // Silent: the next boot or session end tries again.
            Log.i(TAG, "certificate update check failed: ${it.message}")
        }
    }

    /** Whether a download valid until [downloaded] is worth replacing the phone's longest-lasting Google certificate ([current]). */
    internal fun replaces(downloaded: Date, current: Date?): Boolean = current == null || downloaded.after(current)
}

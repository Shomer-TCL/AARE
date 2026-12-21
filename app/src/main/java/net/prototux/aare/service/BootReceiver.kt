package net.prototux.aare.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.prototux.aare.cert.CertificateUpdates

/** After a reboot: fetches or renews Android Auto's certificate if due, with no UI. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // The certificate store is read off the main thread; keep the receiver alive until then.
            val pending = goAsync()
            CertificateUpdates.refresh(context) { pending.finish() }
        }
    }
}

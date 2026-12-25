package net.prototux.aare.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import net.prototux.aare.DiagLog
import net.prototux.aare.Prefs
import net.prototux.aare.R
import net.prototux.aare.aap.CertificateRefusal
import net.prototux.aare.aap.PinRefusal
import net.prototux.aare.car.CarSession
import net.prototux.aare.cert.CertificateStore
import net.prototux.aare.cert.CertificateUpdates
import net.prototux.aare.transport.UsbAccessoryTransport

/**
 * Runs while a car is plugged in over USB: opens the accessory, offers a certificate, keeps the
 * session and moves to the next certificate when a car refuses one. No UI: the car screen is the UI.
 */
class ProjectionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var certs: CertificateStore
    private var session: CarSession? = null
    private var sessionAccessory: UsbAccessory? = null
    private var sessionStart = 0L
    // Latest attach/open target; a different accessory may still own the live session.
    private var accessory: UsbAccessory? = null
    private var usbOpenGeneration = 0L
    private var usbRetries = 0
    private var permissionPending: UsbAccessory? = null
    private var permissionGeneration = SystemClock.elapsedRealtimeNanos()
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionCallback: PendingIntent? = null
    private var permissionTimeout: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Suppress("DEPRECATION")
    private var keyguardLock: KeyguardManager.KeyguardLock? = null
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        DiagLog.init(this)
        prefs = Prefs(this)
        certs = CertificateStore(this)
        ensureChannel(this)
        goForeground("Waiting for the car")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (session != null) "Connected to the car" else "Waiting for the car")
        when (intent?.action) {
            ACTION_USB -> @Suppress("DEPRECATION") intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)?.let { openUsb(it) }
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
        }
        if (session == null && accessory == null && permissionPending == null) scheduleIdleStop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (running === this) running = null
        connected = false
        main.removeCallbacksAndMessages(null)
        val former = session.also { session = null }
        sessionAccessory = null
        stopSession(former)
        clearPermissionRequest()
        permissionReceiver?.let { runCatching { unregisterReceiver(it) } }
        releaseLocks()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ USB

    private fun openUsb(acc: UsbAccessory, retryOpen: Boolean = true) {
        if (session != null && same(sessionAccessory, acc)) { log("USB: already connected to this head unit"); return }
        if (!same(accessory, acc)) usbRetries = 0
        accessory = acc
        val generation = ++usbOpenGeneration
        val usb = getSystemService(UsbManager::class.java)
        if (!usb.hasPermission(acc)) { requestPermission(usb, acc); return }
        // A later attach can arrive with permission while a previous dialog is still open.
        clearPermissionRequest()
        val transport = runCatching { UsbAccessoryTransport(usb, acc) }.getOrElse { e ->
            // Opening right after the attach can fail; one more try after 500 ms works.
            if (retryOpen) {
                log("USB: ${e.message}; trying again in 500 ms")
                main.postDelayed({
                    if (!destroyed && usbOpenGeneration == generation &&
                        permissionPending == null && same(accessory, acc)
                    ) openUsb(acc, retryOpen = false)
                }, 500)
            } else {
                log("USB: ${e.message}")
                // A failed replacement leaves the old session, if any, as the current target.
                if (same(accessory, acc)) accessory = sessionAccessory
                scheduleIdleStop()
            }
            return
        }
        val s = try {
            val cert = certs.pick(prefs.certificateIndex)
            acquireLocks()
            log("connecting ${transport.name} with certificate \"${cert.name}\"")
            CarSession(this, transport, cert.identity, peerKey(acc), sessionListener)
        } catch (failure: Exception) {
            transport.close()
            log("USB: couldn't prepare projection: ${failure.message}")
            if (same(accessory, acc)) accessory = sessionAccessory
            if (session == null) releaseLocks()
            scheduleIdleStop()
            return
        }
        session?.let { old ->
            session = null
            sessionAccessory = null
            old.stop()
        }
        sessionStart = SystemClock.elapsedRealtime()
        connected = true
        session = s
        sessionAccessory = acc
        try {
            s.start()
        } catch (failure: Exception) {
            session = null
            sessionAccessory = null
            connected = false
            if (same(accessory, acc)) accessory = null
            releaseLocks()
            log("USB: couldn't start projection (${failure.javaClass.simpleName})")
            updateNotification("Waiting for the car")
            scheduleIdleStop()
        }
    }

    private fun clearPermissionRequest() {
        permissionPending = null
        permissionTimeout?.let { main.removeCallbacks(it) }
        permissionTimeout = null
        val callback = permissionCallback.also { permissionCallback = null }
        runCatching { callback?.cancel() }
            .onFailure { Log.w(TAG, "USB permission callback couldn't cancel (${it.javaClass.simpleName})") }
    }

    /** The system's USB permission dialog; [openUsb] runs again once granted. */
    private fun requestPermission(usb: UsbManager, acc: UsbAccessory) {
        if (same(permissionPending, acc)) return
        clearPermissionRequest()
        permissionPending = acc
        val generation = ++permissionGeneration
        fun abandonPending() {
            if (destroyed || permissionGeneration != generation || !same(permissionPending, acc)) return
            clearPermissionRequest()
            if (same(accessory, acc)) accessory = sessionAccessory
            scheduleIdleStop()
        }
        try {
            if (permissionReceiver == null) {
                val r = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action != ACTION_USB_PERMISSION || destroyed ||
                            intent.getLongExtra(EXTRA_PERMISSION_GENERATION, Long.MIN_VALUE) != permissionGeneration
                        ) return
                        val pending = permissionPending ?: return
                        @Suppress("DEPRECATION")
                        val a = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: pending
                        if (!same(pending, a)) return
                        clearPermissionRequest()
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || usb.hasPermission(a)) {
                            log("USB: permission granted")
                            openUsb(a)
                        } else {
                            log("USB: permission denied")
                            if (same(accessory, pending)) accessory = sessionAccessory
                            scheduleIdleStop()
                        }
                    }
                }
                registerReceiver(r, IntentFilter(ACTION_USB_PERMISSION))
                permissionReceiver = r
            }
            val callback = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
                .putExtra(EXTRA_PERMISSION_GENERATION, generation)
            // The system fills in the accessory and the grant, so the intent must stay mutable (required from API 31).
            val mutable = if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, generation.toInt(), callback, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or mutable)
            permissionCallback = pi
            log("USB: asking for permission to use the accessory")
            usb.requestPermission(acc, pi)
        } catch (failure: Exception) {
            log("USB: permission request failed (${failure.javaClass.simpleName})")
            abandonPending()
            return
        }
        val timeout = Runnable { abandonPending() }
        permissionTimeout = timeout
        if (!main.postDelayed(timeout, 120_000)) abandonPending()
    }

    private fun peerKey(a: UsbAccessory) = "usb:${a.manufacturer}|${a.model}|${runCatching { a.serial }.getOrNull().orEmpty()}"

    private fun same(a: UsbAccessory?, b: UsbAccessory?) = a != null && b != null &&
        a.manufacturer == b.manufacturer && a.model == b.model && runCatching { a.serial == b.serial }.getOrDefault(true)

    // ------------------------------------------------------------------ session

    private val sessionListener = object : CarSession.Listener {
        override fun onStatus(session: CarSession, status: String) {
            if (destroyed || this@ProjectionService.session !== session) return
            log(status)
            updateNotification(status)
        }

        override fun onEnded(session: CarSession, reason: String, certificateRefusal: CertificateRefusal?, pinRefusal: PinRefusal?) {
            if (destroyed || this@ProjectionService.session !== session) return
            this@ProjectionService.session = null
            val endedAccessory = sessionAccessory
            sessionAccessory = null
            connected = false
            releaseLocks()
            val datesRefused = certificateRefusal?.notYetValid == true || certificateRefusal?.expired == true
            if (certificateRefusal != null && !datesRefused) {
                // Strict head units accept only a Google-issued certificate: offer the next one next time.
                prefs.certificateIndex = prefs.certificateIndex + 1
                log("head unit $certificateRefusal; next connection offers \"${certs.pick(prefs.certificateIndex).name}\"")
            } else if (datesRefused) {
                log("the car refused the certificate's dates (its clock is often wrong)")
            }
            log("disconnected: $reason")
            updateNotification("Waiting for the car")
            // A new or renewed certificate is fetched between drives, never during one.
            CertificateUpdates.refresh(this@ProjectionService)
            // A new attach already has its own permission/open path. Do not retry it as if it
            // had owned the session that just ended.
            if (accessory != null && !same(accessory, endedAccessory)) return
            // A USB link that dropped while still plugged in usually comes back: a few tries.
            if (SystemClock.elapsedRealtime() - sessionStart > USB_RETRY_RESET_MS) usbRetries = 0
            val acc = endedAccessory?.takeIf { same(accessory, it) }
            if (acc != null && usbRetries++ < 3) {
                val generation = usbOpenGeneration
                main.postDelayed({ retryUsb(acc, generation) }, if (certificateRefusal != null) 1_000L else 2_000L)
            } else {
                accessory = null
                usbRetries = 0
                scheduleIdleStop()
            }
        }
    }

    /** After a drop: the same head unit still attached (or back) is opened again. */
    private fun retryUsb(wanted: UsbAccessory, generation: Long) {
        if (destroyed || session != null || permissionPending != null || usbOpenGeneration != generation ||
            !same(accessory, wanted)
        ) return
        val back = runCatching { getSystemService(UsbManager::class.java).accessoryList?.firstOrNull { same(it, wanted) } }.getOrNull()
        if (back != null) openUsb(back) else { log("USB: head unit gone"); accessory = null; usbRetries = 0; scheduleIdleStop() }
    }

    // ------------------------------------------------------------------ phone

    /** Keeps the CPU up and the keyguard away while the car is connected (the flip may be shut). */
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aare:projection")
            wakeLock = lock
            lock.setReferenceCounted(false)
            lock.acquire(12 * 60 * 60 * 1000L)
        }
        if (keyguardLock == null) runCatching {
            @Suppress("DEPRECATION")
            keyguardLock = getSystemService(KeyguardManager::class.java).newKeyguardLock("aare:car").apply { disableKeyguard() }
        }.onFailure { log("keyguard: can't keep it off (${it.message})") }
    }

    private fun releaseLocks() {
        val lock = wakeLock
        wakeLock = null
        runCatching { lock?.takeIf { it.isHeld }?.release() }
            .onFailure { log("wake lock: couldn't release (${it.message})") }
        @Suppress("DEPRECATION")
        keyguardLock?.let { runCatching { it.reenableKeyguard() } }
        keyguardLock = null
    }

    private fun scheduleIdleStop() {
        main.removeCallbacks(idleStop)
        main.postDelayed(idleStop, 3_000)
    }

    private val idleStop = Runnable { if (session == null && permissionPending == null && accessory == null) stopEverything() }

    private fun stopSession(former: CarSession?) {
        runCatching { former?.stop() }
            .onFailure { Log.w(TAG, "projection couldn't stop (${it.javaClass.simpleName})") }
    }

    private fun stopEverything() {
        ++usbOpenGeneration
        clearPermissionRequest()
        accessory = null
        val former = session.also { session = null }
        sessionAccessory = null
        stopSession(former)
        runCatching { stopForeground(true) }
            .onFailure { Log.w(TAG, "foreground notification couldn't stop (${it.javaClass.simpleName})") }
        stopSelf()
    }

    private fun goForeground(text: String) {
        runCatching { startForeground(NOTIFICATION_ID, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            .onFailure { Log.w(TAG, "startForeground", it); log("can't run in the foreground: ${it.message}") }
    }

    private fun notification(text: String): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setOngoing(true)
        .build()

    private fun updateNotification(text: String) {
        if (destroyed) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text)) }
            .onFailure { Log.w(TAG, "connection notification couldn't update (${it.javaClass.simpleName})") }
    }

    private fun log(line: String) = DiagLog.add(line)

    companion object {
        private const val TAG = "AareService"
        private const val CHANNEL = "connection"
        private const val NOTIFICATION_ID = 1
        private const val USB_RETRY_RESET_MS = 60_000L
        const val ACTION_USB = "net.prototux.aare.USB"
        const val ACTION_USB_PERMISSION = "net.prototux.aare.USB_PERMISSION"
        private const val EXTRA_PERMISSION_GENERATION = "net.prototux.aare.extra.USB_PERMISSION_GENERATION"
        const val ACTION_STOP = "net.prototux.aare.STOP"

        /** A car is connected (or connecting): certificate updates wait. */
        @Volatile var connected = false
            private set

        @Volatile private var running: ProjectionService? = null

        /**
         * Ends the car's session as a disconnect does (the car hears a goodbye, the phone gets its night mode and
         * place back, the apps opened in the car are let go) and waits for it. Not on the main thread.
         * True: nothing of a car is left.
         */
        fun end(): Boolean {
            val main = Handler(Looper.getMainLooper())
            fun over() = running == null && CarSession.current == null
            fun wait(ms: Long): Boolean {
                val until = SystemClock.elapsedRealtime() + ms
                while (!over() && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
                return over()
            }
            main.post {
                running?.stopEverything()
                CarSession.current?.stop()
            }
            if (wait(4_000)) return true
            main.post { CarSession.current?.cutOff() }
            return wait(2_000)
        }

        fun startUsb(context: Context, accessory: UsbAccessory) {
            context.startForegroundService(Intent(context, ProjectionService::class.java).setAction(ACTION_USB)
                .putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Car connection", NotificationManager.IMPORTANCE_MIN))
            }
        }
    }
}

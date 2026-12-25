package net.prototux.aare.video

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import net.prototux.aare.DiagLog
import net.prototux.aare.launcher.CarApps
import net.prototux.aare.launcher.CarLauncherActivity
import net.prototux.aare.launcher.StoreControls

/**
 * The car's screen: a hidden display (a virtual display on the encoder's surface, never shown on
 * the phone) where the car launcher and the apps chosen for the car run. Needs the platform
 * signature: ADD_TRUSTED_DISPLAY and INTERNAL_SYSTEM_WINDOW for a trusted display apps may be
 * launched on, INJECT_EVENTS for the car's touches and keys, FORCE_STOP_PACKAGES to close what ran
 * there, DEVICE_POWER to keep the phone awake with its lid closed.
 *
 * Main thread, except [inject], which any thread may call.
 */
class CarDisplay(private val context: Context, val width: Int, val height: Int, val dpi: Int, surface: Surface) {
    private val main = Handler(Looper.getMainLooper())
    private val display: VirtualDisplay
    /** The display's id: activities launched with it show on the car. */
    val id: Int
    /** Packages opened on the car (not the launcher): force-stopped when the car goes. */
    private val opened = LinkedHashSet<String>()
    /** An app allowed only in the car was let out of the Store's parental controls. */
    private var letOut = false
    @Volatile private var released = false
    private val wake: PowerManager.WakeLock

    /**
     * Closing the flip turns the phone's screen off, and with it the virtual display. Waking it again
     * keeps the car screen alive (a ROM with config_lidControlsSleep false needs none of this).
     */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (released) return
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                PowerManager::class.java.getMethod("wakeUp", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                    .invoke(pm, SystemClock.uptimeMillis(), 0, "aare:car")
            }.onFailure { DiagLog.add("car display: can't wake the phone (${it.message})") }
        }
    }

    init {
        val dm = context.getSystemService(DisplayManager::class.java)
        val full = FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
            FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED
        display = runCatching { dm.createVirtualDisplay(NAME, width, height, dpi.coerceAtLeast(120), surface, full) }
            .onFailure { DiagLog.add("car display: trusted display refused (${it.message}); is AARE a platform-signed priv-app? trying a plain one") }
            .getOrNull()
            ?: dm.createVirtualDisplay(NAME, width, height, dpi.coerceAtLeast(120), surface, FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY)
        id = display.display.displayId
        DiagLog.add("car display #$id ${width}x$height ${dpi}dpi")
        showImeHere()
        var pendingWake: PowerManager.WakeLock? = null
        try {
            @Suppress("DEPRECATION")
            val lock = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "aare:car")
            pendingWake = lock
            lock.setReferenceCounted(false)
            lock.acquire()
            context.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
            wake = lock
        } catch (e: Exception) {
            runCatching { pendingWake?.let { if (it.isHeld) it.release() } }
            runCatching { display.release() }
            throw e
        }
    }

    /** A restarted encoder's new surface: the display and its apps carry on. */
    fun setSurface(surface: Surface) { if (!released) display.surface = surface }

    /** The launcher on the car screen. */
    fun home() {
        launch(Intent(context, CarLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    /** Opens [pkg]'s main activity on the car screen. False if it could not be launched. */
    fun open(pkg: String): Boolean {
        if (released) return false
        val controls = StoreControls.now(context)
        if (pkg in controls.blocked) return false
        if (pkg in controls.onlyCar) {
            // Hidden on the phone: only an app added in Settings' car apps is let out, and only for the car.
            if (pkg !in CarApps.chosen(context) || !StoreControls.open(context, pkg)) return false
            letOut = true
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        if (!launch(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))) return false
        if (pkg != context.packageName) synchronized(opened) { opened += pkg }
        return true
    }

    private fun launch(intent: Intent): Boolean = runCatching {
        if (released) return false
        context.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle())
        true
    }.getOrElse {
        DiagLog.add("car display: can't open ${intent.component?.packageName ?: intent.`package`}: ${it.message}")
        false
    }

    /** A touch from the car, in this display's pixels. Takes ownership of [ev]. */
    fun touch(ev: MotionEvent) {
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        inject(ev)
        ev.recycle()
    }

    /** A key press (down and up) on the car screen. */
    fun key(code: Int, meta: Int = 0) {
        val t = SystemClock.uptimeMillis()
        inject(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMapVirtual, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inject(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, meta, KeyCharacterMapVirtual, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    /** A single key event from the car (its own down or up). */
    fun keyEvent(code: Int, down: Boolean, meta: Int = 0) {
        val t = SystemClock.uptimeMillis()
        inject(KeyEvent(t, t, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0, meta, KeyCharacterMapVirtual, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun inject(ev: InputEvent) {
        if (released) return
        runCatching {
            ev.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(ev, id)
            Injector.inject(ev)
        }.onFailure { Log.w(TAG, "inject failed", it) }
    }

    /** The keyboard shows on the car screen, where the text field is (Waze search). */
    private fun showImeHere() = runCatching {
        val sm = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window")
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, sm)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, id, 0)
        } else {
            wm.javaClass.getMethod("setShouldShowIme", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(wm, id, true)
        }
    }.onFailure { DiagLog.add("car display: keyboard stays on the phone (${it.message})") }

    /** Stops every app opened on the car, then removes the display. Main thread; once. */
    @SuppressLint("MissingPermission")
    fun release() {
        if (released) return
        released = true
        runCatching { context.unregisterReceiver(screenOff) }
        val am = context.getSystemService(ActivityManager::class.java)
        val pkgs = synchronized(opened) { opened.toList().also { opened.clear() } }
        for (p in pkgs) {
            runCatching { ActivityManager::class.java.getMethod("forceStopPackage", String::class.java).invoke(am, p) }
                .onSuccess { DiagLog.add("car display: stopped $p") }
                .onFailure { DiagLog.add("car display: can't stop $p: ${it.message}") }
        }
        if (letOut) StoreControls.closed(context)
        CarLauncherActivity.finishOnDisplay(id)
        runCatching { display.release() }
        runCatching { if (wake.isHeld) wake.release() }
    }

    /** InputManager.injectInputEvent, the hidden API (INJECT_EVENTS). */
    private object Injector {
        private val im: Any by lazy {
            val c = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }.getOrElse { Class.forName("android.hardware.input.InputManager") }
            c.getMethod("getInstance").invoke(null)!!
        }
        private val method by lazy { im.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType) }
        fun inject(ev: InputEvent) { method.invoke(im, ev, 0) }
    }

    companion object {
        private const val TAG = "AareDisplay"
        private const val NAME = "AARE car"
        private const val KeyCharacterMapVirtual = -1
        private const val FLAG_PUBLIC = 1
        private const val FLAG_PRESENTATION = 2
        private const val FLAG_OWN_CONTENT_ONLY = 8
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
    }
}

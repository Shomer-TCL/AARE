package net.prototux.aare.car

import android.telephony.TelephonyManager
import android.util.Log

/**
 * The current call for the launcher's call screen: [PhoneStatusBridge] updates it, the launcher
 * on the car display listens. Session updates and listeners run on the main thread.
 */
object CallScreen {
    fun interface Listener {
        fun onCall(state: Int, who: String?)
    }

    @Volatile var state = TelephonyManager.CALL_STATE_IDLE
        private set
    @Volatile var who: String? = null
        private set
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    fun update(state: Int, who: String?) {
        if (state == this.state && who == this.who) return
        this.state = state
        this.who = who
        listeners.forEach { listener ->
            try {
                listener.onCall(state, who)
            } catch (failure: Exception) {
                Log.w("AareCallScreen", "call screen observer failed (${failure.javaClass.simpleName})")
            }
        }
    }

    fun listen(l: Listener) { listeners += l }
    fun unlisten(l: Listener) { listeners -= l }
}

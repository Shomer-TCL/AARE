package net.prototux.aare.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import net.prototux.aare.DiagLog
import net.prototux.aare.car.CallScreen
import net.prototux.aare.car.Calls
import net.prototux.aare.video.CarDisplay

/**
 * Windows on the car screen above every app: a small home button (hidden while the launcher shows)
 * and the call screen (caller, Answer, End) while a call rings or is on. Main thread.
 */
class CarOverlay(
    context: Context,
    private val car: CarDisplay,
    private val isCurrentSession: () -> Boolean,
) {
    private val ctx: Context = run {
        val d = context.getSystemService(DisplayManager::class.java).getDisplay(car.id)
        val dc = context.createDisplayContext(d)
        runCatching { dc.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) }.getOrDefault(dc)
    }
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var home: View? = null
    private var call: View? = null
    private var callName: TextView? = null
    private var answer: Button? = null
    private var homeWanted = true
    private var closed = false
    private val calls = object : CallScreen.Listener {
        override fun onCall(state: Int, who: String?) { if (ownsOverlay()) showCall(state, who) }
    }

    init {
        current = this
        CallScreen.listen(calls)
        showCall(CallScreen.state, CallScreen.who)
        setHomeVisible(false)
    }

    private fun ownsOverlay() = !closed && current === this && isCurrentSession()

    fun setHomeVisible(show: Boolean) {
        if (!ownsOverlay()) return
        homeWanted = show
        val want = show && call == null
        if (want && home == null) {
            val button = Button(ctx).apply {
                text = "⌂"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                setTextColor(Color.WHITE)
                background = round(Color.argb(200, 30, 34, 40))
                setOnClickListener { if (ownsOverlay()) car.home() }
            }
            if (add(button, dp(64), dp(64), Gravity.BOTTOM or Gravity.START, focusable = false)) home = button
        } else if (!want) {
            home?.let { remove(it) }; home = null
        }
    }

    private fun showCall(state: Int, who: String?) {
        if (state == TelephonyManager.CALL_STATE_IDLE) {
            call?.let { remove(it) }; call = null; callName = null; answer = null
            setHomeVisible(homeWanted)
            return
        }
        if (call == null) {
            home?.let { remove(it) }; home = null
            val name = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                gravity = Gravity.CENTER_VERTICAL
            }
            val ans = button("Answer", Color.rgb(30, 150, 70)) { Calls.answer(ctx) }
            val end = button("End", Color.rgb(200, 40, 40)) { Calls.end(ctx) }
            val panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                setBackgroundColor(Color.argb(235, 12, 14, 18))
                addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(ans, LinearLayout.LayoutParams(dp(140), dp(64)).apply { marginEnd = dp(12) })
                addView(end, LinearLayout.LayoutParams(dp(140), dp(64)))
            }
            if (!add(panel, WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, Gravity.TOP, focusable = false)) {
                setHomeVisible(homeWanted)
                return
            }
            call = panel
            callName = name; answer = ans
        }
        val ringing = state == TelephonyManager.CALL_STATE_RINGING
        callName?.text = (who?.takeIf { it.isNotBlank() } ?: "Call") + if (ringing) " calling" else ""
        answer?.visibility = if (ringing) View.VISIBLE else View.GONE
    }

    private fun button(label: String, color: Int, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        background = round(color)
        setOnClickListener { if (ownsOverlay()) onClick() }
    }

    private fun round(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(32).toFloat() }

    private fun add(v: View, w: Int, h: Int, gravity: Int, focusable: Boolean): Boolean {
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            (if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { this.gravity = gravity; x = dp(16); y = dp(16) }
        return runCatching { wm.addView(v, lp) }
            .onFailure { DiagLog.add("car overlay: can't show (${it.message})") }
            .isSuccess
    }

    private fun remove(v: View) { runCatching { wm.removeViewImmediate(v) } }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun close() {
        closed = true
        CallScreen.unlisten(calls)
        home?.let { remove(it) }; home = null
        call?.let { remove(it) }; call = null
        if (current === this) current = null
    }

    companion object {
        @Volatile private var current: CarOverlay? = null

        fun onDisplay(displayId: Int): CarOverlay? = current?.takeIf { it.car.id == displayId }
            private set
    }
}

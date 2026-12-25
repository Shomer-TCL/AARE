package net.prototux.aare.launcher

import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import net.prototux.aare.DiagLog

/**
 * The Store's parental controls, as far as the car is concerned: apps marked "Only in the car" are hidden
 * by the system on the phone, and the Store lets one out only while the car shows it. The Store watches
 * [token]: if this app dies, it hides them again by itself.
 *
 * Store 0.1.4 has a blocked list and no "Only in the car"; it answers only its one-row query, and Android does
 * not hide those apps, so they are left out here. A Store without parental controls (0.1.3 and older) answers
 * nothing, which reads as "no such apps". If the Store can't be read just now, the last answer stands.
 */
object StoreControls {
    /** What is off the phone now; both empty while parental controls are off. */
    data class Now(val blocked: Set<String> = emptySet(), val onlyCar: Set<String> = emptySet())

    private val STORE: Uri get() = Uri.parse("content://com.shomer.store.parental")
    private val STATE: Uri get() = Uri.parse("content://com.shomer.store.parental/state")
    private val token = Binder()
    @Volatile private var last = Now()

    fun now(context: Context): Now {
        val read = try {
            val answer = context.contentResolver.call(STORE, "list", null, null)
            if (answer == null) null else if (!answer.getBoolean("on")) Now() else Now(
                answer.getStringArrayList("blocked").orEmpty().toSet(), answer.getStringArrayList("car").orEmpty().toSet())
        } catch (_: IllegalArgumentException) {
            Now() // this Store has no parental controls
        } catch (e: RuntimeException) {
            fromState(context).also { if (it == null) DiagLog.add("parental controls: list failed (${e.javaClass.simpleName})") }
        }
        return read?.also { last = it } ?: last
    }

    /** The packages allowed only in the car; empty when parental controls are off. */
    fun onlyCar(context: Context): Set<String> = now(context).onlyCar

    /** Store 0.1.4's one row: on or off, and the blocked packages as a JSON list. */
    private fun fromState(context: Context): Now? = runCatching {
        context.contentResolver.query(STATE, arrayOf("enabled", "blocked_packages", "revision"), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else state(c.getInt(0), c.getString(1))
        }
    }.getOrNull()

    /** Package names need no escapes, so the quoted words of the JSON list are the names. */
    internal fun state(enabled: Int, blocked: String): Now =
        if (enabled == 1) Now(blocked = Regex("\"([^\"]+)\"").findAll(blocked).map { it.groupValues[1] }.toSet()) else Now()

    /** Lets [pkg] out for the car. False if the Store refused. */
    fun open(context: Context, pkg: String): Boolean =
        call(context, "car_open", pkg, Bundle().apply { putBinder("token", token) })?.getBoolean("ok") == true

    /** The car's screen is gone: everything let out is hidden again. */
    fun closed(context: Context) { call(context, "car_closed", null, null) }

    private fun call(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? = try {
        context.contentResolver.call(STORE, method, arg, extras)
    } catch (e: RuntimeException) {
        DiagLog.add("parental controls: $method failed (${e.javaClass.simpleName})")
        null
    }
}

package net.prototux.aare.launcher

import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import net.prototux.aare.DiagLog

/**
 * The Store's parental controls, as far as the car is concerned: apps marked "Only in the car" are hidden
 * by the system on the phone, and the Store lets one out only while the car shows it. The Store watches
 * [token]: if this app dies, it hides them again by itself. A Store without parental controls (0.1.3 and
 * older) answers nothing, which reads as "no such apps".
 */
object StoreControls {
    private val STORE: Uri = Uri.parse("content://com.shomer.store.parental")
    private val token = Binder()

    /** The packages allowed only in the car; empty when parental controls are off or can't be read. */
    fun onlyCar(context: Context): Set<String> {
        val answer = call(context, "list", null, null) ?: return emptySet()
        if (!answer.getBoolean("on")) return emptySet()
        return answer.getStringArrayList("car")?.toSet() ?: emptySet()
    }

    /** Lets [pkg] out for the car. False if the Store refused. */
    fun open(context: Context, pkg: String): Boolean =
        call(context, "car_open", pkg, Bundle().apply { putBinder("token", token) })?.getBoolean("ok") == true

    /** The car's screen is gone: everything let out is hidden again. */
    fun closed(context: Context) { call(context, "car_closed", null, null) }

    private fun call(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? = try {
        context.contentResolver.call(STORE, method, arg, extras)
    } catch (_: IllegalArgumentException) {
        null // this Store has no parental controls
    } catch (e: RuntimeException) {
        DiagLog.add("parental controls: $method failed (${e.javaClass.simpleName})")
        null
    }
}

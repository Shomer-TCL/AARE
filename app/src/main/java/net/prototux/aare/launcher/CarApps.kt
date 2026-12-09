package net.prototux.aare.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import net.prototux.aare.Prefs

/** Which apps the car launcher shows: chosen in Shomer Settings (through [CarAppsProvider]), else the nav apps. */
object CarApps {
    /** On by default: the navigation apps, Waze first. */
    val DEFAULTS: Set<String> = linkedSetOf(
        "com.waze", "com.google.android.apps.maps", "net.osmand", "net.osmand.plus", "app.organicmaps", "com.shomer.maps",
    )

    /** The navigation apps, in the order the car's NAVIGATION button tries them. */
    val NAV_ORDER: List<String> = DEFAULTS.toList()

    /** Every app with a launcher entry on the phone (not AARE), sorted by label. */
    fun installed(context: Context): List<ResolveInfo> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
    }

    /** The chosen packages (installed or not). */
    fun chosen(context: Context): Set<String> = Prefs(context).carApps ?: DEFAULTS

    /** The chosen apps that are installed, in label order. */
    fun shown(context: Context): List<ResolveInfo> {
        val chosen = chosen(context)
        return installed(context).filter { it.activityInfo.packageName in chosen }
    }

    /** The first installed navigation app the user chose (else any installed one), for the car's NAVIGATION button. */
    fun navApp(context: Context): String? {
        val pm = context.packageManager
        val chosen = chosen(context)
        fun has(p: String) = pm.getLaunchIntentForPackage(p) != null
        return NAV_ORDER.firstOrNull { it in chosen && has(it) } ?: NAV_ORDER.firstOrNull(::has)
    }
}

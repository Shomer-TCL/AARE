package net.prototux.aare.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import net.prototux.aare.Prefs

/** Which apps the car launcher shows: chosen in Shomer Settings (through [CarAppsProvider]), else the nav apps. */
object CarApps {
    /**
     * On by default: the lighter offline navigation apps, Shomer Maps first. Waze and Google Maps are
     * heavy next to the car video encoder on a 1 GB phone, so they show only when picked.
     */
    val DEFAULTS: Set<String> = linkedSetOf(
        "com.shomer.maps", "app.organicmaps", "net.osmand", "net.osmand.plus",
    )

    /** The navigation apps, in the order the car's NAVIGATION button tries them. */
    val NAV_ORDER: List<String> = DEFAULTS.toList() + listOf("com.waze", "com.google.android.apps.maps")

    /**
     * Every app with a launcher entry on the phone (not AARE), sorted by label. Apps blocked in the Store's
     * parental controls are left out (the system hides them too); the ones allowed only in the car are added.
     */
    fun installed(context: Context, controls: StoreControls.Now = StoreControls.now(context)): List<ResolveInfo> {
        val pm = context.packageManager
        val seen = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        return (seen + controls.onlyCar.flatMap { launchers(pm, it) })
            .filter { it.activityInfo.packageName != context.packageName && it.activityInfo.packageName !in controls.blocked }
            .distinctBy { it.activityInfo.packageName }
            .map { it to it.loadLabel(pm).toString().lowercase() } // each label loaded once, not per comparison
            .sortedBy { it.second }
            .map { it.first }
    }

    /** The launcher entries of an app that is hidden on the phone. */
    private fun launchers(pm: PackageManager, pkg: String): List<ResolveInfo> =
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            PackageManager.MATCH_UNINSTALLED_PACKAGES)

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
        val controls = StoreControls.now(context)
        return pickNav(chosen, controls.onlyCar) {
            if (it in controls.onlyCar) launchers(pm, it).isNotEmpty()
            else it !in controls.blocked && pm.getLaunchIntentForPackage(it) != null
        }
    }

    /** An app allowed only in the car counts here only once it was added in Settings' car apps. */
    internal fun pickNav(chosen: Set<String>, onlyCar: Set<String>, has: (String) -> Boolean): String? =
        NAV_ORDER.firstOrNull { it in chosen && has(it) } ?: NAV_ORDER.firstOrNull { it !in onlyCar && has(it) }
}

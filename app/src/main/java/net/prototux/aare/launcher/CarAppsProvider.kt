package net.prototux.aare.launcher

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import net.prototux.aare.Prefs
import net.prototux.aare.car.CarState

/**
 * How Shomer Settings (or adb) chooses the car launcher's apps; AARE itself has no screen. Guarded by
 * the signature permission net.prototux.aare.permission.CAR_APPS (see the manifest).
 *
 *  - query  content://net.prototux.aare.carapps/apps   rows: package, label, chosen (0/1), nav (0/1)
 *  - update content://net.prototux.aare.carapps/apps   values: package (String), chosen (Boolean)
 *  - delete content://net.prototux.aare.carapps/apps   back to the defaults (the navigation apps)
 *  - query  content://net.prototux.aare.carapps/state  one row: connected, head_unit, driving, night, display_id
 */
class CarAppsProvider : ContentProvider() {
    private val appsLock = Any()

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val ctx = context ?: return null
        return when (uri.lastPathSegment) {
            "apps" -> {
                val pm = ctx.packageManager
                val chosen = CarApps.chosen(ctx)
                MatrixCursor(arrayOf("package", "label", "chosen", "nav")).apply {
                    for (r in CarApps.installed(ctx)) {
                        val p = r.activityInfo.packageName
                        addRow(arrayOf<Any>(p, r.loadLabel(pm).toString(), if (p in chosen) 1 else 0, if (p in CarApps.DEFAULTS) 1 else 0))
                    }
                    setNotificationUri(ctx.contentResolver, APPS)
                }
            }
            "state" -> MatrixCursor(arrayOf("connected", "head_unit", "driving", "night", "display_id")).apply {
                addRow(arrayOf<Any>(if (CarState.connected) 1 else 0, CarState.headUnit, if (CarState.driving) 1 else 0,
                    if (CarState.night) 1 else 0, CarState.displayId))
            }
            else -> null
        }
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val ctx = context ?: return 0
        if (uri.lastPathSegment != "apps") return 0
        val pkg = values?.getAsString("package")?.takeIf { it.isNotBlank() } ?: return 0
        val on = values.getAsBoolean("chosen") ?: return 0
        synchronized(appsLock) {
            val prefs = Prefs(ctx)
            val now = (prefs.carApps ?: CarApps.DEFAULTS).toMutableSet()
            val changed = if (on) now.add(pkg) else now.remove(pkg)
            if (!changed) return 0
            prefs.carApps = now
        }
        changedApps()
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val ctx = context ?: return 0
        if (uri.lastPathSegment != "apps") return 0
        synchronized(appsLock) { Prefs(ctx).carApps = null }
        changedApps()
        return 1
    }

    private fun changedApps() {
        context?.contentResolver?.notifyChange(APPS, null)
        CarLauncherActivity.refreshAll()
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun getType(uri: Uri): String? = null

    companion object {
        const val AUTHORITY = "net.prototux.aare.carapps"
        val APPS: Uri = Uri.parse("content://$AUTHORITY/apps")
    }
}

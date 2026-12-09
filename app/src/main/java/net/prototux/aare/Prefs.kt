package net.prototux.aare

import android.content.Context
import android.content.SharedPreferences

/** AARE's few saved values. There is no settings screen: the car apps are chosen in Shomer Settings. */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("aare", Context.MODE_PRIVATE)

    /** The phone certificate offered next ([net.prototux.aare.cert.CertificateStore.pick]); moves on when a car refuses one. */
    var certificateIndex: Int
        get() = p.getInt("certificate_index", 0)
        set(v) = p.edit().putInt("certificate_index", v).apply()

    /** When the certificate repository was last checked (wall clock ms). */
    var certUpdateLastCheckMs: Long
        get() = p.getLong("cert_update_last_check", 0L)
        set(v) = p.edit().putLong("cert_update_last_check", v).apply()

    /**
     * The packages shown on the car's launcher, as chosen in Shomer Settings; null until anything
     * was chosen (then [net.prototux.aare.launcher.CarApps.DEFAULTS] apply).
     */
    var carApps: Set<String>?
        get() = p.getStringSet("car_apps", null)?.toSet()
        set(v) = p.edit().apply { if (v == null) remove("car_apps") else putStringSet("car_apps", v) }.apply()
}

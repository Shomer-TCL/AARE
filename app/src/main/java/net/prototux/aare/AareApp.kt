package net.prototux.aare

import android.app.Application

/** Application: keeps the TCL flip phone's MenuBar strip out of every activity's window (always on). */
class AareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TclMenuBar.install(this)
    }
}

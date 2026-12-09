package net.prototux.aare.car

/** What the car said, for the launcher and [net.prototux.aare.launcher.CarAppsProvider]'s "state". */
object CarState {
    @Volatile var connected = false
    @Volatile var headUnit = ""
    /** The car says it is moving (its driving status is restricted). */
    @Volatile var driving = false
    /** The car's night mode (headlights / dusk). */
    @Volatile var night = false
    /** The hidden car display's id, or -1. */
    @Volatile var displayId = -1

    fun reset() { connected = false; headUnit = ""; driving = false; night = false; displayId = -1 }
}

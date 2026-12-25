package net.prototux.aare.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/** Store 0.1.4's own list, which has no "Only in the car". */
class StoreControlsTest {
    @Test fun blockedWhileOn() = assertEquals(
        StoreControls.Now(blocked = setOf("com.waze", "org.example.games")),
        StoreControls.state(1, "[\"com.waze\",\"org.example.games\"]"),
    )

    @Test fun nothingWhileOff() = assertEquals(StoreControls.Now(), StoreControls.state(0, "[\"com.waze\"]"))

    @Test fun onWithNoBlockedApps() = assertEquals(StoreControls.Now(), StoreControls.state(1, "[]"))
}

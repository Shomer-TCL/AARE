package net.prototux.aare.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PickNavTest {
    private val here = setOf("net.osmand", "com.waze")

    @Test fun chosenFirst() = assertEquals("com.waze", CarApps.pickNav(setOf("com.waze"), emptySet()) { it in here })

    @Test fun elseAnyInstalled() = assertEquals("net.osmand", CarApps.pickNav(emptySet(), emptySet()) { it in here })

    @Test fun onlyCarNeedsChoosing() {
        assertEquals("com.waze", CarApps.pickNav(emptySet(), setOf("net.osmand")) { it in here })
        assertNull(CarApps.pickNav(emptySet(), here) { it in here })
        assertEquals("net.osmand", CarApps.pickNav(setOf("net.osmand"), here) { it in here })
    }
}

package com.eink.screensaver

import org.junit.Assert.*
import org.junit.Test

class VendorWakeCycleTest {
    @Test fun confirmedSleepFollowedByUserWakeInvalidatesWatchdog() {
        val cycle = VendorWakeCycle()
        val watchdog = cycle.begin()
        assertTrue(cycle.finish())
        assertFalse(cycle.owns(watchdog))
        assertFalse(cycle.finish())
    }

    @Test fun staleDrawCannotPutNewCycleToSleep() {
        val cycle = VendorWakeCycle()
        val old = cycle.begin()
        cycle.finish()
        val current = cycle.begin()
        assertFalse(cycle.owns(old))
        assertTrue(cycle.owns(current))
    }
}

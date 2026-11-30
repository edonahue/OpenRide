// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.sensor.BikeMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RideStateBroadcasterTest {
    @Test
    fun `intent carries state, elapsed, power and cadence and nothing about the rider`() {
        val i = RideStateBroadcaster.intentFor(RideSessionState.Active, 125, BikeMetrics(88, 40, 151, 17.0))
        assertEquals(RideStateBroadcaster.ACTION, i.action)
        assertEquals("active", i.getStringExtra(RideStateBroadcaster.EXTRA_STATE))
        assertEquals(125, i.getIntExtra(RideStateBroadcaster.EXTRA_ELAPSED_SEC, -1))
        assertEquals(151, i.getIntExtra(RideStateBroadcaster.EXTRA_POWER_W, -1))
        assertEquals(88, i.getIntExtra(RideStateBroadcaster.EXTRA_CADENCE_RPM, -1))
        assertEquals(2, i.getIntExtra(RideStateBroadcaster.EXTRA_API, 0))
        assertEquals(
            setOf("apiVersion", "state", "sessionId", "elapsedSec", "powerW", "cadenceRpm", "recoverable"),
            i.extras!!.keySet(),
        )
        assertFalse(i.extras!!.keySet().any { it.contains("profile", ignoreCase = true) })
    }

    @Test
    fun `every session state has a stable name`() {
        assertEquals("idle", RideStateBroadcaster.stateName(RideSessionState.Idle))
        assertEquals("paused", RideStateBroadcaster.stateName(RideSessionState.Paused))
        val ride = Ride(profileId = 1, startEpochMs = 0, durationSec = 1, avgCadence = 0, maxCadence = 0,
            avgPower = 0, maxPower = 0, avgResistance = 0, outputKj = 0.0, calories = 0)
        assertEquals("finished", RideStateBroadcaster.stateName(RideSessionState.Finished(ride)))
    }
}

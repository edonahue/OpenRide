// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import android.content.Context
import android.content.Intent
import dev.digitalducktape.openride.core.sensor.BikeMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Tells other apps on the bike (a launcher or app switcher) that a ride is recording, so they can offer
 * "Back to ride" and avoid ending things while one is in progress. Sent on every state change and every
 * [INTERVAL_MS] while Active or Paused, as an implicit broadcast (only receivers registered at runtime get
 * it). It carries no rider identity: only the state, elapsed seconds, power and cadence.
 *
 * Contract: action [ACTION]; extras [EXTRA_STATE] ("idle" | "active" | "paused" | "finished"),
 * [EXTRA_ELAPSED_SEC], [EXTRA_POWER_W], [EXTRA_CADENCE_RPM]. To return to the ride, launch the app's
 * launcher intent.
 */
class RideStateBroadcaster(
    private val context: Context,
    private val state: StateFlow<RideSessionState>,
    private val elapsedSec: StateFlow<Int>,
    private val metrics: StateFlow<BikeMetrics>,
    private val scope: CoroutineScope,
) {
    fun start() {
        scope.launch {
            state.collectLatest { s ->
                val riding = s == RideSessionState.Active || s == RideSessionState.Paused
                do {
                    runCatching { context.sendBroadcast(intentFor(s, elapsedSec.value, metrics.value)) }
                    if (riding) delay(INTERVAL_MS)
                } while (riding)
            }
        }
    }

    companion object {
        const val ACTION = "dev.digitalducktape.openride.action.RIDE_STATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_ELAPSED_SEC = "elapsedSec"
        const val EXTRA_POWER_W = "powerW"
        const val EXTRA_CADENCE_RPM = "cadenceRpm"
        const val INTERVAL_MS = 5_000L

        fun stateName(s: RideSessionState): String = when (s) {
            RideSessionState.Idle -> "idle"
            RideSessionState.Active -> "active"
            RideSessionState.Paused -> "paused"
            is RideSessionState.Finished -> "finished"
        }

        fun intentFor(s: RideSessionState, elapsed: Int, m: BikeMetrics): Intent =
            Intent(ACTION)
                .putExtra(EXTRA_STATE, stateName(s))
                .putExtra(EXTRA_ELAPSED_SEC, elapsed)
                .putExtra(EXTRA_POWER_W, m.powerWatts)
                .putExtra(EXTRA_CADENCE_RPM, m.cadenceRpm)
    }
}

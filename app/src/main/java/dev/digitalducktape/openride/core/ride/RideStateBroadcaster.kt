// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import dev.digitalducktape.openride.core.sensor.BikeMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Tells a launcher or app switcher on the bike that a ride is recording, so it can offer "Back to ride" and avoid
 * ending things while one is in progress. Sent on every state change, every [INTERVAL_MS] while Active or Paused,
 * and in reply to [ACTION_REQUEST] (so a switcher that has just started needn't wait). It carries no rider identity.
 *
 * When the build names a [companionPackage] (`-Popenride.companionPackage=`), the broadcast goes to that app only;
 * otherwise it is implicit. Broadcasts aren't authenticated: treat them as display hints, never as authority.
 *
 * Contract (API [API_VERSION]): action [ACTION]; extras [EXTRA_API], [EXTRA_STATE]
 * ("idle" | "active" | "paused" | "finished"), [EXTRA_SESSION_ID] (opaque; empty before the first ride),
 * [EXTRA_ELAPSED_SEC], [EXTRA_POWER_W], [EXTRA_CADENCE_RPM], [EXTRA_RECOVERABLE] (interrupted rides waiting).
 * To return to the ride, launch the app's launcher intent.
 */
class RideStateBroadcaster(
    private val context: Context,
    private val state: StateFlow<RideSessionState>,
    private val elapsedSec: StateFlow<Int>,
    private val metrics: StateFlow<BikeMetrics>,
    private val scope: CoroutineScope,
    private val sessionId: () -> String = { "" },
    private val recoverable: () -> Int = { 0 },
    private val companionPackage: String = "",
) {
    fun start() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = send(state.value)
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_REQUEST), ContextCompat.RECEIVER_EXPORTED)
        scope.launch {
            state.collectLatest { s ->
                val riding = s == RideSessionState.Active || s == RideSessionState.Paused
                do {
                    send(s)
                    if (riding) delay(INTERVAL_MS)
                } while (riding)
            }
        }
    }

    private fun send(s: RideSessionState) {
        runCatching {
            val intent = intentFor(s, elapsedSec.value, metrics.value, sessionId(), recoverable())
            if (companionPackage.isNotEmpty()) intent.setPackage(companionPackage)
            context.sendBroadcast(intent)
        }
    }

    companion object {
        const val ACTION = "dev.digitalducktape.openride.action.RIDE_STATE"
        const val ACTION_REQUEST = "dev.digitalducktape.openride.action.REQUEST_RIDE_STATE"
        const val API_VERSION = 2
        const val EXTRA_API = "apiVersion"
        const val EXTRA_STATE = "state"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_ELAPSED_SEC = "elapsedSec"
        const val EXTRA_POWER_W = "powerW"
        const val EXTRA_CADENCE_RPM = "cadenceRpm"
        const val EXTRA_RECOVERABLE = "recoverable"
        const val INTERVAL_MS = 5_000L

        fun stateName(s: RideSessionState): String = when (s) {
            RideSessionState.Idle -> "idle"
            RideSessionState.Active -> "active"
            RideSessionState.Paused -> "paused"
            is RideSessionState.Finished -> "finished"
        }

        fun intentFor(
            s: RideSessionState,
            elapsed: Int,
            m: BikeMetrics,
            sessionId: String = "",
            recoverable: Int = 0,
        ): Intent =
            Intent(ACTION)
                .putExtra(EXTRA_API, API_VERSION)
                .putExtra(EXTRA_STATE, stateName(s))
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(EXTRA_ELAPSED_SEC, elapsed)
                .putExtra(EXTRA_POWER_W, m.powerWatts)
                .putExtra(EXTRA_CADENCE_RPM, m.cadenceRpm)
                .putExtra(EXTRA_RECOVERABLE, recoverable)
    }
}

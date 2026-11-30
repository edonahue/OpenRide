// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import android.content.Context
import android.os.PowerManager

/** How long the CPU must stay awake for the ride. */
enum class WakeHold {
    /** Not recording, or paused by the rider: let the device sleep. */
    NONE,
    /** Recording: the 1 Hz ticker must keep running with the screen off. */
    RECORDING,
    /** Auto-paused: keep watching for pedalling for a while, then let a walked-away ride sleep. */
    WAITING_FOR_PEDALS;

    companion object {
        fun of(state: RideSessionState, autoPaused: Boolean): WakeHold = when {
            state == RideSessionState.Active -> RECORDING
            state == RideSessionState.Paused && autoPaused -> WAITING_FOR_PEDALS
            else -> NONE
        }
    }
}

/** A partial wake lock (CPU only; the screen may still turn off) driven by [WakeHold]. */
class RideWakeLock(context: Context) {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenRide:ride")
        .apply { setReferenceCounted(false) }

    val isHeld: Boolean get() = lock.isHeld

    fun apply(hold: WakeHold) {
        when (hold) {
            // Time limits are a backstop against a ride left running for ever.
            WakeHold.RECORDING -> lock.acquire(MAX_RECORDING_MS)
            WakeHold.WAITING_FOR_PEDALS -> lock.acquire(MAX_WAIT_MS)
            WakeHold.NONE -> release()
        }
    }

    fun release() {
        if (lock.isHeld) lock.release()
    }

    private companion object {
        const val MAX_RECORDING_MS = 6 * 60 * 60 * 1000L
        const val MAX_WAIT_MS = 10 * 60 * 1000L
    }
}

// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

/**
 * **Synthetic** cycling traces for tests: a scripted sequence of segments fed to a [FakeBikeDataSource] one second
 * at a time. Test source only, so a synthetic ride can never reach a real rider's history.
 */
data class Segment(val seconds: Int, val cadence: Int, val resistance: Int, val power: Int)

object SyntheticTraces {
    val STEADY = listOf(Segment(30, 85, 40, 150))
    val RESISTANCE_STEPS = listOf(Segment(10, 80, 30, 100), Segment(10, 80, 40, 140), Segment(10, 80, 50, 185))
    /** Pedalling, a stop long enough to auto-pause, then pedalling again. */
    val STOP_AND_RESTART = listOf(Segment(10, 80, 40, 130), Segment(8, 0, 40, 0), Segment(10, 90, 40, 160))
    /** The sensor board going quiet mid-ride reads as zeros. */
    val SENSOR_DROPOUT = listOf(Segment(10, 80, 40, 130), Segment(2, 0, 0, 0), Segment(10, 80, 40, 130))

    fun totalSeconds(trace: List<Segment>) = trace.sumOf { it.seconds }
}

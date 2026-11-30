// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.data.RideRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An interrupted ride waiting for its rider's decision. */
data class InterruptedRide(
    val unfinished: UnfinishedRide,
    val riderName: String,
    val durationSec: Int,
    /** False when no second of it has any cadence: probably not a real ride. */
    val pedalled: Boolean,
    /** Recent enough, and of a kind that can be picked up again (a games visit can't). */
    val canResume: Boolean,
) {
    val id: String get() = unfinished.id
    val profileId: Long get() = unfinished.meta.profileId
    val startEpochMs: Long get() = unfinished.meta.startEpochMs
}

/** The result of asking to save an interrupted ride. */
enum class SaveInterrupted { SAVED, NOTHING_TO_SAVE, FAILED }

/**
 * The rides that were cut off (the app was killed, crashed, or the tablet restarted) and what the rider does with
 * them: resume, save, discard, or decide later. Nothing is saved or deleted without that decision.
 */
class InterruptedRides(
    private val store: RideCheckpointStore,
    private val repository: RideRepository,
    private val manager: RideSessionManager,
    private val riderName: suspend (Long) -> String?,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val postponed = mutableSetOf<String>()
    private val _pending = MutableStateFlow<List<InterruptedRide>>(emptyList())
    /** Rides awaiting a decision, oldest first, without the ones put off until the next launch. */
    val pending: StateFlow<List<InterruptedRide>> = _pending.asStateFlow()

    suspend fun refresh() = mutex.withLock { reload() }

    suspend fun save(id: String): SaveInterrupted = mutex.withLock {
        val ride = find(id) ?: return@withLock SaveInterrupted.NOTHING_TO_SAVE
        val result = try {
            val saved: Ride? = RideRecovery.save(store, repository, ride.unfinished)
            if (saved == null) SaveInterrupted.NOTHING_TO_SAVE else SaveInterrupted.SAVED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SaveInterrupted.FAILED
        }
        reload()
        result
    }

    suspend fun discard(id: String) = mutex.withLock {
        runCatching { store.remove(id) }
        reload()
    }

    /** Resumes the ride, paused, if it still can be. The caller then selects its rider and shows the ride screen. */
    suspend fun resume(id: String): Boolean = mutex.withLock {
        val ride = find(id) ?: return@withLock false
        val ok = ride.canResume && manager.resumeInterrupted(ride.unfinished)
        reload()
        ok
    }

    /** Hides the ride until the app next starts. Its checkpoint stays. */
    suspend fun decideLater(id: String) = mutex.withLock {
        postponed += id
        reload()
    }

    private fun find(id: String) = _pending.value.firstOrNull { it.id == id }

    private suspend fun reload() {
        val now = nowEpochMs()
        _pending.value = RideRecovery.pending(store, repository) { riderName(it) != null }
            .filter { it.id !in postponed }
            .map { u ->
                val age = now - u.lastWriteEpochMs
                InterruptedRide(
                    unfinished = u,
                    riderName = riderName(u.meta.profileId).orEmpty(),
                    durationSec = u.samples.maxOf { it.tSec } + 1,
                    pedalled = u.samples.any { it.cadence > 0 },
                    canResume = u.meta.gamePlan == null && u.lastWriteEpochMs > 0 && age in 0..RESUME_WINDOW_MS,
                )
            }
    }

    companion object {
        const val RESUME_WINDOW_MS = 10 * 60 * 1000L
    }
}

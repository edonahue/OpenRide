// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.digitalducktape.openride.core.ride

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.digitalducktape.openride.core.data.InMemoryDatabaseRule
import dev.digitalducktape.openride.core.data.Profile
import dev.digitalducktape.openride.core.data.ProfileRepository
import dev.digitalducktape.openride.core.data.RideRepository
import dev.digitalducktape.openride.core.telemetry.RideEntry
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic rides only: see [SyntheticTraces]. */
@RunWith(AndroidJUnit4::class)
class InterruptedRidesTest {

    @get:Rule val database = InMemoryDatabaseRule()
    private val db get() = database.db
    private lateinit var rides: RideRepository
    private lateinit var profiles: ProfileRepository
    private var rider = 0L
    private var other = 0L
    private val bike = FakeBikeDataSource()
    private val store = RecordingCheckpointStore()
    private var wall = 1_000_000L

    @Before
    fun setUp() = runTest {
        rides = RideRepository(db, db.rideDao())
        profiles = ProfileRepository(db.profileDao())
        rider = newRider("Test Rider")
        other = newRider("Other Test Rider")
    }

    private suspend fun newRider(name: String) = profiles.createProfile(
        Profile(name = name, avatarEmoji = "🚴", avatarColor = 0, weightKg = null, ftp = null),
    )

    private fun TestScope.manager() = RideSessionManager(bike, rides, backgroundScope, checkpoint = store) { wall }

    private fun interrupted(manager: RideSessionManager) =
        InterruptedRides(store, rides, manager, { profiles.getProfile(it)?.name }, nowEpochMs = { wall })

    private fun TestScope.ride(manager: RideSessionManager, trace: List<Segment>) {
        for (segment in trace) {
            bike.setMetrics(segment.cadence, segment.resistance, segment.power)
            repeat(segment.seconds) { advanceTimeBy(1_000); runCurrent() }
        }
    }

    /** A ride by [who] that dies after [trace]. */
    private fun TestScope.cutOff(who: Long, trace: List<Segment>, startedAt: Long = wall) {
        wall = startedAt
        val m = manager()
        m.start(who, entry = RideEntry.HOME_QUICK_START, route = false)
        ride(m, trace)
        m.pause()
        store.die(lastWriteEpochMs = wall)
    }

    @Test
    fun `nothing is saved without a decision, and the ride names its rider`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val list = interrupted(manager())
        list.refresh()

        val pending = list.pending.value.single()
        assertEquals("Test Rider", pending.riderName)
        assertEquals(30, pending.durationSec)
        assertTrue(pending.pedalled)
        assertTrue(pending.canResume)
        assertTrue(db.rideDao().getAllRidesOnce().isEmpty())
    }

    @Test
    fun `save writes it to its own rider once`() = runTest {
        cutOff(rider, SyntheticTraces.RESISTANCE_STEPS)
        val list = interrupted(manager())
        list.refresh()
        val id = list.pending.value.single().id

        assertEquals(SaveInterrupted.SAVED, list.save(id))
        assertEquals(SaveInterrupted.NOTHING_TO_SAVE, list.save(id))
        val saved = db.rideDao().getAllRidesOnce().single()
        assertEquals(rider, saved.profileId)
        assertEquals(30, saved.durationSec)
        assertEquals(185, saved.maxPower)
        assertEquals(40, saved.avgResistance)
        assertTrue(list.pending.value.isEmpty())
    }

    @Test
    fun `discard removes it and saves nothing`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val list = interrupted(manager())
        list.refresh()
        list.discard(list.pending.value.single().id)
        assertTrue(list.pending.value.isEmpty())
        assertTrue(store.earlier.isEmpty())
        assertTrue(db.rideDao().getAllRidesOnce().isEmpty())
    }

    @Test
    fun `decide later hides it for this launch only`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val first = interrupted(manager())
        first.refresh()
        first.decideLater(first.pending.value.single().id)
        assertTrue(first.pending.value.isEmpty())
        assertEquals(1, store.earlier.size)

        val nextLaunch = interrupted(manager())
        nextLaunch.refresh()
        assertEquals(1, nextLaunch.pending.value.size)
    }

    @Test
    fun `resume comes back paused, continues the same ride, and saves it once for its own rider`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val manager = manager()
        val sessionBefore = store.earlier.values.single().meta.sessionId
        val list = interrupted(manager)
        list.refresh()
        wall += 5 * 60_000                        // five minutes later

        assertTrue(list.resume(list.pending.value.single().id))
        assertEquals(RideSessionState.Paused, manager.state.value)
        assertEquals(30, manager.elapsedSec.value)
        assertEquals(sessionBefore, manager.sessionId)
        advanceTimeBy(60_000)                     // paused time doesn't count
        runCurrent()
        assertEquals(30, manager.elapsedSec.value)

        manager.resume()
        ride(manager, listOf(Segment(10, 100, 60, 250)))
        val saved = requireNotNull(manager.stop())
        assertEquals(rider, saved.profileId)
        assertEquals(40, saved.durationSec)
        assertEquals(250, saved.maxPower)
        assertEquals(175, saved.avgPower)          // (30 × 150 + 10 × 250) / 40
        assertEquals((0 until 40).toList(), rides.getSamples(saved.id).map { it.tSec })
        assertEquals(1, db.rideDao().getAllRidesOnce().size)
        assertTrue(store.earlier.isEmpty())
    }

    @Test
    fun `a resumed ride that dies again is still one ride`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val manager = manager()
        val list = interrupted(manager)
        list.refresh()
        list.resume(list.pending.value.single().id)
        manager.resume()
        ride(manager, listOf(Segment(20, 80, 40, 150)))
        manager.pause()
        store.die(lastWriteEpochMs = wall)

        val after = interrupted(manager())
        after.refresh()
        assertEquals(50, after.pending.value.single().durationSec)
    }

    @Test
    fun `an old ride, or a games visit, can be saved but not resumed`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        wall += InterruptedRides.RESUME_WINDOW_MS + 1
        val manager = manager()
        manager.start(rider, gamePlan = "circuit-20", entry = RideEntry.GAMES, route = false)
        ride(manager, SyntheticTraces.STEADY)
        manager.pause()
        store.die(lastWriteEpochMs = wall)

        val m = manager()
        val list = interrupted(m)
        list.refresh()
        assertEquals(listOf(false, false), list.pending.value.map { it.canResume })
        assertFalse(list.resume(list.pending.value.first().id))
        assertEquals(RideSessionState.Idle, m.state.value)
        assertEquals(2, store.earlier.size)
    }

    @Test
    fun `a new rider's ride leaves the previous rider's interrupted ride alone`() = runTest {
        cutOff(rider, SyntheticTraces.STEADY)
        val manager = manager()
        manager.start(other, entry = RideEntry.HOME_QUICK_START, route = false)
        ride(manager, SyntheticTraces.RESISTANCE_STEPS)
        val theirs = requireNotNull(manager.stop())
        assertEquals(other, theirs.profileId)

        val list = interrupted(manager)
        list.refresh()
        assertEquals(rider, list.pending.value.single().profileId)
    }

    @Test
    fun `a ride with no pedalling is flagged`() = runTest {
        cutOff(rider, listOf(Segment(20, 0, 42, 0)))
        val list = interrupted(manager())
        list.refresh()
        assertFalse(list.pending.value.single().pedalled)
    }

    @Test
    fun `synthetic stops and dropouts auto-pause and carry on`() = runTest {
        for (trace in listOf(SyntheticTraces.STOP_AND_RESTART, SyntheticTraces.SENSOR_DROPOUT)) {
            val manager = manager()
            manager.start(rider, entry = RideEntry.HOME_QUICK_START, route = false)
            ride(manager, trace)
            val saved = requireNotNull(manager.stop())
            if (trace == SyntheticTraces.STOP_AND_RESTART) {
                // the stop auto-pauses, so most of its 8 seconds aren't counted
                assertTrue(saved.durationSec < SyntheticTraces.totalSeconds(trace) - 3)
            } else {
                // a 2-second dropout is under the auto-pause threshold: every second is kept
                assertEquals(SyntheticTraces.totalSeconds(trace), saved.durationSec)
            }
            val t = rides.getSamples(saved.id).map { it.tSec }
            assertEquals(t.sorted().distinct(), t)
            manager.reset()
            wall += 1
        }
    }
}

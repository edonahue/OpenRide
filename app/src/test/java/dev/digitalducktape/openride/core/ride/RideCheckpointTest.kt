// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.digitalducktape.openride.core.ride

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.digitalducktape.openride.core.data.InMemoryDatabaseRule
import dev.digitalducktape.openride.core.data.Profile
import dev.digitalducktape.openride.core.data.ProfileRepository
import dev.digitalducktape.openride.core.data.RideRepository
import dev.digitalducktape.openride.core.data.RideSample
import dev.digitalducktape.openride.core.telemetry.DiscardReason
import dev.digitalducktape.openride.core.telemetry.RideEntry
import java.io.File
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Records every call, so tests can check what [RideSessionManager] checkpoints and when. */
private class RecordingCheckpointStore : RideCheckpointStore {
    var meta: RideCheckpointMeta? = null
    val samples = mutableListOf<RideSample>()
    var appendCalls = 0
    var cleared = 0
    override fun begin(meta: RideCheckpointMeta) { this.meta = meta; samples.clear() }
    override fun updateMeta(meta: RideCheckpointMeta) { this.meta = meta }
    override fun append(samples: List<RideSample>) { appendCalls++; this.samples += samples }
    override fun load(): UnfinishedRide? = meta?.let { UnfinishedRide(it, samples.toList()) }
    override fun clear() { cleared++; meta = null; samples.clear() }
}

@RunWith(AndroidJUnit4::class)
class RideCheckpointTest {

    @get:Rule val database = InMemoryDatabaseRule()
    @get:Rule val tmp = TemporaryFolder()
    private val db get() = database.db
    private lateinit var rideRepository: RideRepository
    private var profileId = 0L
    private lateinit var bike: FakeBikeDataSource

    @Before
    fun setUp() = runTest {
        rideRepository = RideRepository(db, db.rideDao())
        profileId = ProfileRepository(db.profileDao()).createProfile(
            Profile(name = "Test Rider", avatarEmoji = "🚴", avatarColor = 0xFF3FC8BE.toInt(), weightKg = null, ftp = null),
        )
        bike = FakeBikeDataSource()
    }

    // --- File store -----------------------------------------------------------------------

    @Test
    fun `file store round-trips metadata and samples`() {
        val store = FileRideCheckpointStore(File(tmp.root, "cp"))
        store.begin(RideCheckpointMeta(profileId = 7, startEpochMs = 1_000, videoId = "abc", gamePlan = null))
        store.append(listOf(RideSample(0, 0, 80, 40, 150, 120), RideSample(0, 1, 82, 40, 155, null)))
        store.append(listOf(RideSample(0, 2, 84, 41, 160, 121)))
        store.updateMeta(RideCheckpointMeta(7, 1_000, "abc", "circuit-20"))

        val loaded = requireNotNull(store.load())
        assertEquals(RideCheckpointMeta(7, 1_000, "abc", "circuit-20"), loaded.meta)
        assertEquals(listOf(0, 1, 2), loaded.samples.map { it.tSec })
        assertEquals(listOf(120, null, 121), loaded.samples.map { it.heartRateBpm })
        assertEquals(160, loaded.samples.last().power)
    }

    @Test
    fun `file store skips a line torn by a crash and duplicate seconds`() {
        val dir = File(tmp.root, "cp")
        val store = FileRideCheckpointStore(dir)
        store.begin(RideCheckpointMeta(1, 5, null, null))
        store.append(listOf(RideSample(0, 0, 80, 40, 150, null), RideSample(0, 1, 81, 40, 151, null)))
        File(dir, "samples.csv").appendText("1,99,99,999,\n2,8")  // a duplicate second, then a torn line

        val loaded = requireNotNull(store.load())
        assertEquals(listOf(0, 1), loaded.samples.map { it.tSec })
        assertEquals(81, loaded.samples[1].cadence)
    }

    @Test
    fun `file store is empty after clear and before begin`() {
        val store = FileRideCheckpointStore(File(tmp.root, "cp"))
        assertNull(store.load())
        store.begin(RideCheckpointMeta(1, 5, null, null))
        store.clear()
        assertNull(store.load())
        store.append(listOf(RideSample(0, 0, 1, 1, 1, null)))  // no ride begun: ignored
        assertNull(store.load())
    }

    // --- Session manager checkpointing ----------------------------------------------------

    @Test
    fun `a ride checkpoints every ten seconds and on pause`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 42_000L }
        bike.setMetrics(cadenceRpm = 85, resistancePercent = 45, powerWatts = 170)
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        assertEquals(RideCheckpointMeta(profileId, 42_000L, null, null), store.meta)

        advanceTimeBy(25_000)
        runCurrent()
        assertEquals(20, store.samples.size)      // flushed at 10 s and 20 s
        assertEquals(2, store.appendCalls)

        manager.pause()
        assertEquals(25, store.samples.size)      // pause flushes the rest
        assertEquals((0 until 25).toList(), store.samples.map { it.tSec })
    }

    @Test
    fun `stop and discard clear the checkpoint`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 1L }
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(12_000)
        runCurrent()
        assertNotNull(manager.stop())
        assertNull(store.meta)
        assertEquals(1, store.cleared)

        manager.reset()
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(3_000)
        runCurrent()
        manager.discard(DiscardReason.NONE)
        assertNull(store.meta)
        assertEquals(2, store.cleared)
    }

    @Test
    fun `a failing checkpoint never breaks the ride`() = runTest {
        val broken = object : RideCheckpointStore {
            override fun begin(meta: RideCheckpointMeta) = error("disk full")
            override fun updateMeta(meta: RideCheckpointMeta) = error("disk full")
            override fun append(samples: List<RideSample>) = error("disk full")
            override fun load(): UnfinishedRide? = null
            override fun clear() = error("disk full")
        }
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = broken) { 9L }
        bike.setMetrics(cadenceRpm = 70, resistancePercent = 30, powerWatts = 100)
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(15_000)
        runCurrent()
        manager.pause()
        manager.resume()
        val ride = requireNotNull(manager.stop())
        assertEquals(15, ride.durationSec)
        assertEquals(15, rideRepository.getSamples(ride.id).size)
    }

    // --- Recovery -------------------------------------------------------------------------

    @Test
    fun `recovery saves an unfinished ride with the same aggregates stop would`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 77_000L }
        bike.setMetrics(cadenceRpm = 90, resistancePercent = 50, powerWatts = 200)
        manager.start(profileId, videoId = "vid1", entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(20_000)
        runCurrent()
        // The process dies here: the manager is gone, only the checkpoint remains.

        val ride = requireNotNull(RideRecovery.recover(store, rideRepository))
        assertEquals(profileId, ride.profileId)
        assertEquals(77_000L, ride.startEpochMs)
        assertEquals(20, ride.durationSec)
        assertEquals(90, ride.avgCadence)
        assertEquals(200, ride.maxPower)
        assertEquals(50, ride.avgResistance)
        assertEquals(4.0, ride.outputKj, 0.0001)
        assertEquals("vid1", ride.videoId)
        assertEquals(20, rideRepository.getSamples(ride.id).size)
        assertNull(store.meta)
    }

    @Test
    fun `recovery never duplicates a ride already saved`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 5_000L }
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(10_000)
        runCurrent()
        val kept = store.load()!!
        manager.stop()                                   // saved normally ...
        store.begin(kept.meta); store.append(kept.samples) // ... but the checkpoint survived a crash before clear()

        assertNull(RideRecovery.recover(store, rideRepository))
        assertEquals(1, db.rideDao().getStartTimes(profileId).size)
        assertNull(store.meta)
    }

    @Test
    fun `recovery drops an empty checkpoint and one for a deleted rider`() = runTest {
        val store = RecordingCheckpointStore()
        store.begin(RideCheckpointMeta(profileId, 1L, null, null))
        assertNull(RideRecovery.recover(store, rideRepository))
        assertNull(store.meta)

        store.begin(RideCheckpointMeta(profileId = 999_999, startEpochMs = 2L, videoId = null, gamePlan = null))
        store.append(listOf(RideSample(0, 0, 80, 40, 150, null)))
        assertNull(RideRecovery.recover(store, rideRepository))
        assertNull(store.meta)
        assertFalse(db.rideDao().getAllRidesOnce().any { it.profileId == 999_999L })
        assertTrue(db.rideDao().getAllRidesOnce().isEmpty())
    }
}

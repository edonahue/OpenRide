// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.digitalducktape.openride.core.ride

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.data.RideDao
import dev.digitalducktape.openride.core.data.InMemoryDatabaseRule
import dev.digitalducktape.openride.core.data.Profile
import dev.digitalducktape.openride.core.data.ProfileRepository
import dev.digitalducktape.openride.core.data.RideRepository
import dev.digitalducktape.openride.core.data.RideSample
import dev.digitalducktape.openride.core.telemetry.DiscardReason
import dev.digitalducktape.openride.core.telemetry.RideEntry
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Records every call, so tests can check what [RideSessionManager] checkpoints and when. */
internal class RecordingCheckpointStore : RideCheckpointStore {
    var meta: RideCheckpointMeta? = null
    val samples = mutableListOf<RideSample>()
    val earlier = linkedMapOf<String, UnfinishedRide>()
    var appendCalls = 0
    var cleared = 0
    var failing = false
    private var n = 0
    private fun check() { if (failing) throw java.io.IOException("disk full") }
    override fun begin(meta: RideCheckpointMeta) { check(); this.meta = meta; samples.clear() }
    override fun updateMeta(meta: RideCheckpointMeta) { check(); this.meta = meta }
    override fun append(samples: List<RideSample>) { check(); appendCalls++; this.samples += samples }
    override fun adopt(id: String) {
        val u = earlier.remove(id) ?: throw java.io.IOException("no such ride checkpoint")
        meta = u.meta; samples.clear(); samples += u.samples
    }
    override fun clear() { cleared++; meta = null; samples.clear() }
    override fun unfinished(): List<UnfinishedRide> = earlier.values.toList()
    override fun remove(id: String) { earlier.remove(id) }
    /** The process dies: the current checkpoint becomes an earlier, unfinished one. */
    fun die(lastWriteEpochMs: Long = 0) {
        val m = meta ?: return
        val id = "ride-${++n}"
        earlier[id] = UnfinishedRide(id, m, samples.toList(), lastWriteEpochMs)
        meta = null
        samples.clear()
    }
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

    /** What a rider tapping "Save" on every interrupted ride does. */
    private suspend fun saveAll(store: RideCheckpointStore, repository: RideRepository = rideRepository) =
        RideRecovery.pending(store, repository) { ProfileRepository(db.profileDao()).getProfile(it) != null }
            .mapNotNull { runCatching { RideRecovery.save(store, repository, it) }.getOrNull() }

    // --- File store -----------------------------------------------------------------------

    private fun root() = File(tmp.root, "cp")
    private fun sample(t: Int, cadence: Int = 80, hr: Int? = null) = RideSample(0, t, cadence, 40, 150, hr)
    private fun samplesFile() = root().listFiles()!!.single().resolve("samples.csv")

    @Test
    fun `file store round-trips metadata and samples`() {
        val store = FileRideCheckpointStore(root())
        store.begin(RideCheckpointMeta(profileId = 7, startEpochMs = 1_000, videoId = "abc", gamePlan = null))
        store.append(listOf(sample(0, hr = 120), sample(1, cadence = 82)))
        store.append(listOf(sample(2, hr = 121)))
        store.updateMeta(RideCheckpointMeta(7, 1_000, "abc", "circuit-20"))

        // A new process: the same ride is now unfinished.
        val ride = FileRideCheckpointStore(root()).unfinished().single()
        assertEquals(RideCheckpointMeta(7, 1_000, "abc", "circuit-20"), ride.meta)
        assertEquals(listOf(0, 1, 2), ride.samples.map { it.tSec })
        assertEquals(listOf(120, null, 121), ride.samples.map { it.heartRateBpm })
    }

    @Test
    fun `a torn last line is skipped, even when it looks complete`() {
        val store = FileRideCheckpointStore(root())
        store.begin(RideCheckpointMeta(1, 5, null, null))
        store.append(listOf(sample(0), sample(1)))
        samplesFile().appendText("2,80,40,15")   // torn: "150," was being written
        val ride = FileRideCheckpointStore(root()).unfinished().single()
        assertEquals(listOf(0, 1), ride.samples.map { it.tSec })
    }

    @Test
    fun `appending after a torn line starts a fresh line, and duplicate seconds keep the first value`() {
        val store = FileRideCheckpointStore(root())
        store.begin(RideCheckpointMeta(1, 5, null, null))
        store.append(listOf(sample(0)))
        samplesFile().appendText("1,8")          // a failed write left half a line
        store.append(listOf(sample(1, cadence = 90), sample(2)))
        store.append(listOf(sample(2, cadence = 99)))
        val ride = FileRideCheckpointStore(root()).unfinished().single()
        assertEquals(listOf(0, 1, 2), ride.samples.map { it.tSec })
        assertEquals(listOf(80, 90, 80), ride.samples.map { it.cadence })
    }

    @Test
    fun `starting a new ride never erases an unrecovered one, even with the same start time`() {
        FileRideCheckpointStore(root()).apply {
            begin(RideCheckpointMeta(1, 5, null, null)); append(listOf(sample(0), sample(1)))
        }
        val next = FileRideCheckpointStore(root())
        next.begin(RideCheckpointMeta(2, 5, null, null))
        next.append(listOf(sample(0)))

        val old = next.unfinished().single()
        assertEquals(1L, old.meta.profileId)
        assertEquals(2, old.samples.size)
        next.remove(old.id)
        assertTrue(next.unfinished().isEmpty())
        next.append(listOf(sample(1)))           // the current ride is untouched
        assertEquals(2, FileRideCheckpointStore(root()).unfinished().single().samples.size)
    }

    @Test
    fun `clear removes only the current ride, and writing without one fails`() {
        val store = FileRideCheckpointStore(root())
        assertTrue(store.unfinished().isEmpty())
        assertThrows(java.io.IOException::class.java) { store.append(listOf(sample(0))) }
        store.begin(RideCheckpointMeta(1, 5, null, null))
        store.clear()
        assertTrue(FileRideCheckpointStore(root()).unfinished().isEmpty())
    }

    @Test
    fun `corrupt metadata is left on disk, not guessed at`() {
        FileRideCheckpointStore(root()).apply { begin(RideCheckpointMeta(1, 5, null, null)); append(listOf(sample(0))) }
        val dir = root().listFiles()!!.single()
        dir.resolve("meta").writeText("garbage")
        assertTrue(FileRideCheckpointStore(root()).unfinished().isEmpty())
        assertTrue(dir.resolve("samples.csv").exists())
    }

    @Test
    fun `an unwritable store reports failure`() {
        val blocker = tmp.newFile("blocker")     // a file where the directory should be
        assertThrows(java.io.IOException::class.java) {
            FileRideCheckpointStore(blocker).begin(RideCheckpointMeta(1, 5, null, null))
        }
    }

    // --- Session manager checkpointing ----------------------------------------------------

    @Test
    fun `a ride checkpoints every ten seconds and on pause`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 42_000L }
        bike.setMetrics(cadenceRpm = 85, resistancePercent = 45, powerWatts = 170)
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        assertEquals(RideCheckpointMeta(profileId, 42_000L, null, null, manager.sessionId), store.meta)
        assertTrue(manager.sessionId.isNotEmpty())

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
    fun `a failing checkpoint never breaks the ride, shows as unprotected, and catches up`() = runTest {
        val store = RecordingCheckpointStore().apply { failing = true }
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 9L }
        bike.setMetrics(cadenceRpm = 70, resistancePercent = 30, powerWatts = 100)
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        assertEquals(RideProtection.UNPROTECTED, manager.protection.value)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(RideProtection.UNPROTECTED, manager.protection.value)

        store.failing = false                    // space freed
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(RideProtection.OK, manager.protection.value)
        assertEquals((0 until 20).toList(), store.samples.map { it.tSec })   // nothing lost

        val ride = requireNotNull(manager.stop())
        assertEquals(25, ride.durationSec)
        assertEquals(25, rideRepository.getSamples(ride.id).size)
    }

    @Test
    fun `a failed save keeps the ride paused and a retry saves it once`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 11L }
        bike.setMetrics(cadenceRpm = 70, resistancePercent = 30, powerWatts = 100)
        manager.start(999_999, entry = RideEntry.HOME_QUICK_START, route = false)   // no such rider: insert fails
        advanceTimeBy(12_000)
        runCurrent()

        assertNull(manager.stop())
        assertEquals(RideSessionState.Paused, manager.state.value)
        assertEquals(RideProtection.SAVE_FAILED, manager.protection.value)
        assertEquals(12, store.samples.size)     // checkpoint kept
        assertEquals(0, store.cleared)

        ProfileRepository(db.profileDao()).createProfile(
            Profile(id = 999_999, name = "Late", avatarEmoji = "🚴", avatarColor = 0, weightKg = null, ftp = null),
        )
        val ride = requireNotNull(manager.stop())
        assertEquals(12, ride.durationSec)
        assertEquals(1, db.rideDao().getStartTimes(999_999).size)
    }

    @Test
    fun `two End ride taps save one ride`() = runTest {
        val manager = RideSessionManager(bike, rideRepository, backgroundScope) { 12L }
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(5_000)
        runCurrent()
        val both = listOf(async { manager.stop() }, async { manager.stop() }).awaitAll()
        assertEquals(1, both.filterNotNull().size)
        assertEquals(1, db.rideDao().getStartTimes(profileId).size)
    }

    // --- The monotonic clock --------------------------------------------------------------

    @Test
    fun `a suspended device leaves a gap instead of shortening the ride`() = runTest {
        var asleep = 0L
        val manager = RideSessionManager(
            bike, rideRepository, backgroundScope,
            monotonicMillis = { testScheduler.currentTime + asleep },
        ) { 13L }
        bike.setMetrics(cadenceRpm = 80, resistancePercent = 40, powerWatts = 100)
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(5_000)
        runCurrent()
        asleep = 120_000                         // two minutes in which the ticker couldn't run
        advanceTimeBy(5_000)
        runCurrent()

        val ride = requireNotNull(manager.stop())
        assertEquals(130, ride.durationSec)
        val t = rideRepository.getSamples(ride.id).map { it.tSec }
        assertEquals(10, t.size)                 // only what was really measured
        assertEquals(129, t.last())
        assertEquals(1.0, ride.outputKj, 0.0001)
    }

    @Test
    fun `paused time is not counted and part-seconds carry over`() = runTest {
        val manager = RideSessionManager(
            bike, rideRepository, backgroundScope,
            monotonicMillis = { testScheduler.currentTime },
        ) { 14L }
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(2_600)
        manager.pause()
        advanceTimeBy(60_000)
        manager.resume()
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(5, manager.elapsedSec.value)   // 2.6 s + 2.5 s of riding
        assertEquals(5, requireNotNull(manager.stop()).durationSec)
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
        store.die()

        val ride = saveAll(store).single()
        assertEquals(profileId, ride.profileId)
        assertEquals(77_000L, ride.startEpochMs)
        assertEquals(20, ride.durationSec)
        assertEquals(90, ride.avgCadence)
        assertEquals(200, ride.maxPower)
        assertEquals(4.0, ride.outputKj, 0.0001)
        assertEquals("vid1", ride.videoId)
        assertEquals(20, rideRepository.getSamples(ride.id).size)
        assertTrue(store.earlier.isEmpty())
    }

    @Test
    fun `several crashes are all recovered, each once`() = runTest {
        val store = RecordingCheckpointStore()
        for (start in listOf(100L, 200L, 300L)) {
            store.begin(RideCheckpointMeta(profileId, start, null, null))
            store.append(listOf(sample(0), sample(1)))
            store.die()
        }
        assertEquals(3, saveAll(store).size)
        assertTrue(saveAll(store).isEmpty())
        assertEquals(3, db.rideDao().getStartTimes(profileId).size)
    }

    @Test
    fun `recovery never duplicates a ride already saved`() = runTest {
        val store = RecordingCheckpointStore()
        val manager = RideSessionManager(bike, rideRepository, backgroundScope, checkpoint = store) { 5_000L }
        manager.start(profileId, entry = RideEntry.HOME_QUICK_START, route = false)
        advanceTimeBy(10_000)
        runCurrent()
        val meta = store.meta!!
        val kept = store.samples.toList()
        manager.stop()                                   // saved normally ...
        store.begin(meta); store.append(kept); store.die() // ... but the checkpoint survived a crash before clear()

        assertTrue(saveAll(store).isEmpty())
        assertEquals(1, db.rideDao().getStartTimes(profileId).size)
        assertTrue(store.earlier.isEmpty())
    }

    @Test
    fun `recovery drops an empty checkpoint and one for a deleted rider`() = runTest {
        val store = RecordingCheckpointStore()
        store.begin(RideCheckpointMeta(profileId, 1L, null, null)); store.die()
        store.begin(RideCheckpointMeta(999_999, 2L, null, null)); store.append(listOf(sample(0))); store.die()

        assertTrue(saveAll(store).isEmpty())
        assertTrue(store.earlier.isEmpty())
        assertTrue(db.rideDao().getAllRidesOnce().isEmpty())
    }

    @Test
    fun `recovery keeps the checkpoint when the database can't be written`() = runTest {
        val store = RecordingCheckpointStore()
        store.begin(RideCheckpointMeta(profileId, 3L, null, null)); store.append(listOf(sample(0))); store.die()
        val broken = RideRepository(db, FailingRideDao(db.rideDao()))

        assertTrue(saveAll(store, broken).isEmpty())
        assertEquals(1, store.earlier.size)
        assertEquals(1, saveAll(store).size)   // next launch
    }

    // --- Wake lock ------------------------------------------------------------------------

    @Test
    fun `the CPU is held while recording and for a while when auto-paused only`() {
        assertEquals(WakeHold.RECORDING, WakeHold.of(RideSessionState.Active, false))
        assertEquals(WakeHold.WAITING_FOR_PEDALS, WakeHold.of(RideSessionState.Paused, true))
        assertEquals(WakeHold.NONE, WakeHold.of(RideSessionState.Paused, false))
        assertEquals(WakeHold.NONE, WakeHold.of(RideSessionState.Idle, false))
    }

    @Test
    fun `the wake lock follows the hold and is released`() {
        val lock = RideWakeLock(ApplicationProvider.getApplicationContext())
        lock.apply(WakeHold.RECORDING)
        assertTrue(lock.isHeld)
        lock.apply(WakeHold.NONE)
        assertFalse(lock.isHeld)
        lock.apply(WakeHold.WAITING_FOR_PEDALS)
        lock.release()
        assertFalse(lock.isHeld)
    }
}

/** A DAO whose ride insert fails the way a full disk does. */
private class FailingRideDao(private val real: RideDao) : RideDao by real {
    override suspend fun insertRide(ride: Ride): Long = throw android.database.sqlite.SQLiteFullException("disk full")
}

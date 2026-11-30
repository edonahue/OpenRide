// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.data.RideRepository
import dev.digitalducktape.openride.core.data.RideSample
import java.io.File
import kotlin.math.roundToInt

/** What a ride in progress needs to be rebuilt after the process dies: who rode, when, and what. */
data class RideCheckpointMeta(
    val profileId: Long,
    val startEpochMs: Long,
    val videoId: String?,
    val gamePlan: String?,
)

/** A ride the last process started but never stopped: its metadata and every sample flushed so far. */
data class UnfinishedRide(val meta: RideCheckpointMeta, val samples: List<RideSample>)

/**
 * Crash-safe progress for the ride in progress. [RideSessionManager] writes the ride's metadata when it
 * starts and appends new samples every few seconds; a normal stop or discard clears it. If the process is
 * killed mid-ride (low memory while another app is in front, a crash, a reboot), [load] returns what was
 * recorded so [RideRecovery] can save it as a normal ride on the next launch.
 *
 * Implementations must never throw into the ride: [RideSessionManager] treats every call as best effort.
 */
interface RideCheckpointStore {
    fun begin(meta: RideCheckpointMeta)
    fun updateMeta(meta: RideCheckpointMeta)
    fun append(samples: List<RideSample>)
    fun load(): UnfinishedRide?
    fun clear()
}

/** Default for tests and callers that don't need durability. */
object NoOpRideCheckpointStore : RideCheckpointStore {
    override fun begin(meta: RideCheckpointMeta) = Unit
    override fun updateMeta(meta: RideCheckpointMeta) = Unit
    override fun append(samples: List<RideSample>) = Unit
    override fun load(): UnfinishedRide? = null
    override fun clear() = Unit
}

/**
 * File-backed [RideCheckpointStore] in the app's private storage: `meta` (replaced atomically via a temp file
 * and rename) and `samples.csv` (append-only, one second per line: `tSec,cadence,resistance,power,hr`).
 * A line torn by a crash mid-write is skipped on [load]; duplicate seconds keep their first value.
 */
class FileRideCheckpointStore(private val dir: File) : RideCheckpointStore {
    private val metaFile get() = File(dir, "meta")
    private val samplesFile get() = File(dir, "samples.csv")

    override fun begin(meta: RideCheckpointMeta) {
        dir.mkdirs()
        samplesFile.delete()
        writeMeta(meta)
    }

    override fun updateMeta(meta: RideCheckpointMeta) {
        if (metaFile.exists()) writeMeta(meta)
    }

    override fun append(samples: List<RideSample>) {
        if (samples.isEmpty() || !metaFile.exists()) return
        val text = buildString {
            for (s in samples) {
                append(s.tSec).append(',').append(s.cadence).append(',').append(s.resistance).append(',')
                    .append(s.power).append(',').append(s.heartRateBpm?.toString() ?: "").append('\n')
            }
        }
        java.io.FileOutputStream(samplesFile, true).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    override fun load(): UnfinishedRide? {
        if (!metaFile.exists()) return null
        val fields = metaFile.readLines().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
        }.toMap()
        val profileId = fields["profileId"]?.toLongOrNull() ?: return null
        val start = fields["startEpochMs"]?.toLongOrNull() ?: return null
        val meta = RideCheckpointMeta(
            profileId = profileId,
            startEpochMs = start,
            videoId = fields["videoId"]?.takeIf { it.isNotEmpty() },
            gamePlan = fields["gamePlan"]?.takeIf { it.isNotEmpty() },
        )
        val seen = HashSet<Int>()
        val samples = if (!samplesFile.exists()) emptyList() else samplesFile.readLines().mapNotNull { line ->
            val p = line.split(',')
            if (p.size != 5) return@mapNotNull null
            val t = p[0].toIntOrNull() ?: return@mapNotNull null
            val c = p[1].toIntOrNull() ?: return@mapNotNull null
            val r = p[2].toIntOrNull() ?: return@mapNotNull null
            val w = p[3].toIntOrNull() ?: return@mapNotNull null
            val hr = if (p[4].isEmpty()) null else (p[4].toIntOrNull() ?: return@mapNotNull null)
            if (!seen.add(t)) return@mapNotNull null
            RideSample(rideId = 0L, tSec = t, cadence = c, resistance = r, power = w, heartRateBpm = hr)
        }.sortedBy { it.tSec }
        return UnfinishedRide(meta, samples)
    }

    override fun clear() {
        samplesFile.delete()
        metaFile.delete()
    }

    private fun writeMeta(meta: RideCheckpointMeta) {
        val tmp = File(dir, "meta.tmp")
        tmp.writeText(
            "profileId=${meta.profileId}\nstartEpochMs=${meta.startEpochMs}\n" +
                "videoId=${meta.videoId.orEmpty()}\ngamePlan=${meta.gamePlan.orEmpty()}\n",
        )
        if (!tmp.renameTo(metaFile)) {
            metaFile.delete()
            tmp.renameTo(metaFile)
        }
    }
}

/**
 * Saves a ride the previous process left unfinished, then clears the checkpoint. Called once at launch,
 * before any new ride can start.
 *
 * - No samples: nothing worth keeping; the checkpoint is cleared.
 * - The profile already has a ride starting at the same moment (a crash between saving and clearing):
 *   not saved again, so a ride is never duplicated.
 * - The rider's profile was deleted meanwhile: the save fails its foreign key; the checkpoint is cleared.
 *
 * @return the saved ride, or `null` when nothing was recovered.
 */
object RideRecovery {
    private const val KCAL_PER_KJ = 0.96

    suspend fun recover(store: RideCheckpointStore, repository: RideRepository): Ride? {
        val unfinished = runCatching { store.load() }.getOrNull() ?: return null
        val samples = unfinished.samples
        if (samples.isEmpty()) {
            store.clear()
            return null
        }
        val meta = unfinished.meta
        val saved = runCatching {
            if (repository.hasRideStartingAt(meta.profileId, meta.startEpochMs)) {
                null
            } else {
                val ride = rideFromSamples(meta, samples)
                ride.copy(id = repository.saveRide(ride, samples))
            }
        }.getOrNull()
        store.clear()
        return saved
    }

    /** The same aggregates [RideSessionManager.stop] computes, derived from the per-second samples. */
    fun rideFromSamples(meta: RideCheckpointMeta, samples: List<RideSample>): Ride {
        val n = samples.size
        val outputKj = samples.sumOf { it.power } / 1000.0
        return Ride(
            profileId = meta.profileId,
            startEpochMs = meta.startEpochMs,
            durationSec = samples.maxOf { it.tSec } + 1,
            avgCadence = (samples.sumOf { it.cadence.toLong() } / n).toInt(),
            maxCadence = samples.maxOf { it.cadence },
            avgPower = (samples.sumOf { it.power.toLong() } / n).toInt(),
            maxPower = samples.maxOf { it.power },
            avgResistance = (samples.sumOf { it.resistance.toLong() } / n).toInt(),
            outputKj = outputKj,
            calories = (outputKj * KCAL_PER_KJ).roundToInt(),
            videoId = meta.videoId,
            gamePlan = meta.gamePlan,
        )
    }
}

// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import android.database.sqlite.SQLiteConstraintException
import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.data.RideRepository
import dev.digitalducktape.openride.core.data.RideSample
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

/** What a ride in progress needs to be rebuilt after the process dies: who rode, when, and what. */
data class RideCheckpointMeta(
    val profileId: Long,
    val startEpochMs: Long,
    val videoId: String?,
    val gamePlan: String?,
)

/** A ride an earlier process started but never stopped: its metadata and every sample flushed so far. */
data class UnfinishedRide(val id: String, val meta: RideCheckpointMeta, val samples: List<RideSample>)

/**
 * Crash-safe progress for rides in progress. [RideSessionManager] begins a checkpoint when a ride starts and
 * appends new samples every few seconds; a normal stop or discard clears it. If the process is killed mid-ride
 * (low memory, a crash, a reboot), [unfinished] returns what was recorded so [RideRecovery] can save it.
 *
 * Each ride has its own checkpoint: [begin] never touches an earlier one, so starting a new ride can't erase a
 * ride that hasn't been recovered yet. Writes throw on failure; the session manager catches and reports it.
 */
interface RideCheckpointStore {
    /** Starts this process's current checkpoint. */
    fun begin(meta: RideCheckpointMeta)
    fun updateMeta(meta: RideCheckpointMeta)
    /** Appends to the current checkpoint. */
    fun append(samples: List<RideSample>)
    /** Removes the current checkpoint (the ride was saved or discarded). */
    fun clear()
    /** Every checkpoint that isn't the current one, oldest first. */
    fun unfinished(): List<UnfinishedRide>
    /** Removes one unfinished checkpoint. */
    fun remove(id: String)
}

/** Default for tests and callers that don't need durability. */
object NoOpRideCheckpointStore : RideCheckpointStore {
    override fun begin(meta: RideCheckpointMeta) = Unit
    override fun updateMeta(meta: RideCheckpointMeta) = Unit
    override fun append(samples: List<RideSample>) = Unit
    override fun clear() = Unit
    override fun unfinished(): List<UnfinishedRide> = emptyList()
    override fun remove(id: String) = Unit
}

/**
 * File-backed [RideCheckpointStore] in the app's private storage: one directory per ride, `ride-<start>-<n>/`,
 * holding `meta` (written to a temp file, synced, renamed into place) and `samples.csv` (append-only and synced,
 * one second per line: `tSec,cadence,resistance,power,hr`). A line torn by a crash mid-write is skipped on read,
 * the next append starts on a fresh line, and duplicate seconds keep their first value.
 */
class FileRideCheckpointStore(private val root: File) : RideCheckpointStore {
    private var current: File? = null

    @Synchronized
    override fun begin(meta: RideCheckpointMeta) {
        current = null
        var n = 0
        var dir = File(root, "ride-${meta.startEpochMs}-$n")
        while (dir.exists()) dir = File(root, "ride-${meta.startEpochMs}-${++n}")
        if (!dir.mkdirs()) throw IOException("cannot create a ride checkpoint")
        writeMeta(dir, meta)
        current = dir
    }

    @Synchronized
    override fun updateMeta(meta: RideCheckpointMeta) {
        current?.let { writeMeta(it, meta) }
    }

    @Synchronized
    override fun append(samples: List<RideSample>) {
        val dir = current ?: throw IOException("no ride checkpoint is open")
        if (samples.isEmpty()) return
        val file = File(dir, "samples.csv")
        val text = buildString {
            if (endsMidLine(file)) append('\n')
            for (s in samples) {
                append(s.tSec).append(',').append(s.cadence).append(',').append(s.resistance).append(',')
                    .append(s.power).append(',').append(s.heartRateBpm?.toString() ?: "").append('\n')
            }
        }
        writeSynced(file, text, append = true)
    }

    @Synchronized
    override fun clear() {
        current?.deleteRecursively()
        current = null
    }

    @Synchronized
    override fun unfinished(): List<UnfinishedRide> {
        val dirs = root.listFiles { f -> f.isDirectory && f.name.startsWith("ride-") }.orEmpty()
        return dirs.filter { it.name != current?.name }.mapNotNull { read(it) }.sortedBy { it.meta.startEpochMs }
    }

    @Synchronized
    override fun remove(id: String) {
        if (id != current?.name && id.startsWith("ride-") && '/' !in id) File(root, id).deleteRecursively()
    }

    /** `null` when the metadata is missing or unreadable: the files stay on disk rather than being guessed at. */
    private fun read(dir: File): UnfinishedRide? = runCatching {
        val fields = File(dir, "meta").readLines().mapNotNull { line ->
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
        val file = File(dir, "samples.csv")
        val seen = HashSet<Int>()
        val samples = if (!file.exists()) emptyList() else file.readText().split('\n')
            // the text after the last newline is either empty or a torn line
            .dropLast(1)
            .mapNotNull { parse(it) }
            .filter { seen.add(it.tSec) }
            .sortedBy { it.tSec }
        UnfinishedRide(dir.name, meta, samples)
    }.getOrNull()

    private fun parse(line: String): RideSample? {
        val p = line.split(',')
        if (p.size != 5) return null
        val t = p[0].toIntOrNull() ?: return null
        val c = p[1].toIntOrNull() ?: return null
        val r = p[2].toIntOrNull() ?: return null
        val w = p[3].toIntOrNull() ?: return null
        val hr = if (p[4].isEmpty()) null else (p[4].toIntOrNull() ?: return null)
        return RideSample(rideId = 0L, tSec = t, cadence = c, resistance = r, power = w, heartRateBpm = hr)
    }

    private fun endsMidLine(file: File): Boolean {
        if (file.length() == 0L) return false
        return RandomAccessFile(file, "r").use { it.seek(it.length() - 1); it.read() != '\n'.code }
    }

    private fun writeSynced(file: File, text: String, append: Boolean) {
        FileOutputStream(file, append).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    private fun writeMeta(dir: File, meta: RideCheckpointMeta) {
        val tmp = File(dir, "meta.tmp")
        writeSynced(
            tmp,
            "profileId=${meta.profileId}\nstartEpochMs=${meta.startEpochMs}\n" +
                "videoId=${meta.videoId.orEmpty()}\ngamePlan=${meta.gamePlan.orEmpty()}\n",
            append = false,
        )
        if (!tmp.renameTo(File(dir, "meta"))) throw IOException("cannot write the ride checkpoint")
    }
}

/**
 * Saves the rides earlier processes left unfinished. Called at launch.
 *
 * A checkpoint is removed only when its ride is safely in the database, or can never be: no samples, a ride with
 * the same start already saved (a crash between saving and clearing, so never duplicated), or a rider profile
 * that has been deleted. Any other failure (storage full, database busy) keeps it for the next launch.
 *
 * @return the rides saved by this call.
 */
object RideRecovery {
    private const val KCAL_PER_KJ = 0.96

    suspend fun recover(store: RideCheckpointStore, repository: RideRepository): List<Ride> {
        val saved = mutableListOf<Ride>()
        for (unfinished in runCatching { store.unfinished() }.getOrDefault(emptyList())) {
            val meta = unfinished.meta
            val samples = unfinished.samples
            try {
                if (samples.isNotEmpty() && !repository.hasRideStartingAt(meta.profileId, meta.startEpochMs)) {
                    val ride = rideFromSamples(meta, samples)
                    saved += ride.copy(id = repository.saveRide(ride, samples))
                }
                store.remove(unfinished.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SQLiteConstraintException) {
                store.remove(unfinished.id)   // the rider was deleted: this ride has nowhere to go
            } catch (e: Exception) {
                // keep it and try again next launch
            }
        }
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

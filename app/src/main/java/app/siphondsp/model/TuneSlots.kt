package app.siphondsp.model

import android.content.Context
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Two complete tunes, A and B, for comparing two ideas by ear: one tap swaps everything that
 * makes the sound (every PEQ bank and the whole BMW DSP array -- crossovers, delays, gains,
 * dynamics, tilt, convolver on/off and trim), unlike the status strip's bypass A/B, which compares
 * the tune against no tune.
 *
 * The live config is always the active slot. Switching saves the live config into the active
 * slot, then installs the other one. The first switch to an empty slot copies the current tune
 * into it, so B starts as A and is changed from there.
 *
 * What belongs to the car rather than the tune stays as it is ([LIVE_INDICES]): the master
 * volume and mute, measurement neutral, the measurement generator and the measurement mutes.
 * The convolver's IR files are shared by both slots (only its on/off and trim are per tune).
 *
 * Slots are files in no-backup storage, in the same format as a complete DSP backup.
 * Blocking file I/O: call [switchTo] and [copyActiveToOther] off the main thread.
 */
object TuneSlots {
    const val A = 0
    const val B = 1

    private const val DIRECTORY = "tune_slots"
    private const val PREFS = "tune_slots"
    private const val KEY_ACTIVE = "active"
    private val lock = Any()

    /** Fields the switch never changes: set for the car or for a measurement, not for a tune. */
    val LIVE_INDICES: IntArray = buildList {
        add(NativeBmwDspValues.INDEX_MASTER_VOLUME_DB)
        add(NativeBmwDspValues.INDEX_MASTER_MUTE)
        add(NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL)
        add(NativeBmwDspValues.INDEX_NEUTRAL_ALLOW)
        add(NativeBmwDspValues.INDEX_CHANNEL_MUTE)
        add(NativeBmwDspValues.INDEX_MEASUREMENT_MUTE)
        add(NativeBmwDspValues.INDEX_LOW_MUTE)
        add(NativeBmwDspValues.INDEX_MID_MUTE)
        // The per-output mutes the engine actually applies (the Signal Generator's band mutes).
        for (band in BandMutes.Band.entries) BandMutes.muteIndices(band).let { (l, r) -> add(l); add(r) }
        for (i in NativeBmwDspValues.INDEX_MEAS_GEN_TYPE..NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_LOW_END_HZ) add(i)
    }.toIntArray()

    fun name(slot: Int): String = if (slot == B) "B" else "A"

    fun other(slot: Int): Int = if (slot == B) A else B

    fun active(context: Context): Int =
        if (prefs(context).getInt(KEY_ACTIVE, A) == B) B else A

    /** -1 until first read from the prefs. */
    private val activeState = MutableStateFlow(-1)

    /** The playing slot as it changes, for screens: every page reads the same value. */
    fun activeFlow(context: Context): StateFlow<Int> {
        activeState.compareAndSet(-1, active(context))
        return activeState
    }

    fun hasTune(context: Context, slot: Int): Boolean = file(context, slot).isFile

    /** [tune] with [live]'s car and measurement fields ([LIVE_INDICES]) put back. */
    fun withLiveFields(tune: FloatArray, live: FloatArray): FloatArray {
        val out = tune.copyOf()
        for (i in LIVE_INDICES) if (i < out.size && i < live.size) out[i] = live[i]
        return out
    }

    sealed interface Result {
        /** Now playing [slot]. [copied]: it was empty and now holds a copy of the other tune. */
        data class Switched(val slot: Int, val copied: Boolean) : Result
        data class Copied(val from: Int, val to: Int) : Result
        data class Failed(val message: String) : Result
    }

    /** Saves the live config into the active slot and installs [target]. */
    fun switchTo(context: Context, target: Int): Result = synchronized(lock) {
        val current = active(context)
        if (target == current) return Result.Switched(current, copied = false)
        val liveValues = NativeBmwDspValues.load(context)
        val livePeq = BmwPeqState.loadPersisted(context)
        val snapshot = encode(livePeq, liveValues, name(current))
        if (!write(context, current, snapshot)) return Result.Failed("Tune ${name(current)} could not be saved")

        if (!hasTune(context, target)) {
            // An empty slot starts as a copy of the tune that's playing: nothing audible changes.
            if (!write(context, target, snapshot) || !setActive(context, target)) {
                return Result.Failed("Tune ${name(target)} could not be created")
            }
            Timber.i("Tune ${name(target)} created from ${name(current)}")
            return Result.Switched(target, copied = true)
        }

        val (peq, values) = try {
            decode(context, file(context, target).readText(StandardCharsets.UTF_8))
        } catch (error: Exception) {
            Timber.e(error, "Tune ${name(target)} unreadable")
            return Result.Failed("Tune ${name(target)} can't be read: ${error.message}")
        }
        val installed = withLiveFields(values, liveValues)
        if (!NativeBmwDspValues.save(context, installed)) {
            return Result.Failed("Tune ${name(target)} could not be installed")
        }
        if (!peq.persist(context)) {
            // Don't leave half of each tune playing: put the DSP settings back.
            NativeBmwDspValues.save(context, liveValues)
            return Result.Failed("Tune ${name(target)} PEQ could not be installed")
        }
        if (!setActive(context, target)) {
            // Otherwise the next tap would save this tune over the other slot's file.
            NativeBmwDspValues.save(context, liveValues)
            livePeq.persist(context)
            return Result.Failed("Tune ${name(target)} could not be installed")
        }
        NativeBmwDspValues.broadcast(installed)
        // Has the engine and the open screens re-read both stores (the PEQ in particular).
        AppEvents.send(AppEvent.PresetLoaded)
        Timber.i("Switched to tune ${name(target)}")
        Result.Switched(target, copied = false)
    }

    /** Overwrites the other slot with the tune that's playing, to start a new comparison from it. */
    fun copyActiveToOther(context: Context): Result = synchronized(lock) {
        val current = active(context)
        val snapshot = encode(BmwPeqState.loadPersisted(context), NativeBmwDspValues.load(context), name(current))
        val target = other(current)
        if (!write(context, current, snapshot) || !write(context, target, snapshot)) {
            return Result.Failed("Tune ${name(target)} could not be saved")
        }
        Result.Copied(current, target)
    }

    internal fun encode(peq: BmwPeqState, values: FloatArray, slotName: String): String =
        PrivatePeqBackup.encode(
            PrivatePeqBackup(
                createdAtEpochMs = System.currentTimeMillis(),
                state = BmwPeqPreset.fromState(peq, name = "Tune $slotName"),
                nativeDspValues = values.toList(),
            ),
        )

    /** A slot's PEQ and DSP values, validated and migrated to the current schema. */
    private fun decode(context: Context, text: String): Pair<BmwPeqState, FloatArray> {
        val backup = PrivatePeqBackup.decode(text)
        val peq = backup.validatedState().copy(enabled = true)
        val values = backup.nativeDspValues ?: throw IllegalArgumentException("no DSP settings in the slot")
        return peq to NativeBmwDspValues.migrateRestoredValues(context, values.toFloatArray())
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun setActive(context: Context, slot: Int): Boolean =
        prefs(context).edit().putInt(KEY_ACTIVE, slot).commit().also { if (it) activeState.value = slot }

    private fun file(context: Context, slot: Int) =
        File(File(context.noBackupFilesDir, DIRECTORY), "tune_${name(slot).lowercase()}.json")

    private fun write(context: Context, slot: Int, text: String): Boolean = runCatching {
        val target = file(context, slot)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(text.toByteArray(StandardCharsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.getOrElse {
        Timber.e(it, "Tune ${name(slot)} save failed")
        false
    }
}

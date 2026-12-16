package app.siphondsp.model

import android.content.Context
import androidx.core.content.edit
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import timber.log.Timber

object NativeBmwDspValues {
    // No longer written to -- kept so load() can migrate anyone still on the old
    // SharedPreferences blob (pre-NativeBmwDspStore) onto the new atomic file store.
    const val PREFS = "native_bmw_dsp"
    const val KEY = "values"

    // The slot layout -- every index, its default, and whether native or only Kotlin reads it --
    // is generated from app/src/main/schema/native_bmw_dsp.schema into NativeBmwDspSchema (and the
    // C++ header, native-tests/default_config.txt and docs/NATIVE_BMW_DSP_SCHEMA.md). The INDEX_*
    // constants here re-export it so call sites keep their names; change the layout in the schema.
    // Slots are append-only: saves are stored by index, and the migrate*IfNeeded() functions below
    // seed each newer block for an older save.
    const val SIZE = NativeBmwDspSchema.SIZE

    const val INDEX_ENABLED = NativeBmwDspSchema.INDEX_ENABLED
    const val INDEX_CHANNEL_MUTE = NativeBmwDspSchema.INDEX_CHANNEL_MUTE
    const val INDEX_HEADROOM = NativeBmwDspSchema.INDEX_HEADROOM
    const val INDEX_POST_GAIN_L = NativeBmwDspSchema.INDEX_POST_GAIN_L
    const val INDEX_POST_GAIN_R = NativeBmwDspSchema.INDEX_POST_GAIN_R
    // The band split -- crossovers, band PEQ, delays, polarity, band gains, all-pass, the bus
    // limiters, mono bass, subsonic, the crossover bypass and measurement mute -- moved to the
    // Clarion DTX480E. Their slots are reserved in the schema (indices never move) and nothing
    // reads them; an old save's values there are simply ignored.

    // The final L/R swap (315): 1 (default) swaps the two outputs, for the car's reversed aux
    // harness; 0 plays them straight, e.g. USB into the DTX480E, which bypasses that harness.
    const val INDEX_OUTPUT_SWAP = NativeBmwDspSchema.INDEX_OUTPUT_SWAP
    const val INDEX_TILT_ENABLED = NativeBmwDspSchema.INDEX_TILT_ENABLED
    const val INDEX_TILT_AMOUNT = NativeBmwDspSchema.INDEX_TILT_AMOUNT
    // The tilt runs two low shelves and two high shelves at the pivot, each at 0.75 x the stored
    // amount (Tilt::rebuild), so each end of the response moves 1.5 x the stored amount: a saved
    // 3 dB is +4.5 dB of bass and -4.5 dB of treble. The stored value keeps that meaning (every
    // saved tune sounds the same); the UI shows and edits the real end gain.
    const val TILT_END_GAIN_PER_AMOUNT = 1.5f
    const val INDEX_TILT_FREQ = NativeBmwDspSchema.INDEX_TILT_FREQ

    // ---------------------------------------------------------------------------------------
    // Multiband compressor (MBC) -- indices 144..181, on the full-range stereo bus after the
    // Pre EQ. Four bands split by three Linkwitz-Riley 24 dB/oct crossovers and reconstructed
    // flat via all-pass compensation on the already-split lower bands. Ships DISABLED.
    const val INDEX_MBC_ENABLED = NativeBmwDspSchema.INDEX_MBC_ENABLED
    const val INDEX_MBC_MIX = NativeBmwDspSchema.INDEX_MBC_MIX // dry/wet blend, percent 0..100 (100 = fully processed)
    const val INDEX_MBC_XO_0 = NativeBmwDspSchema.INDEX_MBC_XO_0 // band 0 | band 1 split, Hz
    const val INDEX_MBC_XO_1 = NativeBmwDspSchema.INDEX_MBC_XO_1 // band 1 | band 2 split, Hz
    const val INDEX_MBC_XO_2 = NativeBmwDspSchema.INDEX_MBC_XO_2 // band 2 | band 3 split, Hz

    const val INDEX_MBC_BANDS = NativeBmwDspSchema.INDEX_MBC_BANDS
    const val MBC_BAND_COUNT = 4
    const val MBC_BAND_WIDTH = 8
    const val MBC_FIELD_ENABLED = 0
    const val MBC_FIELD_THRESHOLD = 1
    const val MBC_FIELD_RATIO = 2
    const val MBC_FIELD_KNEE = 3
    const val MBC_FIELD_ATTACK = 4
    const val MBC_FIELD_RELEASE = 5
    const val MBC_FIELD_MAKEUP = 6
    const val MBC_FIELD_STEREO_LINK = 7 // 1 = detector on max(|L|,|R|), one gain cell drives both

    fun mbcBandIndex(band: Int, field: Int): Int {
        require(band in 0 until MBC_BAND_COUNT) { "Invalid MBC band $band" }
        require(field in 0 until MBC_BAND_WIDTH) { "Invalid MBC band field $field" }
        return INDEX_MBC_BANDS + band * MBC_BAND_WIDTH + field
    }

    // One-time marker: 1 once an existing saved config has had the MBC block (144..181) seeded to its shipped-disabled defaults. Lets the block ship without a schema
    // *version* bump and guarantees the feature stays off for existing users even if a later
    // build flips a default on. Kotlin-only -- native never reads index 181.
    const val INDEX_MBC_MIGRATED = NativeBmwDspSchema.INDEX_MBC_MIGRATED

    // Master brick-wall limiter on the summed output (indices 189..191). Was a fixed -1 dBFS
    // ceiling with no controls; now enable + threshold. enable == 0 is a TRUE bypass -- nothing
    // constrains the output. Native reads 189/190; 191 is the one-time seed marker.
    const val INDEX_MASTER_LIMITER_ENABLED = NativeBmwDspSchema.INDEX_MASTER_LIMITER_ENABLED
    const val INDEX_MASTER_LIMITER_THRESHOLD = NativeBmwDspSchema.INDEX_MASTER_LIMITER_THRESHOLD
    const val INDEX_MASTER_LIMITER_MIGRATED = NativeBmwDspSchema.INDEX_MASTER_LIMITER_MIGRATED
    const val DEFAULT_MASTER_LIMITER_THRESHOLD_DB = -1f

    // Measurement signal generator (192..199). type: 0 off, 1 log sweep, 2 pink periodic noise.
    // Nonzero replaces the real DSP input entirely, ahead of every stage -- see
    // NativeBmwDspProcessor::processChunk(). Native reads all eight; no migration marker.
    const val INDEX_MEAS_GEN_TYPE = NativeBmwDspSchema.INDEX_MEAS_GEN_TYPE
    const val INDEX_MEAS_GEN_SWEEP_START_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_SWEEP_START_HZ
    const val INDEX_MEAS_GEN_SWEEP_END_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_SWEEP_END_HZ
    const val INDEX_MEAS_GEN_SWEEP_DURATION_S = NativeBmwDspSchema.INDEX_MEAS_GEN_SWEEP_DURATION_S
    const val INDEX_MEAS_GEN_SWEEP_LEVEL_DB = NativeBmwDspSchema.INDEX_MEAS_GEN_SWEEP_LEVEL_DB
    const val INDEX_MEAS_GEN_PINK_PERIOD_S = NativeBmwDspSchema.INDEX_MEAS_GEN_PINK_PERIOD_S
    const val INDEX_MEAS_GEN_PINK_LEVEL_DB = NativeBmwDspSchema.INDEX_MEAS_GEN_PINK_LEVEL_DB
    // Only meaningful while INDEX_MEAS_GEN_TYPE == 1 (sweep): wraps it in REW's Acoustic Timing
    // Reference cycle (Mid sweep, Low sweep, Mid sweep, bracketed by timing chirps) instead of
    // the bare continuously-looping single sweep -- see
    // NativeBmwMeasurementGenerator::configureTimingRef()/nextTimingRefSample().
    const val INDEX_MEAS_GEN_TIMING_REF_ENABLED = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_ENABLED
    // 0 = combined (chirp+sweep share both channels), 1 = split (chirp-only left / sweep-only
    // right). Only meaningful while INDEX_MEAS_GEN_TIMING_REF_ENABLED is set.
    const val INDEX_MEAS_GEN_TIMING_REF_SPLIT_CHANNELS = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_SPLIT_CHANNELS
    const val INDEX_MEAS_GEN_TIMING_REF_MID_START_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_MID_START_HZ
    const val INDEX_MEAS_GEN_TIMING_REF_MID_END_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_MID_END_HZ
    const val INDEX_MEAS_GEN_TIMING_REF_LOW_START_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_LOW_START_HZ
    const val INDEX_MEAS_GEN_TIMING_REF_LOW_END_HZ = NativeBmwDspSchema.INDEX_MEAS_GEN_TIMING_REF_LOW_END_HZ

    // Master volume: the DSP as the car's volume, applied last (after the limiter). -80..0 dB.
    const val INDEX_MASTER_VOLUME_DB = NativeBmwDspSchema.INDEX_MASTER_VOLUME_DB
    const val INDEX_MASTER_MUTE = NativeBmwDspSchema.INDEX_MASTER_MUTE
    const val MASTER_VOLUME_MIN_DB = -80f
    const val MASTER_VOLUME_MAX_DB = 0f

    // Deep bass: a bass bell that follows the master volume (none at full volume), see deepBassCurve().
    const val INDEX_DEEP_BASS_ENABLED = NativeBmwDspSchema.INDEX_DEEP_BASS_ENABLED
    const val INDEX_DEEP_BASS_STRENGTH = NativeBmwDspSchema.INDEX_DEEP_BASS_STRENGTH // percent, 0..100
    const val INDEX_DEEP_BASS_MAX_DB = NativeBmwDspSchema.INDEX_DEEP_BASS_MAX_DB // boost cap, dB
    // Automatic headroom on (1) or manual (0). Kotlin-only -- native never reads this index; the
    // manual value stays in INDEX_HEADROOM either way, so switching back to manual restores it.
    const val INDEX_HEADROOM_AUTO = NativeBmwDspSchema.INDEX_HEADROOM_AUTO
    // Headroom's range, here and in native configure().
    const val HEADROOM_MIN_DB = -30f
    const val HEADROOM_MAX_DB = 0f
    // Convolver (stereo FIR), after the output gains and ahead of the master limiter: on/off (off is a crossfaded bypass) and the IR gain trim, dB
    // (native clamps to CONVOLVER_MIN_GAIN_DB..CONVOLVER_MAX_GAIN_DB). The IR itself is a WAV in
    // app storage, see ConvolverIrStore -- not part of this array.
    const val INDEX_CONVOLVER_ENABLED = NativeBmwDspSchema.INDEX_CONVOLVER_ENABLED
    const val INDEX_CONVOLVER_GAIN = NativeBmwDspSchema.INDEX_CONVOLVER_GAIN

    // Measurement neutral (310) and the stages kept running under it (311, a [DspStage] bitmask):
    // native bypasses every other stage in the neutral set; the saved settings are untouched, so
    // switching neutral off restores the chain exactly. See [MeasurementNeutral].
    const val INDEX_MEASUREMENT_NEUTRAL = NativeBmwDspSchema.INDEX_MEASUREMENT_NEUTRAL
    const val INDEX_NEUTRAL_ALLOW = NativeBmwDspSchema.INDEX_NEUTRAL_ALLOW
    const val CONVOLVER_MIN_GAIN_DB = -30f
    const val CONVOLVER_MAX_GAIN_DB = 12f
    // Mirrors native DeepBass (NativeBmwTone.h) -- the response graph and the Deep bass page
    // draw the same bell.
    const val DEEP_BASS_FULL_VOLUME_HZ = 50.0
    const val DEEP_BASS_QUIET_HZ = 32.0
    const val DEEP_BASS_GLIDE_CUT_DB = 40.0
    const val DEEP_BASS_PER_DB = 0.3
    const val DEEP_BASS_Q = 0.8
    const val DEEP_BASS_MIN_MAX_DB = 3f
    const val DEEP_BASS_MAX_MAX_DB = 15f

    /** Deep bass's bell at this master volume: centre Hz and gain dB (0 dB when off). */
    data class DeepBassCurve(val centreHz: Double, val gainDb: Double)

    /**
     * The bell native DeepBass::curve() builds: +[DEEP_BASS_PER_DB] dB per dB of volume cut, capped
     * at Max boost and scaled by Strength, centred from [DEEP_BASS_FULL_VOLUME_HZ] at full volume
     * down to [DEEP_BASS_QUIET_HZ] at a [DEEP_BASS_GLIDE_CUT_DB] cut. [volumeDb] overrides the
     * stored master volume (the page draws the quietest curve too); off, the gain is 0.
     */
    fun deepBassCurve(values: FloatArray, volumeDb: Double? = null): DeepBassCurve {
        val cut = (-(volumeDb ?: values[INDEX_MASTER_VOLUME_DB].toDouble())).coerceAtLeast(0.0)
        val glide = minOf(cut, DEEP_BASS_GLIDE_CUT_DB) / DEEP_BASS_GLIDE_CUT_DB
        val centre = DEEP_BASS_FULL_VOLUME_HZ * Math.pow(DEEP_BASS_QUIET_HZ / DEEP_BASS_FULL_VOLUME_HZ, glide)
        if (values[INDEX_DEEP_BASS_ENABLED] < .5f) return DeepBassCurve(centre, 0.0)
        val strength = (values[INDEX_DEEP_BASS_STRENGTH].toDouble() / 100.0).coerceIn(0.0, 1.0)
        val cap = values.getOrElse(INDEX_DEEP_BASS_MAX_DB) { 12f }
            .coerceIn(DEEP_BASS_MIN_MAX_DB, DEEP_BASS_MAX_MAX_DB).toDouble()
        return DeepBassCurve(centre, minOf(cap, DEEP_BASS_PER_DB * cut) * strength)
    }
    // Virtual-source stage (266..286): the virtual centre, extracted from L/R and fed back into
    // each side with its own level/delay/polarity/all-pass. Ships
    // DISABLED. See docs/NATIVE_BMW_VIRTUAL_CHANNELS.md.
    const val INDEX_VIRTUAL_ENABLED = NativeBmwDspSchema.INDEX_VIRTUAL_ENABLED
    const val INDEX_VIRTUAL_DETECT_HPF = NativeBmwDspSchema.INDEX_VIRTUAL_DETECT_HPF
    const val INDEX_VIRTUAL_DETECT_LPF = NativeBmwDspSchema.INDEX_VIRTUAL_DETECT_LPF
    const val INDEX_VIRTUAL_ATTACK = NativeBmwDspSchema.INDEX_VIRTUAL_ATTACK
    const val INDEX_VIRTUAL_RELEASE = NativeBmwDspSchema.INDEX_VIRTUAL_RELEASE
    const val INDEX_VIRTUAL_CENTRE_LEVEL = NativeBmwDspSchema.INDEX_VIRTUAL_CENTRE_LEVEL
    const val INDEX_VIRTUAL_SIDE_LEVEL = NativeBmwDspSchema.INDEX_VIRTUAL_SIDE_LEVEL
    // Centre feed into each internal side, Left (273..279) then Right (280..286).
    const val INDEX_VIRTUAL_FEED = NativeBmwDspSchema.INDEX_VIRTUAL_FEED
    const val VIRTUAL_FEED_WIDTH = 7
    /** The centre feeds' delay range, ms: native kStageDelayMaxMs (the feed's delay line). */
    const val STAGE_DELAY_MAX_MS = 10f
    const val VIRTUAL_FEED_GAIN = 0
    const val VIRTUAL_FEED_DELAY = 1
    const val VIRTUAL_FEED_POLARITY = 2
    const val VIRTUAL_FEED_AP_ENABLED = 3
    const val VIRTUAL_FEED_AP_FREQ = 4
    const val VIRTUAL_FEED_AP_Q = 5
    const val VIRTUAL_FEED_AP_ORDER = 6
    const val VIRTUAL_SIDE_LEFT = 0
    const val VIRTUAL_SIDE_RIGHT = 1
    // One-time marker: 1 once an existing saved config has had the virtual stage seeded off.
    // Kotlin-only -- native never reads this index. See migrateVirtualIfNeeded.
    const val INDEX_VIRTUAL_MIGRATED = NativeBmwDspSchema.INDEX_VIRTUAL_MIGRATED

    /** The flat index of [field] (a VIRTUAL_FEED_* constant) of the centre feed into [side]. */
    fun virtualFeedIndex(side: Int, field: Int): Int {
        require(side == VIRTUAL_SIDE_LEFT || side == VIRTUAL_SIDE_RIGHT) { "Invalid virtual feed side $side" }
        require(field in 0 until VIRTUAL_FEED_WIDTH) { "Invalid virtual feed field $field" }
        return INDEX_VIRTUAL_FEED + side * VIRTUAL_FEED_WIDTH + field
    }

    val DEFAULTS = NativeBmwDspSchema.DEFAULTS

    init {
        check(DEFAULTS.size == SIZE) { "BMW DSP defaults size=${DEFAULTS.size}, expected=$SIZE" }
    }

    fun load(context: Context): FloatArray = synchronized(storeLock) {
        val store = store(context)
        val stored = store.load()
        val values = stored ?: migrateLegacy(context, store) ?: DEFAULTS.copyOf()
        // App-level power owns the master enable. Force the native path enabled so a stale
        // historical value cannot strand the user in silence with no corresponding control.
        values[INDEX_ENABLED] = 1f
        val before = values.copyOf()
        // Every migration is marker-gated, so on an already-migrated config this pass changes
        // nothing and writes nothing. It still runs on every load rather than being cached per
        // process: the file can be replaced underneath (a whole-app backup restore, a raw save of
        // DEFAULTS), and that copy must be migrated before anything uses it.
        runMigrations(values)
        // One checked save for the whole pass, rather than one per migration. Under storeLock with
        // the read above, so a save() from another thread can't land in between and be overwritten
        // by this (older) migrated snapshot.
        if (!values.contentEquals(before)) {
            val saved = store.save(values)
            Timber.i("BMW DSP migrated stored config success=$saved")
        }
        values
    }

    // Serialises load()'s read -> migrate -> save against save(). Always taken before the store's
    // own write lock.
    private val storeLock = Any()

    /** Every one-time migration, in order. Each is gated by its own marker slot. */
    private fun runMigrations(values: FloatArray) {
        migrateMbcIfNeeded(values)
        migrateMasterLimiterIfNeeded(values)
        migrateVirtualIfNeeded(values)
    }

    /**
     * Seed the virtual-source stage off (indices 266..287, added in the 266 -> 288 growth) on
     * configs saved before it existed, so nobody's sound changes until they turn the virtual
     * centre on. The index-keyed [NativeBmwDspStore] already backfills a missing index from
     * [DEFAULTS] -- which ships it disabled -- so this mostly claims the marker at index 287,
     * mirroring [migrateMbcIfNeeded]. Runs once; the marker then stops it so a deliberate later
     * enable is respected.
     */
    private fun migrateVirtualIfNeeded(values: FloatArray) {
        if (values[INDEX_VIRTUAL_MIGRATED] == 1f) return
        values[INDEX_VIRTUAL_ENABLED] = 0f
        values[INDEX_VIRTUAL_MIGRATED] = 1f
        Timber.i("BMW DSP seeded virtual stage off")
    }

    /**
     * Seed the master-limiter enable + threshold (indices 189/190, reclaimed from the reserved
     * run) on configs saved before the control existed. Their slot 189 holds a leftover 0, which
     * reads as "limiter bypassed" -- silently removing the -1 dBFS safety ceiling every one of
     * those users has always had. Runs once; the 191 marker then stops it so a deliberate off is
     * respected.
     */
    private fun migrateMasterLimiterIfNeeded(values: FloatArray) {
        if (values[INDEX_MASTER_LIMITER_MIGRATED] == 1f) return
        values[INDEX_MASTER_LIMITER_ENABLED] = 1f
        values[INDEX_MASTER_LIMITER_THRESHOLD] = DEFAULT_MASTER_LIMITER_THRESHOLD_DB
        values[INDEX_MASTER_LIMITER_MIGRATED] = 1f
        Timber.i("BMW DSP seeded master limiter enable/threshold default")
    }

    /** Persists [values]. */
    fun save(context: Context, values: FloatArray): Boolean {
        require(values.size == SIZE) { "Expected $SIZE BMW DSP values, got ${values.size}" }
        return synchronized(storeLock) { store(context).save(values) }
    }

    /** Oldest [nativeDspValues] array length a [PrivatePeqBackup] restore will still accept. */
    const val MIN_RESTORABLE_SIZE = 139

    /**
     * Pad a position-encoded config array from an older/shorter schema up to [SIZE], filling the
     * new trailing indices from [DEFAULTS]. A no-op when [values] is already [SIZE] long. Used by
     * the private-backup restore path; the array is dense and position-encoded, so a straight
     * tail copy from [DEFAULTS] is the correct fill.
     */
    fun padToCurrentSize(values: FloatArray): FloatArray {
        if (values.size >= SIZE) return values
        return DEFAULTS.copyOf().also { padded -> values.copyInto(padded, endIndex = values.size) }
    }

    /**
     * [padToCurrentSize] plus every load()-time reclaimed-slot migration, run in the same order
     * [load] itself uses. Restoring an old backup does not go through [load] -- the array comes
     * from the backup file, not disk -- so without this, a backup that predates a block would
     * skip that block's one-time seeding. Use this instead of calling [padToCurrentSize] alone
     * on any array that did not come from [load] (backup restore, imported config, etc.); still
     * call [save] afterward to persist the final result, same as any other array this returns.
     */
    @Suppress("UNUSED_PARAMETER") // Keep the existing import/restore call contract.
    fun migrateRestoredValues(context: Context, values: FloatArray): FloatArray {
        val padded = padToCurrentSize(values).copyOf()
        // Preparing a backup must not persist intermediate migrations (none of them saves). The
        // restore caller performs one checked save after preparation succeeds.
        padded[INDEX_ENABLED] = 1f
        runMigrations(padded)
        return padded
    }

    private fun store(context: Context) = NativeBmwDspStore(context.noBackupFilesDir)

    /**
     * Seed the multiband-compressor block (indices 144..191, added in the 144 -> 192 growth) on
     * configs saved before it existed. The index-keyed [NativeBmwDspStore] already backfills
     * missing indices from [DEFAULTS] on load, so this mostly just claims the marker at index
     * 181 -- but it also (re)seeds everything from there on from [DEFAULTS] and force-clears the
     * MBC enable, so the feature stays OFF for existing users even if a future build ships it
     * enabled by default. Runs once, then the marker stops it.
     */
    private fun migrateMbcIfNeeded(values: FloatArray) {
        if (values[INDEX_MBC_MIGRATED] == 1f) return
        DEFAULTS.copyInto(values, INDEX_MBC_ENABLED, INDEX_MBC_ENABLED, SIZE)
        values[INDEX_MBC_ENABLED] = 0f
        values[INDEX_MBC_MIGRATED] = 1f
        Timber.i("BMW DSP seeded multiband compressor disabled")
    }

    /** One-time pickup of the pre-[NativeBmwDspStore] SharedPreferences blob. */
    private fun migrateLegacy(context: Context, store: NativeBmwDspStore): FloatArray? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY, null) ?: return null
        val parsed = saved.split(',').mapNotNull(String::toFloatOrNull).toFloatArray()
        val values = DEFAULTS.copyOf()
        parsed.copyInto(values, endIndex = minOf(parsed.size, values.size))
        val migrated = store.save(values)
        Timber.i("BMW DSP migrated legacy SharedPreferences blob size=${parsed.size} success=$migrated")
        if (migrated) prefs.edit { remove(KEY) }
        return values
    }

    /** Tells the engine and every screen; [origin], when given, lets the sender recognise its own echo. */
    fun broadcast(values: FloatArray, origin: String? = null) {
        AppEvents.send(AppEvent.NativeBmwDspUpdated(values, origin))
    }
}

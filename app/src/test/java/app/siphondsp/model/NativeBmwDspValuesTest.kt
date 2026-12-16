package app.siphondsp.model

import android.content.Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock

class NativeBmwDspValuesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val prefsByName = mutableMapOf<String, FakeSharedPreferences>()
    private lateinit var context: Context

    @Before
    fun setUp() {
        prefsByName.clear()
        val noBackupDir = temporaryFolder.newFolder("no-backup")
        context = mock {
            on { getSharedPreferences(any(), any()) } doAnswer { invocation ->
                val name = invocation.getArgument<String>(0)
                prefsByName.getOrPut(name) { FakeSharedPreferences() }
            }
            on { noBackupFilesDir } doAnswer { noBackupDir }
        }
    }

    /** DEFAULTS after load()'s three marker-gated migrations, in load()'s order. */
    private fun migratedDefaults() = NativeBmwDspValues.DEFAULTS.copyOf().also { values ->
        values[NativeBmwDspValues.INDEX_ENABLED] = 1f
        values[NativeBmwDspValues.INDEX_MBC_ENABLED] = 0f
        values[NativeBmwDspValues.INDEX_MBC_MIGRATED] = 1f
        values[NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED] = 1f
        values[NativeBmwDspValues.INDEX_MASTER_LIMITER_THRESHOLD] = NativeBmwDspValues.DEFAULT_MASTER_LIMITER_THRESHOLD_DB
        values[NativeBmwDspValues.INDEX_MASTER_LIMITER_MIGRATED] = 1f
        values[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED] = 0f
        values[NativeBmwDspValues.INDEX_VIRTUAL_MIGRATED] = 1f
    }

    @Test
    fun loadMigratesLegacySharedPreferencesBlobByPosition() {
        val prefs = context.getSharedPreferences(NativeBmwDspValues.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(NativeBmwDspValues.KEY, "1,2,3,1").apply()

        val loaded = NativeBmwDspValues.load(context)

        val expected = migratedDefaults().also { it[1] = 2f; it[2] = 3f; it[3] = 1f }
        assertArrayEquals(expected, loaded, 0f)
        assertArrayEquals(expected, NativeBmwDspValues.load(context), 0f)
    }

    @Test
    fun saveLoadRoundTripsCurrentSchema() {
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_TILT_FREQ] = 777f
            it[NativeBmwDspValues.INDEX_HEADROOM] = -3.5f
            it[NativeBmwDspValues.INDEX_OUTPUT_SWAP] = 0f
        }

        NativeBmwDspValues.save(context, values)

        assertArrayEquals(values, NativeBmwDspValues.load(context), 0f)
    }

    @Test
    fun loadFallsBackToMigratedDefaultsWhenNothingSaved() {
        val loaded = NativeBmwDspValues.load(context)
        assertArrayEquals(migratedDefaults(), loaded, 0f)
    }

    @Test
    fun loadSavesAStaleConfigOnceAndThenLeavesTheFileAlone() {
        // An old save: every migration still has to run. The pass ends in one save, and a second
        // load finds nothing left to migrate and leaves the file alone.
        val stale = NativeBmwDspValues.DEFAULTS.copyOf()
        NativeBmwDspStore(context.noBackupFilesDir).save(stale)
        val primary = NativeBmwDspStore(context.noBackupFilesDir).primaryPath()

        val first = NativeBmwDspValues.load(context)
        assertArrayEquals(migratedDefaults(), first, 0f)
        val afterFirst = primary.readText()
        primary.setLastModified(0L)

        val second = NativeBmwDspValues.load(context)
        assertArrayEquals(first, second, 0f)
        assertEquals(afterFirst, primary.readText())
        assertEquals(0L, primary.lastModified())
    }

    @Test
    fun aStoreReplacedUnderneathIsMigratedAgain() {
        // e.g. a whole-app backup restore swapping the file in place after settings were loaded.
        NativeBmwDspValues.load(context)
        NativeBmwDspStore(context.noBackupFilesDir).save(NativeBmwDspValues.DEFAULTS.copyOf())
        assertArrayEquals(migratedDefaults(), NativeBmwDspValues.load(context), 0f)
    }

    @Test
    fun loadSeedsMasterLimiterOnConfigsSavedBeforeTheControlExisted() {
        // Pre-control config: slots 189/190 hold leftover 0s, marker 191 unset. Leftover 0 at
        // 189 would read as "limiter bypassed" -- must be seeded back on.
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED] = 0f
            it[NativeBmwDspValues.INDEX_MASTER_LIMITER_THRESHOLD] = 0f
            it[NativeBmwDspValues.INDEX_MASTER_LIMITER_MIGRATED] = 0f
        }
        NativeBmwDspValues.save(context, values)

        val loaded = NativeBmwDspValues.load(context)

        assertEquals(1f, loaded[NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED], 0f)
        assertEquals(
            NativeBmwDspValues.DEFAULT_MASTER_LIMITER_THRESHOLD_DB,
            loaded[NativeBmwDspValues.INDEX_MASTER_LIMITER_THRESHOLD],
            0f,
        )
        assertEquals(1f, loaded[NativeBmwDspValues.INDEX_MASTER_LIMITER_MIGRATED], 0f)
    }

    @Test
    fun loadLeavesADeliberatelyBypassedMasterLimiterAloneOnceMigrated() {
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED] = 0f
            it[NativeBmwDspValues.INDEX_MASTER_LIMITER_MIGRATED] = 1f
        }
        NativeBmwDspValues.save(context, values)

        val loaded = NativeBmwDspValues.load(context)

        assertEquals(0f, loaded[NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED], 0f)
    }

    @Test
    fun migrateRestoredValuesSeedsVirtualStageOffLikeLoadDoes() {
        // A pre-virtual-stage backup-shaped array (266 values, predates the 266 -> 288 growth).
        val legacy = FloatArray(266) { index -> NativeBmwDspValues.DEFAULTS[index] }

        val restored = NativeBmwDspValues.migrateRestoredValues(context, legacy)

        assertEquals(NativeBmwDspValues.SIZE, restored.size)
        assertEquals(0f, restored[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED], 0f)
        assertEquals(0f, restored[NativeBmwDspValues.INDEX_VIRTUAL_CENTRE_LEVEL], 0f)
        assertEquals(
            0f,
            restored[NativeBmwDspValues.virtualFeedIndex(NativeBmwDspValues.VIRTUAL_SIDE_RIGHT, NativeBmwDspValues.VIRTUAL_FEED_DELAY)],
            0f,
        )
        assertEquals(1f, restored[NativeBmwDspValues.INDEX_VIRTUAL_MIGRATED], 0f)
    }

    @Test
    fun loadForceDisablesVirtualStageOnceThenRespectsALaterEnable() {
        val unmigrated = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_VIRTUAL_MIGRATED] = 0f
        }
        NativeBmwDspValues.save(context, unmigrated)

        val first = NativeBmwDspValues.load(context)
        assertEquals(0f, first[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED], 0f)
        assertEquals(1f, first[NativeBmwDspValues.INDEX_VIRTUAL_MIGRATED], 0f)

        NativeBmwDspValues.save(context, first.also { it[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED] = 1f })
        val second = NativeBmwDspValues.load(context)
        assertEquals(1f, second[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED], 0f)
    }

    @Test
    fun virtualFeedIndexLaysOutLeftThenRight() {
        assertEquals(273, NativeBmwDspValues.virtualFeedIndex(NativeBmwDspValues.VIRTUAL_SIDE_LEFT, NativeBmwDspValues.VIRTUAL_FEED_GAIN))
        assertEquals(279, NativeBmwDspValues.virtualFeedIndex(NativeBmwDspValues.VIRTUAL_SIDE_LEFT, NativeBmwDspValues.VIRTUAL_FEED_AP_ORDER))
        assertEquals(280, NativeBmwDspValues.virtualFeedIndex(NativeBmwDspValues.VIRTUAL_SIDE_RIGHT, NativeBmwDspValues.VIRTUAL_FEED_GAIN))
        assertEquals(286, NativeBmwDspValues.virtualFeedIndex(NativeBmwDspValues.VIRTUAL_SIDE_RIGHT, NativeBmwDspValues.VIRTUAL_FEED_AP_ORDER))
    }

    @Test
    fun loadSeedsMbcBlockDisabledOnConfigsSavedBeforeItExisted() {
        // A pre-MBC config: the block sits at leftover values and the marker is unset. Even if
        // a stray "enabled" made it into the array, load() must bring the feature back OFF and
        // claim the marker.
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_MBC_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_MBC_MIGRATED] = 0f
        }
        NativeBmwDspValues.save(context, values)

        val loaded = NativeBmwDspValues.load(context)

        assertEquals(0f, loaded[NativeBmwDspValues.INDEX_MBC_ENABLED], 0f)
        assertEquals(1f, loaded[NativeBmwDspValues.INDEX_MBC_MIGRATED], 0f)
        // Crossover splits + band layout come back at their shipped defaults.
        assertEquals(80f, loaded[NativeBmwDspValues.INDEX_MBC_XO_0], 0f)
        assertEquals(500f, loaded[NativeBmwDspValues.INDEX_MBC_XO_1], 0f)
        assertEquals(4000f, loaded[NativeBmwDspValues.INDEX_MBC_XO_2], 0f)
        assertEquals(
            1f,
            loaded[NativeBmwDspValues.mbcBandIndex(0, NativeBmwDspValues.MBC_FIELD_STEREO_LINK)],
            0f,
        )
    }

    @Test
    fun loadLeavesMbcSettingsAloneOnceMigrated() {
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_MBC_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_MBC_MIX] = 60f
            it[NativeBmwDspValues.mbcBandIndex(2, NativeBmwDspValues.MBC_FIELD_THRESHOLD)] = -14f
            it[NativeBmwDspValues.INDEX_MBC_MIGRATED] = 1f
        }
        NativeBmwDspValues.save(context, values)

        val loaded = NativeBmwDspValues.load(context)

        assertEquals(1f, loaded[NativeBmwDspValues.INDEX_MBC_ENABLED], 0f)
        assertEquals(60f, loaded[NativeBmwDspValues.INDEX_MBC_MIX], 0f)
        assertEquals(
            -14f,
            loaded[NativeBmwDspValues.mbcBandIndex(2, NativeBmwDspValues.MBC_FIELD_THRESHOLD)],
            0f,
        )
    }

    @Test
    fun saveLoadRoundTripsWithMbcAndLimiterValuesSet() {
        val values = migratedDefaults().also {
            it[NativeBmwDspValues.INDEX_MBC_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_MBC_XO_1] = 550f
            it[NativeBmwDspValues.mbcBandIndex(1, NativeBmwDspValues.MBC_FIELD_RATIO)] = 3.5f
            it[NativeBmwDspValues.mbcBandIndex(3, NativeBmwDspValues.MBC_FIELD_STEREO_LINK)] = 0f
        }

        NativeBmwDspValues.save(context, values)

        assertArrayEquals(values, NativeBmwDspValues.load(context), 0f)
    }

    @Test
    fun saveReturnsFalseWhenThePrimaryCannotBeWritten() {
        val previous = NativeBmwDspValues.load(context)
        assertTrue(File(context.noBackupFilesDir, NativeBmwDspStore.FILE_NAME + ".tmp").mkdir())
        val next = previous.copyOf().also { it[NativeBmwDspValues.INDEX_HEADROOM] = -9f }

        assertFalse(NativeBmwDspValues.save(context, next))
        assertArrayEquals(previous, NativeBmwDspValues.load(context), 0f)
    }

    @Test
    fun preparingAnOldBackupDoesNotWriteAnyIntermediateState() {
        val previous = NativeBmwDspValues.load(context)
        val before = File(context.noBackupFilesDir, NativeBmwDspStore.FILE_NAME).readBytes()
        val recoveryBefore = File(context.noBackupFilesDir, NativeBmwDspStore.RECOVERY_FILE_NAME).readBytes()
        val oldBackup = NativeBmwDspValues.DEFAULTS.copyOf(192).also { it[5] = -9f }

        val prepared = NativeBmwDspValues.migrateRestoredValues(context, oldBackup)

        assertEquals(-9f, prepared[5], 0f)
        assertArrayEquals(previous, NativeBmwDspValues.load(context), 0f)
        assertTrue(before.contentEquals(File(context.noBackupFilesDir, NativeBmwDspStore.FILE_NAME).readBytes()))
        assertTrue(recoveryBefore.contentEquals(File(context.noBackupFilesDir, NativeBmwDspStore.RECOVERY_FILE_NAME).readBytes()))
    }

    @Test
    fun padToCurrentSizeFillsNewTrailingIndicesFromDefaults() {
        val legacy = FloatArray(144) { index -> NativeBmwDspValues.DEFAULTS[index] }
        legacy[NativeBmwDspValues.INDEX_HEADROOM] = -4.5f
        legacy[NativeBmwDspValues.INDEX_TILT_FREQ] = 777f

        val padded = NativeBmwDspValues.padToCurrentSize(legacy)

        assertEquals(NativeBmwDspValues.SIZE, padded.size)
        assertEquals(-4.5f, padded[NativeBmwDspValues.INDEX_HEADROOM], 0f)
        assertEquals(777f, padded[NativeBmwDspValues.INDEX_TILT_FREQ], 0f)
        assertEquals(0f, padded[NativeBmwDspValues.INDEX_MBC_ENABLED], 0f)
        assertEquals(80f, padded[NativeBmwDspValues.INDEX_MBC_XO_0], 0f)
        assertEquals(100f, padded[NativeBmwDspValues.INDEX_MBC_MIX], 0f)
    }

    @Test
    fun convolverShipsOffAtUnityGain() {
        // A save from before the 307 -> 309 growth loads these defaults: the chain sounds as before.
        assertTrue(NativeBmwDspValues.SIZE > NativeBmwDspValues.INDEX_CONVOLVER_GAIN)
        assertEquals(0f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_CONVOLVER_ENABLED], 0f)
        assertEquals(0f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_CONVOLVER_GAIN], 0f)
    }

    @Test
    fun deepBassShipsOffWithA12DbCap() {
        // A save from before the 312 -> 313 growth loads the 12 dB cap the old loudness used.
        assertTrue(NativeBmwDspValues.SIZE > NativeBmwDspValues.INDEX_DEEP_BASS_MAX_DB)
        assertEquals(0f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_DEEP_BASS_ENABLED], 0f)
        assertEquals(100f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_DEEP_BASS_STRENGTH], 0f)
        assertEquals(12f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_DEEP_BASS_MAX_DB], 0f)
    }

    @Test
    fun deepBassCurveMatchesNative() {
        val values = NativeBmwDspValues.DEFAULTS.copyOf()
        values[NativeBmwDspValues.INDEX_DEEP_BASS_ENABLED] = 1f
        // Full volume: nothing, centred at 50 Hz.
        var c = NativeBmwDspValues.deepBassCurve(values, volumeDb = 0.0)
        assertEquals(50.0, c.centreHz, 1e-9)
        assertEquals(0.0, c.gainDb, 0.0)
        // -20 dB: +6 dB at 50 * (32/50)^0.5 = 40 Hz.
        c = NativeBmwDspValues.deepBassCurve(values, volumeDb = -20.0)
        assertEquals(40.0, c.centreHz, 1e-9)
        assertEquals(6.0, c.gainDb, 1e-9)
        // -60 dB: capped at Max boost, centre held at 32 Hz.
        values[NativeBmwDspValues.INDEX_DEEP_BASS_MAX_DB] = 9f
        c = NativeBmwDspValues.deepBassCurve(values, volumeDb = -60.0)
        assertEquals(32.0, c.centreHz, 1e-9)
        assertEquals(9.0, c.gainDb, 1e-9)
        // Strength scales the gain.
        values[NativeBmwDspValues.INDEX_DEEP_BASS_STRENGTH] = 50f
        assertEquals(4.5, NativeBmwDspValues.deepBassCurve(values, volumeDb = -60.0).gainDb, 1e-9)
        // Off: no gain.
        values[NativeBmwDspValues.INDEX_DEEP_BASS_ENABLED] = 0f
        assertEquals(0.0, NativeBmwDspValues.deepBassCurve(values, volumeDb = -60.0).gainDb, 0.0)
    }

    @Test
    fun measurementNeutralShipsOffAndTheOutputSwapShipsOn() {
        assertEquals(0f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL], 0f)
        assertEquals(0f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_NEUTRAL_ALLOW], 0f)
        // Swapped by default: an existing (aux-cable) install keeps its channels where they were.
        assertEquals(1f, NativeBmwDspValues.DEFAULTS[NativeBmwDspValues.INDEX_OUTPUT_SWAP], 0f)
        assertTrue(NativeBmwDspSchema.READ_BY_NATIVE[NativeBmwDspValues.INDEX_OUTPUT_SWAP])
    }

    @Test
    fun theBandSplitSlotsAreRetiredAndNativeNoLongerReadsThem() {
        // 1, 2 and 291 were the per-band passthroughs; 313/314 the crossover auto-pair switches.
        for (slot in intArrayOf(1, 2, 291, 313, 314)) assertFalse(NativeBmwDspSchema.READ_BY_NATIVE[slot])
    }
}

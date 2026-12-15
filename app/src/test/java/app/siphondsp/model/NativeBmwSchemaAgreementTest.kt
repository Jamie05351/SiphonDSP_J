package app.siphondsp.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden test that the native flat-config schema agrees with the Kotlin one.
 *
 * `NativeBmwDspProcessor::configure()` reads `v[N]` with N hand-counted against
 * `NativeBmwDspValues`'s `INDEX_*` / `FIELD_*` / `MBC_FIELD_*` constants. `NativeBmwDspSchema.h`
 * lists those N once for the native side; this test asserts each equals the matching Kotlin
 * constant, so a bump on either side fails CI immediately. The header's indices are in turn
 * proven to be the ones `configure()` actually consumes by `schema_agreement_test.cpp` in
 * native-tests (behavioural probes).
 */
class NativeBmwSchemaAgreementTest {

    private val headerConstants: Map<String, Int> by lazy {
        val header = locateHeader()
        val regex = Regex("""inline constexpr (?:std::size_t|int) (k\w+)\s*=\s*(\d+);""")
        regex.findAll(header.readText())
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
            .also { assertTrue("parsed no constants from ${header.path}", it.isNotEmpty()) }
    }

    // header constant name -> the Kotlin value it must equal
    private val expected: Map<String, Int> = mapOf(
        "kSize" to NativeBmwDspValues.SIZE,

        "kEnabled" to NativeBmwDspValues.INDEX_ENABLED,
        "kChannelMute" to NativeBmwDspValues.INDEX_CHANNEL_MUTE,
        "kHeadroom" to NativeBmwDspValues.INDEX_HEADROOM,
        "kPostGainL" to NativeBmwDspValues.INDEX_POST_GAIN_L,
        "kPostGainR" to NativeBmwDspValues.INDEX_POST_GAIN_R,

        "kTiltEnabled" to NativeBmwDspValues.INDEX_TILT_ENABLED,
        "kTiltAmount" to NativeBmwDspValues.INDEX_TILT_AMOUNT,
        "kTiltFreq" to NativeBmwDspValues.INDEX_TILT_FREQ,

        "kMbcEnabled" to NativeBmwDspValues.INDEX_MBC_ENABLED,
        "kMbcMix" to NativeBmwDspValues.INDEX_MBC_MIX,
        "kMbcXo0" to NativeBmwDspValues.INDEX_MBC_XO_0,
        "kMbcXo1" to NativeBmwDspValues.INDEX_MBC_XO_1,
        "kMbcXo2" to NativeBmwDspValues.INDEX_MBC_XO_2,
        "kMbcBandsBase" to NativeBmwDspValues.INDEX_MBC_BANDS,
        "kMbcBandWidth" to NativeBmwDspValues.MBC_BAND_WIDTH,
        "kMbcBandCount" to NativeBmwDspValues.MBC_BAND_COUNT,
        "kMbcBandEnabled" to NativeBmwDspValues.MBC_FIELD_ENABLED,
        "kMbcBandThreshold" to NativeBmwDspValues.MBC_FIELD_THRESHOLD,
        "kMbcBandRatio" to NativeBmwDspValues.MBC_FIELD_RATIO,
        "kMbcBandKnee" to NativeBmwDspValues.MBC_FIELD_KNEE,
        "kMbcBandAttack" to NativeBmwDspValues.MBC_FIELD_ATTACK,
        "kMbcBandRelease" to NativeBmwDspValues.MBC_FIELD_RELEASE,
        "kMbcBandMakeup" to NativeBmwDspValues.MBC_FIELD_MAKEUP,
        "kMbcBandStereoLink" to NativeBmwDspValues.MBC_FIELD_STEREO_LINK,

        "kMasterLimiterEnabled" to NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED,
        "kMasterLimiterThreshold" to NativeBmwDspValues.INDEX_MASTER_LIMITER_THRESHOLD,

        "kMeasGenType" to NativeBmwDspValues.INDEX_MEAS_GEN_TYPE,
        "kMeasGenSweepStartHz" to NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_START_HZ,
        "kMeasGenSweepEndHz" to NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_END_HZ,
        "kMeasGenSweepDurationS" to NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_DURATION_S,
        "kMeasGenSweepLevelDb" to NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_LEVEL_DB,
        "kMeasGenPinkPeriodS" to NativeBmwDspValues.INDEX_MEAS_GEN_PINK_PERIOD_S,
        "kMeasGenPinkLevelDb" to NativeBmwDspValues.INDEX_MEAS_GEN_PINK_LEVEL_DB,
        "kMeasGenTimingRefEnabled" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_ENABLED,
        "kMeasGenTimingRefSplitChannels" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_SPLIT_CHANNELS,
        "kMeasGenTimingRefMidStartHz" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_MID_START_HZ,
        "kMeasGenTimingRefMidEndHz" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_MID_END_HZ,
        "kMeasGenTimingRefLowStartHz" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_LOW_START_HZ,
        "kMeasGenTimingRefLowEndHz" to NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_LOW_END_HZ,

        "kVirtualEnabled" to NativeBmwDspValues.INDEX_VIRTUAL_ENABLED,
        "kVirtualDetectHpf" to NativeBmwDspValues.INDEX_VIRTUAL_DETECT_HPF,
        "kVirtualDetectLpf" to NativeBmwDspValues.INDEX_VIRTUAL_DETECT_LPF,
        "kVirtualAttack" to NativeBmwDspValues.INDEX_VIRTUAL_ATTACK,
        "kVirtualRelease" to NativeBmwDspValues.INDEX_VIRTUAL_RELEASE,
        "kVirtualCentreLevel" to NativeBmwDspValues.INDEX_VIRTUAL_CENTRE_LEVEL,
        "kVirtualSideLevel" to NativeBmwDspValues.INDEX_VIRTUAL_SIDE_LEVEL,
        "kVirtualFeedBase" to NativeBmwDspValues.INDEX_VIRTUAL_FEED,
        "kVirtualFeedWidth" to NativeBmwDspValues.VIRTUAL_FEED_WIDTH,
        "kVirtualFeedGain" to NativeBmwDspValues.VIRTUAL_FEED_GAIN,
        "kVirtualFeedDelay" to NativeBmwDspValues.VIRTUAL_FEED_DELAY,
        "kVirtualFeedPolarity" to NativeBmwDspValues.VIRTUAL_FEED_POLARITY,
        "kVirtualFeedApEnabled" to NativeBmwDspValues.VIRTUAL_FEED_AP_ENABLED,
        "kVirtualFeedApFreq" to NativeBmwDspValues.VIRTUAL_FEED_AP_FREQ,
        "kVirtualFeedApQ" to NativeBmwDspValues.VIRTUAL_FEED_AP_Q,
        "kVirtualFeedApOrder" to NativeBmwDspValues.VIRTUAL_FEED_AP_ORDER,
        "kVirtualMigrated" to NativeBmwDspValues.INDEX_VIRTUAL_MIGRATED,

        "kMasterVolumeDb" to NativeBmwDspValues.INDEX_MASTER_VOLUME_DB,
        "kMasterMute" to NativeBmwDspValues.INDEX_MASTER_MUTE,
        "kDeepBassEnabled" to NativeBmwDspValues.INDEX_DEEP_BASS_ENABLED,
        "kDeepBassStrength" to NativeBmwDspValues.INDEX_DEEP_BASS_STRENGTH,
        "kHeadroomAuto" to NativeBmwDspValues.INDEX_HEADROOM_AUTO,
        "kConvolverEnabled" to NativeBmwDspValues.INDEX_CONVOLVER_ENABLED,
        "kConvolverGain" to NativeBmwDspValues.INDEX_CONVOLVER_GAIN,
        "kMeasurementNeutral" to NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL,
        "kNeutralAllow" to NativeBmwDspValues.INDEX_NEUTRAL_ALLOW,
        "kDeepBassMaxDb" to NativeBmwDspValues.INDEX_DEEP_BASS_MAX_DB,
        "kOutputSwap" to NativeBmwDspValues.INDEX_OUTPUT_SWAP,

        // The stage bits native reports, neutralises and the self-test names (DspStage).
        "kStageNeutralCount" to DspStage.NEUTRAL_COUNT,
    ) + DspStage.entries.associate { stageConstant(it) to it.bit }

    /** DspStage.PRE_EQ -> "kStagePreEq". */
    private fun stageConstant(stage: DspStage): String =
        "kStage" + stage.name.lowercase().split('_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }

    @Test
    fun everyNativeSchemaConstantEqualsItsKotlinCounterpart() {
        for ((name, kotlinValue) in expected) {
            val headerValue = headerConstants[name]
                ?: error("NativeBmwDspSchema.h has no `$name` -- header/test out of step")
            assertEquals("NativeBmwDspSchema.h::$name", kotlinValue, headerValue)
        }
    }

    @Test
    fun everyHeaderConstantIsCoveredByThisTest() {
        val unmapped = headerConstants.keys - expected.keys
        assertTrue(
            "NativeBmwDspSchema.h defines $unmapped with no assertion here -- add it to `expected`",
            unmapped.isEmpty(),
        )
    }

    @Test
    fun generatedSchemaArraysCoverEverySlot() {
        assertEquals(NativeBmwDspValues.SIZE, NativeBmwDspSchema.DEFAULTS.size)
        assertEquals(NativeBmwDspValues.SIZE, NativeBmwDspSchema.READ_BY_NATIVE.size)
        // Kotlin-only migration markers are never read natively.
        for (marker in listOf(
            NativeBmwDspValues.INDEX_MBC_MIGRATED,
            NativeBmwDspValues.INDEX_MASTER_LIMITER_MIGRATED,
            NativeBmwDspValues.INDEX_HEADROOM_AUTO,
        )) {
            assertTrue("slot $marker must not be marked native", !NativeBmwDspSchema.READ_BY_NATIVE[marker])
        }
        assertTrue(NativeBmwDspSchema.READ_BY_NATIVE[NativeBmwDspValues.INDEX_HEADROOM])
    }

    @Test
    fun sizeMatchesDefaultsLength() {
        assertEquals(NativeBmwDspValues.SIZE, NativeBmwDspValues.DEFAULTS.size)
        assertEquals(NativeBmwDspValues.SIZE, headerConstants.getValue("kSize"))
    }

    @Test
    fun nativeTestDefaultConfigMatchesKotlinDefaults() {
        // native-tests/default_config.txt and DEFAULTS are both generated from
        // app/src/main/schema/native_bmw_dsp.schema (scripts/gen-dsp-schema.py; CI checks they're
        // current). Require them element-for-element equal anyway, so a hand edit to either fails.
        val file = locate("native-tests/default_config.txt", "../native-tests/default_config.txt")
        val parsed = file.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .map { it.toFloat() }
            .toFloatArray()
        assertEquals("default_config.txt length", NativeBmwDspValues.DEFAULTS.size, parsed.size)
        assertArrayEquals(NativeBmwDspValues.DEFAULTS, parsed, 0f)
    }

    private fun locateHeader(): File =
        locate(
            "app/src/main/cpp/engine/NativeBmwDspSchema.h",
            "src/main/cpp/engine/NativeBmwDspSchema.h",
        )

    private fun locate(vararg rels: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (rel in rels) {
                val candidate = File(dir, rel)
                if (candidate.isFile) return candidate
            }
            dir = dir.parentFile
        }
        error("could not locate ${rels.joinToString()} from ${System.getProperty("user.dir")}")
    }
}

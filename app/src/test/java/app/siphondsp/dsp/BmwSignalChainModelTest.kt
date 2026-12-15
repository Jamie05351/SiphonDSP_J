package app.siphondsp.dsp

import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.DspStage
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqBandList
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.ParametricEqFilterType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Verifies BmwResponseCalculator mirrors NativeBmwDspProcessor's linear stages: Pre EQ,
 * headroom, tilt, post gain and channel mute. There is no band split to model -- the Clarion
 * DTX480E does it after the app.
 */
class BmwSignalChainModelTest {
    private val calculator = BmwResponseCalculator(pointCount = POINT_COUNT)
    private val curves = BmwResponseCurves(POINT_COUNT)

    private class Snapshot(
        val sumDb: Array<DoubleArray>,
        val preEqDb: Array<DoubleArray>,
        val processorEnabled: Boolean,
    )

    private fun compute(values: FloatArray, peq: BmwPeqState = BmwPeqState.empty()): Snapshot {
        calculator.invalidateAll()
        calculator.configureAxis(SAMPLE_RATE, 20.0, 20_000.0)
        calculator.compute(values, peq, curves)
        return Snapshot(
            sumDb = Array(2) { curves.sumDb[it].copyOf() },
            preEqDb = Array(2) { curves.preEqDb[it].copyOf() },
            processorEnabled = curves.processorEnabled,
        )
    }

    private fun nearestIndex(frequency: Double): Int =
        curves.frequencies.indices.minByOrNull { abs(curves.frequencies[it] - frequency) }!!

    private fun band(
        frequency: Double,
        gain: Double,
        q: Double = 1.0,
        type: ParametricEqFilterType = ParametricEqFilterType.PEAKING,
        channel: ParametricEqChannel = ParametricEqChannel.LEFT_RIGHT,
    ) = ParametricEqBand(frequency, gain, q, type, channel)

    private fun peqWith(full: List<ParametricEqBand> = emptyList(), preampDb: Float = 0f) = BmwPeqState(
        enabled = true,
        preampDb = preampDb,
        fullRangeBands = ParametricEqBandList().apply { addAll(full) },
    )

    private fun baseValues(): FloatArray = NativeBmwDspValues.DEFAULTS.copyOf()

    @Test
    fun headroomShiftsPreEqAndSumByExactlyItsOwnDelta() {
        val baseline = compute(baseValues())
        val lowered = compute(baseValues().also { it[NativeBmwDspValues.INDEX_HEADROOM] -= 4f })

        for (i in baseline.sumDb[0].indices) {
            assertEquals("preEq at point $i", -4.0, lowered.preEqDb[0][i] - baseline.preEqDb[0][i], 1e-6)
            assertEquals("sum at point $i", -4.0, lowered.sumDb[0][i] - baseline.sumDb[0][i], 1e-6)
        }
    }

    @Test
    fun preEqAppliesIdenticallyToPreEqCurveAndSum() {
        val baseline = compute(baseValues())
        val filtered = compute(baseValues(), peqWith(full = listOf(band(1_000.0, -6.0))))
        val i = nearestIndex(1_000.0)

        val preDelta = filtered.preEqDb[0][i] - baseline.preEqDb[0][i]
        assertEquals(preDelta, filtered.sumDb[0][i] - baseline.sumDb[0][i], 1e-6)
    }

    @Test
    fun preEqDeliversItsFullRequestedGainAtCentre() {
        // A moderate-Q peaking band must land its whole nominal dB at its centre frequency.
        for ((freq, gainDb) in listOf(250.0 to 12.0, 1_000.0 to -6.0, 4_000.0 to -18.0)) {
            val baseline = compute(baseValues())
            val filtered = compute(baseValues(), peqWith(full = listOf(band(freq, gainDb, q = 1.0))))
            val i = nearestIndex(freq)
            assertEquals("peaking at $freq Hz", gainDb, filtered.sumDb[0][i] - baseline.sumDb[0][i], 0.25)
        }
    }

    @Test
    fun preampShiftsEverything() {
        val baseline = compute(baseValues(), peqWith())
        val cut = compute(baseValues(), peqWith(preampDb = -5f))
        val i = nearestIndex(300.0)
        assertEquals(-5.0, cut.sumDb[1][i] - baseline.sumDb[1][i], 1e-6)
    }

    @Test
    fun measurementNeutralIsAWireAndRestoresExactly() {
        // Every stage configured away from identity, then neutral: the graph is flat 0 dB, 0 deg.
        // Switching it off gives back exactly the original curves.
        val tuned = baseValues().also {
            it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_POST_GAIN_L] = 3f
            it[NativeBmwDspValues.INDEX_HEADROOM] = -6f
        }
        val peq = peqWith(full = listOf(band(1_000.0, 6.0), band(80.0, 6.0)))
        val before = compute(tuned, peq)
        val neutral = compute(tuned.copyOf().also { it[NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL] = 1f }, peq)
        for (ch in 0 until 2) {
            for (i in neutral.sumDb[ch].indices) {
                assertEquals(0.0, neutral.sumDb[ch][i], 1e-9)
                assertEquals(0.0, curves.sumPhase[ch][i], 1e-9)
            }
        }
        val after = compute(tuned, peq)
        for (ch in 0 until 2) assertArrayEquals(before.sumDb[ch], after.sumDb[ch], 0.0)
    }

    @Test
    fun measurementNeutralRunsOnlyTheAllowedStages() {
        val tuned = baseValues().also {
            it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_POST_GAIN_L] = 3f
        }
        val tiltOnly = compute(tuned.copyOf().also {
            it[NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL] = 1f
            it[NativeBmwDspValues.INDEX_NEUTRAL_ALLOW] = DspStage.TILT.mask.toFloat()
        })
        val tiltAlone = compute(baseValues().also {
            it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 1f
            it[NativeBmwDspValues.INDEX_HEADROOM] = 0f
        })
        val i = nearestIndex(100.0)
        // Tilt with nothing else: the DC blocker is the only difference, far below 100 Hz.
        assertEquals(tiltAlone.sumDb[0][i], tiltOnly.sumDb[0][i], 0.01)
        assertTrue(abs(tiltOnly.sumDb[0][i]) > 1.0)
    }

    @Test
    fun tiltAppliesAfterThePreEq() {
        val baseline = compute(baseValues().also { it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 0f })
        val tilted = compute(baseValues().also { it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 1f })
        val i = nearestIndex(100.0)

        assertEquals(0.0, tilted.preEqDb[0][i] - baseline.preEqDb[0][i], 1e-6)
        assertTrue(abs(tilted.sumDb[0][i] - baseline.sumDb[0][i]) > 0.5)
    }

    @Test
    fun postGainIsAppliedToTheSumOnly() {
        val baseline = compute(baseValues())
        val raised = compute(baseValues().also {
            it[NativeBmwDspValues.INDEX_POST_GAIN_L] += 4f
            it[NativeBmwDspValues.INDEX_POST_GAIN_R] += 4f
        })
        val i = nearestIndex(1_000.0)

        assertEquals(0.0, raised.preEqDb[0][i] - baseline.preEqDb[0][i], 1e-6)
        assertEquals(4.0, raised.sumDb[0][i] - baseline.sumDb[0][i], 1e-6)
    }

    @Test
    fun leftTaggedBandLandsOnTheLeftOutputOnly() {
        val baseline = compute(baseValues())
        val filtered = compute(
            baseValues(),
            peqWith(full = listOf(band(1_000.0, -12.0, channel = ParametricEqChannel.LEFT))),
        )
        val i = nearestIndex(1_000.0)

        assertTrue(abs(filtered.sumDb[BmwOutputChannel.LEFT.ordinal][i] - baseline.sumDb[BmwOutputChannel.LEFT.ordinal][i]) > 6.0)
        assertEquals(0.0, filtered.sumDb[BmwOutputChannel.RIGHT.ordinal][i] - baseline.sumDb[BmwOutputChannel.RIGHT.ordinal][i], 1e-6)
    }

    @Test
    fun channelMuteOneSilencesTheLeftAndTwoTheRight() {
        // As native: 1 mutes the internal left chain, 2 the right.
        val i = nearestIndex(1_000.0)
        val one = compute(baseValues().also { it[NativeBmwDspValues.INDEX_CHANNEL_MUTE] = 1f })
        assertEquals(FLOOR_DB, one.sumDb[BmwOutputChannel.LEFT.ordinal][i], 1e-6)
        assertTrue(one.sumDb[BmwOutputChannel.RIGHT.ordinal][i] > FLOOR_DB + 1.0)
        val two = compute(baseValues().also { it[NativeBmwDspValues.INDEX_CHANNEL_MUTE] = 2f })
        assertEquals(FLOOR_DB, two.sumDb[BmwOutputChannel.RIGHT.ordinal][i], 1e-6)
        assertTrue(two.sumDb[BmwOutputChannel.LEFT.ordinal][i] > FLOOR_DB + 1.0)
    }

    @Test
    fun theOutputSwapDoesNotChangeTheGraph() {
        // The swap is a wiring correction after every stage: L stays what is heard on the left.
        val swapped = compute(baseValues().also { it[NativeBmwDspValues.INDEX_OUTPUT_SWAP] = 1f },
            peqWith(full = listOf(band(500.0, 6.0, channel = ParametricEqChannel.LEFT))))
        val straight = compute(baseValues().also { it[NativeBmwDspValues.INDEX_OUTPUT_SWAP] = 0f },
            peqWith(full = listOf(band(500.0, 6.0, channel = ParametricEqChannel.LEFT))))
        for (ch in 0 until 2) assertArrayEquals(swapped.sumDb[ch], straight.sumDb[ch], 0.0)
    }

    @Test
    fun processorDisabledIsUnityAcrossTheBoard() {
        val result = compute(baseValues().also { it[NativeBmwDspValues.INDEX_ENABLED] = 0f })
        assertTrue(!result.processorEnabled)
        for (channel in 0..1) {
            result.sumDb[channel].forEach { assertEquals(0.0, it, 1e-6) }
        }
    }

    companion object {
        private const val POINT_COUNT = 192
        private const val SAMPLE_RATE = 48_000.0
        private const val FLOOR_DB = -120.0
    }
}

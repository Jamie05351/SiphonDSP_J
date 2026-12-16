package app.siphondsp.compose.launcher

import app.siphondsp.compose.home.HomeStage
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqBand
import org.junit.Assert.assertEquals
import org.junit.Test

class DockFactsTest {
    private val values = NativeBmwDspValues.DEFAULTS.copyOf().apply {
        this[NativeBmwDspValues.INDEX_TILT_ENABLED] = 0f
        this[NativeBmwDspValues.INDEX_MASTER_VOLUME_DB] = -18f
        this[NativeBmwDspValues.INDEX_VIRTUAL_ENABLED] = 1f
    }
    private val peq = BmwPeqState.empty().copy(preampDb = -8f).also {
        it.fullRangeBands.add(ParametricEqBand(100.0, 3.0, 1.0))
        it.fullRangeBands.add(ParametricEqBand(60.0, -2.0, 1.0))
    }

    @Test
    fun eachStageSaysWhatItIsSetTo() {
        assertEquals(listOf("filters" to "2", "preamp" to "−8.0 dB"), dockFacts(HomeStage.PEQ, values, peq, null))
        assertEquals(listOf("centre" to "on"), dockFacts(HomeStage.ALIGNMENT, values, peq, null))
        assertEquals(listOf("tilt" to "off"), dockFacts(HomeStage.XOVERS, values, peq, null))
        val output = dockFacts(HomeStage.OUTPUT, values, peq, -1.5)
        assertEquals("−1.5 dBFS", output[0].second)
        assertEquals("−18.0 dB", output[1].second)
        // The default: swapped, for the reversed aux cable.
        assertEquals("L/R" to "swapped", output[2])
    }

    @Test
    fun outputSaysStraightWithTheSwapOffAndDashBeforeTheWorstCase() {
        val v = values.copyOf().apply { this[NativeBmwDspValues.INDEX_OUTPUT_SWAP] = 0f }
        val output = dockFacts(HomeStage.OUTPUT, v, peq, null)
        assertEquals("—", output[0].second)
        assertEquals("L/R" to "straight", output[2])
    }
}

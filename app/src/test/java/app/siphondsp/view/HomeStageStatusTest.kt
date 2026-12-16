package app.siphondsp.view

import app.siphondsp.model.NativeBmwDspValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeStageStatusTest {

    private fun values() = FloatArray(NativeBmwDspValues.SIZE)

    private fun band(band: Int) = NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_ENABLED)

    @Test
    fun allOffReadsAsOff() {
        assertEquals(HomeStageStatus.OFF, HomeStageStatus.from(values()))
    }

    @Test
    fun aBandIsLitOnlyWhileTheMbcItselfIsOn() {
        val v = values()
        v[band(1)] = 1f
        v[band(3)] = 1f
        assertEquals(listOf(false, false, false, false), HomeStageStatus.from(v).mbcBands)
        v[NativeBmwDspValues.INDEX_MBC_ENABLED] = 1f
        assertEquals(listOf(false, true, false, true), HomeStageStatus.from(v).mbcBands)
    }

    @Test
    fun aShortArrayReadsAsOff() {
        assertTrue(HomeStageStatus.from(FloatArray(10)) == HomeStageStatus.OFF)
    }
}

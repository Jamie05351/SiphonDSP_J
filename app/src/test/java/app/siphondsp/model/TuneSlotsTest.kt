package app.siphondsp.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TuneSlotsTest {
    @Test
    fun switchingKeepsTheCarsVolumeAndMeasurementSetup() {
        val tune = FloatArray(NativeBmwDspValues.SIZE) { 1f }
        val live = FloatArray(NativeBmwDspValues.SIZE) { 2f }

        val installed = TuneSlots.withLiveFields(tune, live)

        for (i in TuneSlots.LIVE_INDICES) assertEquals("index $i", 2f, installed[i])
        val held = TuneSlots.LIVE_INDICES.toSet()
        for (i in installed.indices) if (i !in held) assertEquals("index $i", 1f, installed[i])
    }

    @Test
    fun liveFieldsCoverVolumeNeutralAndTheGenerator() {
        val live = TuneSlots.LIVE_INDICES.toSet()
        assertTrue(NativeBmwDspValues.INDEX_MASTER_VOLUME_DB in live)
        assertTrue(NativeBmwDspValues.INDEX_MASTER_MUTE in live)
        assertTrue(NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL in live)
        assertTrue(NativeBmwDspValues.INDEX_MEAS_GEN_TYPE in live)
        for (band in BandMutes.Band.entries) {
            val (l, r) = BandMutes.muteIndices(band)
            assertTrue(l in live && r in live)
        }
        // The tune itself is never held back.
        assertTrue(NativeBmwDspValues.INDEX_CROSSOVER_BYPASS !in live)
        assertTrue(NativeBmwDspValues.INDEX_CONVOLVER_ENABLED !in live)
        assertTrue(NativeBmwDspValues.INDEX_TILT_ENABLED !in live)
    }

    @Test
    fun aSlotRoundTripsAsACompleteBackup() {
        val peq = BmwPeqState.empty().copy(
            enabled = true,
            preampDb = -3f,
            lowBandBands = ParametricEqBandList().apply { add(ParametricEqBand(60.0, 2.0, 1.2)) },
        )
        val values = NativeBmwDspValues.DEFAULTS.copyOf().also { it[NativeBmwDspValues.INDEX_TILT_ENABLED] = 1f }

        val decoded = PrivatePeqBackup.decode(TuneSlots.encode(peq, values, "B"))

        assertEquals(-3f, decoded.validatedState().preampDb)
        assertEquals(1, decoded.validatedState().lowBandBands.size)
        assertEquals(values.toList(), decoded.nativeDspValues)
        assertEquals("Tune B", decoded.state.name)
    }
}

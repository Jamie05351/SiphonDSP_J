package app.siphondsp.view

import app.siphondsp.model.NativeBmwDspValues

/**
 * What the front page's MBC squares show, read from the DSP values.
 *
 * [mbcBands] has one entry per MBC band (low to high): true while that band is compressing, which
 * needs both the MBC stage and the band itself switched on.
 */
data class HomeStageStatus(
    val mbcBands: List<Boolean>,
) {
    companion object {
        val OFF = HomeStageStatus(
            mbcBands = List(NativeBmwDspValues.MBC_BAND_COUNT) { false },
        )

        fun from(values: FloatArray): HomeStageStatus {
            if (values.size < NativeBmwDspValues.SIZE) return OFF
            val mbcOn = values[NativeBmwDspValues.INDEX_MBC_ENABLED] >= 0.5f
            val bands = List(NativeBmwDspValues.MBC_BAND_COUNT) { band ->
                mbcOn && values[NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_ENABLED)] >= 0.5f
            }
            return HomeStageStatus(bands)
        }
    }
}

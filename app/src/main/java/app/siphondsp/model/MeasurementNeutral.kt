package app.siphondsp.model

import app.siphondsp.model.NativeBmwDspSchema as S

/**
 * The DSP chain's stages as the native engine names them: the `kStage*` bits of
 * native_bmw_dsp.schema (pinned to the C++ header by NativeBmwSchemaAgreementTest). The engine's
 * status reports which are running, [MeasurementNeutral] bypasses the first [NEUTRAL_COUNT] of
 * them, and the self-test lists those still altering the signal.
 *
 * [label] is the short name used in the status chips, the stage list and the self-test result.
 */
enum class DspStage(val bit: Int, val label: String, val neutralised: Boolean = true) {
    PRE_EQ(0, "Pre EQ"),
    // Bits 1..7, 9, 10 and 21 are retired: the band split (crossover, band EQ, gains, delays,
    // polarity, all-pass, subsonic), the bus limiters, mono bass and measurement mute, which the
    // DTX480E took over. Bit 8 was the routing matrix. Never reported, never reused: the allow
    // mask is saved, so a bit keeps its meaning forever.
    VIRTUAL_CENTRE(11, "Virtual centre"),
    // Bit 12 is retired (it was Virtual Bass, removed): never reported, never reused.
    MBC(13, "MBC"),
    TILT(14, "Tilt"),
    CONVOLVER(15, "Convolver IR"),
    MASTER_LIMITER(16, "Limiter"),
    DEEP_BASS(17, "Deep bass"),
    HEADROOM(18, "Headroom"),
    POST_GAIN(19, "Post gain"),
    DC_BLOCKER(20, "DC blocker"),
    CHANNEL_MUTE(22, "Channel mute", neutralised = false),
    SIGNAL_GENERATOR(23, "Signal generator", neutralised = false),
    ;

    val mask: Int get() = 1 shl bit

    companion object {
        /** Bits 0 until this are the stages measurement neutral bypasses. */
        const val NEUTRAL_COUNT = 22
        val NEUTRAL: List<DspStage> = entries.filter { it.neutralised }

        fun fromMask(mask: Int): List<DspStage> = entries.filter { mask and it.mask != 0 }
    }
}

/**
 * Measurement neutral: one switch that makes the native engine bypass every stage in
 * [DspStage.NEUTRAL] -- Pre EQ, the convolver IR, MBC, the limiter, Deep bass, tilt and the rest --
 * while the master volume keeps working. It is applied by native to a copy of the config
 * (NativeBmwDspProcessor::applyMeasurementNeutral()), so the saved settings are never touched and
 * switching it off brings the previous chain back exactly, also after a restart.
 *
 * While it is on, any stage can be turned back on on its own: its bit in
 * [NativeBmwDspValues.INDEX_NEUTRAL_ALLOW]. Switching neutral on or off clears those.
 */
object MeasurementNeutral {
    fun isOn(values: FloatArray): Boolean = values[NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL] >= .5f

    fun allowMask(values: FloatArray): Int = values[NativeBmwDspValues.INDEX_NEUTRAL_ALLOW].toInt().coerceIn(0, NEUTRAL_MASK)

    fun isAllowed(values: FloatArray, stage: DspStage): Boolean = allowMask(values) and stage.mask != 0

    /** Neutral [on] or off, with no stage allowed back. */
    fun updates(on: Boolean): Map<Int, Float> = mapOf(
        NativeBmwDspValues.INDEX_MEASUREMENT_NEUTRAL to if (on) 1f else 0f,
        NativeBmwDspValues.INDEX_NEUTRAL_ALLOW to 0f,
    )

    /** [stage] allowed back on ([allowed]) or bypassed again while neutral is on. */
    fun allowUpdate(values: FloatArray, stage: DspStage, allowed: Boolean): Map<Int, Float> {
        require(stage.neutralised) { "$stage isn't in the neutral set" }
        val mask = if (allowed) allowMask(values) or stage.mask else allowMask(values) and stage.mask.inv()
        return mapOf(NativeBmwDspValues.INDEX_NEUTRAL_ALLOW to mask.toFloat())
    }

    /** Whether [stage] runs under the config: not neutralised, or allowed back. */
    fun runs(values: FloatArray, stage: DspStage): Boolean = !isOn(values) || !stage.neutralised || isAllowed(values, stage)

    /**
     * The Kotlin mirror of NativeBmwDspProcessor::applyMeasurementNeutral(): [values] with every
     * bypassed stage's slots set to their bypass values, into [out] (a copy when neutral is off).
     * Pre EQ and the DC blocker aren't slots: ask [runs]. Checked against the engine by
     * the golden response scenarios (ResponseGoldenAgreementTest).
     */
    fun effective(values: FloatArray, out: FloatArray = FloatArray(values.size)): FloatArray {
        values.copyInto(out)
        if (!isOn(values)) return out
        val allow = allowMask(values)
        fun bypassed(stage: DspStage) = allow and stage.mask == 0
        if (bypassed(DspStage.VIRTUAL_CENTRE)) out[S.INDEX_VIRTUAL_ENABLED] = 0f
        if (bypassed(DspStage.MBC)) out[S.INDEX_MBC_ENABLED] = 0f
        if (bypassed(DspStage.TILT)) out[S.INDEX_TILT_ENABLED] = 0f
        if (bypassed(DspStage.CONVOLVER)) out[S.INDEX_CONVOLVER_ENABLED] = 0f
        if (bypassed(DspStage.MASTER_LIMITER)) out[S.INDEX_MASTER_LIMITER_ENABLED] = 0f
        if (bypassed(DspStage.DEEP_BASS)) out[S.INDEX_DEEP_BASS_ENABLED] = 0f
        if (bypassed(DspStage.HEADROOM)) out[S.INDEX_HEADROOM] = 0f
        if (bypassed(DspStage.POST_GAIN)) {
            out[S.INDEX_POST_GAIN_L] = 0f
            out[S.INDEX_POST_GAIN_R] = 0f
        }
        return out
    }

    private const val NEUTRAL_MASK = (1 shl DspStage.NEUTRAL_COUNT) - 1
}

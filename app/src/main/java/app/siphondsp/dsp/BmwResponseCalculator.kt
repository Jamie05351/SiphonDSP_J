package app.siphondsp.dsp

import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.DspStage
import app.siphondsp.model.MeasurementNeutral
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqBand
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Incremental, allocation-free-after-warm-up evaluator of the native signal chain's frequency
 * response, mirroring `NativeBmwDspProcessor.cpp`'s `processChunk` stage order for the
 * linear/time-invariant stages the graph draws: DC blocker, preamp + Pre EQ, headroom, tilt, post
 * gain, channel mute, the convolver and Deep bass. There is no band split -- the Clarion DTX480E
 * does the crossovers, band EQ, delays and polarity in hardware. The multiband compressor, virtual
 * centre and limiter are level-dependent and aren't drawn.
 */
class BmwResponseCalculator(private val pointCount: Int = 192) {

    enum class Stage { PRE_EQ, TILT }

    /**
     * The convolver IR's response (see [ConvolverResponse]), or null for none. Applied only when it
     * was computed on this calculator's grid ([axisFrequencies]) and the config has the convolver
     * on; otherwise the stage contributes nothing, as native's bypass.
     */
    var convolver: ConvolverResponse? = null

    var includeDcBlocker: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidate(Stage.PRE_EQ)
        }

    private var sampleRate = 48_000.0
    private var minFrequency = 20.0
    private var maxFrequency = 20_000.0
    private var axisDirty = true

    private val frequencies = DoubleArray(pointCount)
    private val cosW = DoubleArray(pointCount)
    private val sinW = DoubleArray(pointCount)
    private val cos2W = DoubleArray(pointCount)
    private val sin2W = DoubleArray(pointCount)

    // DC blocker + up to 16 Pre EQ bands, per channel.
    private val preEqCascade = arrayOf(BiquadCascade(20), BiquadCascade(20))
    // Tilt (4 shelves) + Deep bass (1 bell).
    private val tiltCascade = BiquadCascade(5)

    private val dirty = HashSet<Stage>().apply { addAll(Stage.entries) }
    // Measurement neutral as the cascades were built (-1 = off, else the allow mask): a change
    // rebuilds everything. The effective config (neutral applied) and the two stages that aren't
    // config slots.
    private var builtNeutralKey = -1
    private val effectiveValues = FloatArray(BmwSignalChain.VALUE_COUNT)
    private var preEqRuns = true
    private var dcBlockerRuns = true

    private val acc = ComplexAcc()

    fun configureAxis(sampleRate: Double, minFrequency: Double, maxFrequency: Double) {
        if (this.sampleRate == sampleRate && this.minFrequency == minFrequency && this.maxFrequency == maxFrequency) return
        this.sampleRate = sampleRate
        this.minFrequency = minFrequency
        this.maxFrequency = maxFrequency
        axisDirty = true
        invalidateAll()
    }

    fun invalidateAll() {
        dirty.addAll(Stage.entries)
    }

    fun invalidate(stage: Stage) {
        dirty.add(stage)
    }

    /** The grid [compute] evaluates on for the current axis (a copy). */
    fun axisFrequencies(): DoubleArray {
        rebuildAxisIfNeeded()
        return frequencies.copyOf()
    }

    private fun rebuildAxisIfNeeded() {
        if (!axisDirty) return
        for (i in 0 until pointCount) {
            val f = axisFrequency(i, pointCount, sampleRate, minFrequency, maxFrequency)
            frequencies[i] = f
            val w = 2.0 * PI * f / sampleRate
            val cw = cos(w)
            val sw = sin(w)
            cosW[i] = cw
            sinW[i] = sw
            cos2W[i] = 2.0 * cw * cw - 1.0
            sin2W[i] = 2.0 * sw * cw
        }
        axisDirty = false
    }

    private fun rebuildPreEqCascade(peq: BmwPeqState, channel: BmwOutputChannel) {
        val cascade = preEqCascade[channel.ordinal]
        cascade.clear()
        if (includeDcBlocker && dcBlockerRuns) cascade.addDcBlocker(DC_BLOCKER_HZ, sampleRate)
        if (peq.enabled && preEqRuns) {
            for (band in peq.fullRangeBands) {
                if (BmwSignalChain.bandAppliesTo(band, channel)) cascade.addPeqBand(band, sampleRate)
            }
        }
    }

    private fun rebuildTiltCascade(values: FloatArray) {
        tiltCascade.clear()
        if (values[NativeBmwDspValues.INDEX_TILT_ENABLED] >= .5f) {
            // Two shelves per end, so each gets half the end gain.
            val shelfGainDb = values[NativeBmwDspValues.INDEX_TILT_AMOUNT].toDouble() *
                NativeBmwDspValues.TILT_END_GAIN_PER_AMOUNT / 2
            val freq = values[NativeBmwDspValues.INDEX_TILT_FREQ].toDouble()
            repeat(2) {
                tiltCascade.addLowShelf(freq, shelfGainDb, sampleRate)
                tiltCascade.addHighShelf(freq, -shelfGainDb, sampleRate)
            }
        }
        // Deep bass (native DeepBass, after the master volume): the same bell as native.
        val deepBass = NativeBmwDspValues.deepBassCurve(values)
        if (deepBass.gainDb > 0.0) {
            tiltCascade.addPeqBand(
                ParametricEqBand(deepBass.centreHz, deepBass.gainDb, NativeBmwDspValues.DEEP_BASS_Q),
                sampleRate,
            )
        }
    }

    fun compute(configured: FloatArray, peq: BmwPeqState, out: BmwResponseCurves) {
        require(configured.size == BmwSignalChain.VALUE_COUNT) { "expected ${BmwSignalChain.VALUE_COUNT} values, got ${configured.size}" }
        rebuildAxisIfNeeded()

        // Measurement neutral, as native applies it: to a copy of the config (see
        // MeasurementNeutral.effective()), plus the two stages that aren't config slots.
        val neutralKey = if (MeasurementNeutral.isOn(configured)) MeasurementNeutral.allowMask(configured) else -1
        if (neutralKey != builtNeutralKey) {
            invalidateAll()
            builtNeutralKey = neutralKey
        }
        val values = MeasurementNeutral.effective(configured, effectiveValues)
        preEqRuns = MeasurementNeutral.runs(configured, DspStage.PRE_EQ)
        dcBlockerRuns = MeasurementNeutral.runs(configured, DspStage.DC_BLOCKER)

        val processorEnabled = values[NativeBmwDspValues.INDEX_ENABLED] >= .5f
        val channelMuteMode = values[NativeBmwDspValues.INDEX_CHANNEL_MUTE].toInt()
        val headroomLinear = dbToLinear(values[NativeBmwDspValues.INDEX_HEADROOM].toDouble())
        val preampLinear = if (peq.enabled && preEqRuns) dbToLinear(peq.preampDb.toDouble()) else 1.0

        if (Stage.PRE_EQ in dirty) for (channel in BmwOutputChannel.entries) rebuildPreEqCascade(peq, channel)
        if (Stage.TILT in dirty) rebuildTiltCascade(values)
        dirty.clear()

        // The convolver, after the output gains and ahead of the master limiter as in native
        // processChunk(): the IR's response for the logical channel times the gain the stage
        // applies. Off, no IR, or computed on another grid: nothing, as native's true bypass.
        val conv = convolver?.takeIf {
            values[NativeBmwDspValues.INDEX_CONVOLVER_ENABLED] >= .5f && it.matches(frequencies)
        }
        val convGain = conv?.let {
            val trim = values[NativeBmwDspValues.INDEX_CONVOLVER_GAIN].toDouble().coerceIn(
                NativeBmwDspValues.CONVOLVER_MIN_GAIN_DB.toDouble(), NativeBmwDspValues.CONVOLVER_MAX_GAIN_DB.toDouble(),
            )
            dbToLinear(ConvolverResponse.appliedGainDb(trim, it.peakGainDb))
        } ?: 1.0

        for (channel in BmwOutputChannel.entries) {
            val ch = channel.ordinal
            val internalLeft = BmwSignalChain.internalIsLeftChainFor(channel)
            val postGainDb = if (internalLeft) values[NativeBmwDspValues.INDEX_POST_GAIN_L] else values[NativeBmwDspValues.INDEX_POST_GAIN_R]
            val postGainLinear = dbToLinear(postGainDb.toDouble())
            val muteThisOutput = (channelMuteMode == 1 && channel == BmwOutputChannel.LEFT) ||
                (channelMuteMode == 2 && channel == BmwOutputChannel.RIGHT)

            for (i in 0 until pointCount) {
                out.frequencies[i] = frequencies[i]
                if (!processorEnabled) {
                    out.preEqDb[ch][i] = 0.0
                    out.sumDb[ch][i] = 0.0
                    out.sumPhase[ch][i] = 0.0
                    continue
                }
                acc.setUnity()
                preEqCascade[ch].accumulate(cosW[i], sinW[i], cos2W[i], sin2W[i], acc)
                acc.scale(preampLinear)
                acc.scale(headroomLinear)
                out.preEqDb[ch][i] = acc.magnitudeDb()

                tiltCascade.accumulate(cosW[i], sinW[i], cos2W[i], sin2W[i], acc)
                acc.scale(postGainLinear)
                if (muteThisOutput) acc.setZero()
                if (conv != null) {
                    acc.mul(conv.re[ch][i], conv.im[ch][i])
                    acc.scale(convGain)
                }
                out.sumDb[ch][i] = acc.magnitudeDb()
                out.sumPhase[ch][i] = acc.phase()
            }
        }
        out.processorEnabled = processorEnabled
    }

    private fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)

    companion object {
        /**
         * Point [i] of a [pointCount]-point log grid from [minFrequency] to [maxFrequency] (capped
         * just under Nyquist at [sampleRate]): the grid every calculator evaluates on.
         */
        fun axisFrequency(i: Int, pointCount: Int, sampleRate: Double, minFrequency: Double, maxFrequency: Double): Double {
            val logMin = log10(minFrequency)
            val logMax = log10(maxFrequency.coerceAtMost(sampleRate * 0.5 * 0.999))
            val fraction = if (pointCount == 1) 0.0 else i.toDouble() / (pointCount - 1)
            return 10.0.pow(logMin + fraction * (logMax - logMin))
        }

        private const val DC_BLOCKER_HZ = 3.0  // native DcBlocker::kCornerHz
    }
}

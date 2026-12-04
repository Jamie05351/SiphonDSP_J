package app.siphondsp.compose.screens

import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.TypedValue
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import app.siphondsp.compose.state.WhileVisibleEffect
import app.siphondsp.audio.SpectrumEngine
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.utils.extensions.prettyNumberFormat
import app.siphondsp.view.BmwDashboardSkin
import app.siphondsp.view.CompressorSurfaceMath
import app.siphondsp.view.PeqGraphMath
import kotlinx.coroutines.delay

/**
 * Compose port of [app.siphondsp.view.CompressorSurface] -- the pinned, display-only visualiser
 * for the pre-crossover 4-band compressor: a log-frequency X-axis, a single dBFS Y-axis, the four
 * shaded crossover-band regions + split lines, each band's threshold line, the per-band GR
 * readout, the live dry/wet spectrum with its boost/cut delta fill, and the applied
 * gain-reduction curve hanging off the 0 dB reference. Nothing here is interactive.
 *
 * Geometry, grid sets, colours, alpha values, label positions and the boost/cut-by-sign-change
 * delta technique are kept 1:1 with `CompressorSurface.onDraw`. `CompressorSurfaceMath` is a pure
 * object -- splits, band ranges, the freq/dB fraction mapping and the GR->dB conversion are
 * shared verbatim with the View. [mbcMeter] provides the page's MBC meter poll and is called only
 * in the draw lambda; the spectrum runs its own poll while this composable is on screen.
 *
 * 2026-10-01 restyle to match the redesigned PEQ graph: the whole graph sits on [graphPanel]; the
 * four band regions are soft washes fading down the plot instead of flat blocks, the split lines
 * and the dry/wet difference fills are quieter, and the gain-reduction curve is a neon red over a
 * glow.
 */

// --- geometry / constants, 1:1 with CompressorSurface ----------------------------------------
private const val PAD_LEFT_DP = 28f
private const val PAD_RIGHT_DP = 10f
private const val PAD_TOP_DP = 12f
private const val PAD_BOTTOM_DP = 20f
private const val BAND_WASH_TOP_ALPHA = 46    // band region wash at the top of the plot
private const val BAND_WASH_BOTTOM_ALPHA = 8   // ... fading toward the bottom
private const val DELTA_FILL_ALPHA = 48        // dry/wet difference fills (were 90)
private const val GAIN_CURVE_COLOR = 0xFFFF3B4E.toInt() // neon red
private const val SPECTRUM_STEPS = 200
private const val SPECTRUM_TICK_MS = 33L

private val FreqScale = doubleArrayOf(
    25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0,
    1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0,
)
/**
 * The four compressor bands' colours: coral, amber, teal, violet -- kept apart from the Low / Mid
 * / High speaker-band colours so a compressor band never reads as a crossover band. Shared with
 * the Bands page's selector, curve and meter.
 */
internal val MbcBandColors = intArrayOf(
    0xFFFF6B6B.toInt(), 0xFFFFB347.toInt(), 0xFF2EC4B6.toInt(), 0xFF9B7BFF.toInt(),
)
private val BandTints = MbcBandColors

@Composable
fun CompressorGraph(
    systemValues: FloatArray,
    mbcMeter: () -> FloatArray?,
    modifier: Modifier = Modifier,
    /** Tapping a band's region (a tap, never a drag) opens it; null leaves the graph display-only. */
    onBandTap: ((Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val textPrimaryArgb = remember(context) { themeColor(context, android.R.attr.textColorPrimary) }

    // Paints, 1:1 with CompressorSurface's fields (same apply-order -- colour then alpha).
    val gridPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(58, 60, 66); style = Paint.Style.STROKE; strokeWidth = density
        }
    }
    val zeroPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(120, 122, 130); style = Paint.Style.STROKE; strokeWidth = 1.3f * density
        }
    }
    val labelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(176, 178, 186); textSize = 14f * density
        }
    }
    val splitLinePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(150, 152, 160); style = Paint.Style.STROKE; strokeWidth = density; alpha = 90
        }
    }
    // One wash paint per band; the vertical-fade shader is set per draw (it depends on the plot).
    val bandFillPaints = remember {
        BandTints.map { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    }
    val thresholdPaint = remember(density, textPrimaryArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textPrimaryArgb; style = Paint.Style.STROKE; strokeWidth = 1.4f * density
        }
    }
    val dryStrokePaint = remember(density, textPrimaryArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textPrimaryArgb; style = Paint.Style.STROKE
            strokeWidth = 1.5f * density; alpha = 110
        }
    }
    val wetStrokePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BmwDashboardSkin.M_GREEN; style = Paint.Style.STROKE; strokeWidth = 1.8f * density
        }
    }
    val boostFillPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BmwDashboardSkin.M_GREEN; style = Paint.Style.FILL; alpha = DELTA_FILL_ALPHA
        }
    }
    val cutFillPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BmwDashboardSkin.M_RED; style = Paint.Style.FILL; alpha = DELTA_FILL_ALPHA
        }
    }
    val gainCurvePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GAIN_CURVE_COLOR; style = Paint.Style.STROKE; strokeWidth = 2.4f * density
            strokeJoin = Paint.Join.ROUND
        }
    }
    val gainGlowPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GAIN_CURVE_COLOR; style = Paint.Style.STROKE; strokeWidth = 5f * density
            maskFilter = BlurMaskFilter(6f * density, BlurMaskFilter.Blur.NORMAL); alpha = 110
        }
    }
    val readoutPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(200, 202, 210); textSize = 14f * density; textAlign = Paint.Align.CENTER
        }
    }

    // Reused paths / scratch arrays, like the View's members.
    val scratch = remember { CompressorGraphScratch() }
    val grBarPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val grTrackPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x8C0B0C0F.toInt() } }
    val currentTap by rememberUpdatedState(onBandTap)
    val valuesNow by rememberUpdatedState(systemValues)

    // Live spectrum poll, scoped to composition (the HorizontalPager only composes the current page).
    val spectrumTick = remember { mutableIntStateOf(0) }
    WhileVisibleEffect {
        SpectrumEngine.acquire()
        try {
            while (true) {
                spectrumTick.intValue++
                delay(SPECTRUM_TICK_MS)
            }
        } finally {
            SpectrumEngine.release()
        }
    }

    ComposeCanvas(
        modifier.graphPanel().then(
            if (onBandTap == null) Modifier else Modifier.pointerInput(Unit) {
                detectTapGestures { offset ->
                    val left = PAD_LEFT_DP * density
                    val right = size.width - PAD_RIGHT_DP * density
                    if (right <= left || valuesNow.size < NativeBmwDspValues.SIZE) return@detectTapGestures
                    val splits = CompressorSurfaceMath.splitFrequencies(valuesNow)
                    val band = (0 until CompressorSurfaceMath.BAND_COUNT).firstOrNull { b ->
                        val (lo, hi) = CompressorSurfaceMath.bandRange(b, splits)
                        offset.x >= xForFrequency(lo, left, right) && offset.x <= xForFrequency(hi, left, right)
                    }
                    if (band != null) currentTap?.invoke(band)
                }
            },
        ),
    ) {
        if (systemValues.size < NativeBmwDspValues.SIZE) return@ComposeCanvas
        val left = PAD_LEFT_DP * density
        val right = size.width - PAD_RIGHT_DP * density
        val top = PAD_TOP_DP * density
        val bottom = size.height - PAD_BOTTOM_DP * density
        if (right <= left || bottom <= top) return@ComposeCanvas
        val frame = spectrumTick.intValue // read in the draw phase -> redraws each spectrum tick
        val sampleRateHz = RootlessAudioProcessorService.nativeBmwPeqSampleRate()?.toDouble()
        val splits = if (sampleRateHz != null) {
            CompressorSurfaceMath.splitFrequencies(systemValues, sampleRateHz)
        } else {
            CompressorSurfaceMath.splitFrequencies(systemValues)
        }
        val mbcOn = systemValues[NativeBmwDspValues.INDEX_MBC_ENABLED] >= .5f
        // Read here, in the draw phase: a meter tick redraws the graph, nothing recomposes.
        val meter = mbcMeter()
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            drawBandRegions(nc, left, right, top, bottom, splits, bandFillPaints, splitLinePaint)
            drawGrid(nc, left, right, top, bottom, density, gridPaint, zeroPaint, labelPaint)
            drawSpectrum(nc, left, right, top, bottom, frame, scratch, dryStrokePaint, wetStrokePaint, boostFillPaint, cutFillPaint)
            drawThresholdLines(nc, systemValues, left, right, top, bottom, splits, thresholdPaint)
            if (mbcOn) {
                drawGainCurve(nc, meter, left, right, top, bottom, splits, scratch, gridPaint, gainCurvePaint, gainGlowPaint)
            }
            if (mbcOn) drawGainReductionBars(nc, systemValues, meter, left, right, top, bottom, density, splits, grBarPaint, grTrackPaint)
            drawBandReadouts(nc, systemValues, meter, left, right, top, density, splits, readoutPaint)
        }
    }
}

/** Reused `Path`s + per-step scratch arrays, mirroring `CompressorSurface`'s members. */
private class CompressorGraphScratch {
    val wetPath = Path()
    val dryPath = Path()
    val fillPath = Path()
    val gainPath = Path()
    val xs = FloatArray(SPECTRUM_STEPS + 1)
    val dryYs = FloatArray(SPECTRUM_STEPS + 1)
    val wetYs = FloatArray(SPECTRUM_STEPS + 1)
}

// --- drawing, 1:1 with CompressorSurface ---------------------------------------------------

private fun drawBandRegions(
    nc: Canvas,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    splits: DoubleArray,
    bandFillPaints: List<Paint>,
    splitLinePaint: Paint,
) {
    for (band in 0 until CompressorSurfaceMath.BAND_COUNT) {
        val (lowHz, highHz) = CompressorSurfaceMath.bandRange(band, splits)
        val x0 = xForFrequency(lowHz, left, right)
        val x1 = xForFrequency(highHz, left, right)
        val tint = BandTints[band]
        bandFillPaints[band].shader = LinearGradient(
            0f, top, 0f, bottom,
            ColorUtils.setAlphaComponent(tint, BAND_WASH_TOP_ALPHA),
            ColorUtils.setAlphaComponent(tint, BAND_WASH_BOTTOM_ALPHA),
            Shader.TileMode.CLAMP,
        )
        nc.drawRect(x0, top, x1, bottom, bandFillPaints[band])
    }
    for (hz in splits) {
        val x = xForFrequency(hz, left, right)
        nc.drawLine(x, top, x, bottom, splitLinePaint)
    }
}

private fun drawGrid(
    nc: Canvas,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    density: Float,
    gridPaint: Paint,
    zeroPaint: Paint,
    labelPaint: Paint,
) {
    for (db in CompressorSurfaceMath.GRID_DB) {
        val y = yForDb(db, top, bottom)
        nc.drawLine(left, y, right, y, if (db == 0.0) zeroPaint else gridPaint)
        nc.drawText("${db.toInt()}", 3f * density, y + 5f * density, labelPaint)
    }
    // Shrink the frequency labels to fit a narrow plot instead of letting them collide.
    val baseTextSize = labelPaint.textSize
    val xs = FloatArray(FreqScale.size) { xForFrequency(FreqScale[it], left, right) }
    val labels = Array(FreqScale.size) { FreqScale[it].prettyNumberFormat() }
    labelPaint.textSize = baseTextSize * graphLabelFitScale(
        minNeighbourSpacing(xs), labels.maxOf { labelPaint.measureText(it) }, gapPx = 3f * density,
    )
    for (i in FreqScale.indices) {
        nc.drawLine(xs[i], top, xs[i], bottom, gridPaint)
        nc.drawText(labels[i], xs[i] - labelPaint.measureText(labels[i]) / 2f, bottom + 19f * density, labelPaint)
    }
    labelPaint.textSize = baseTextSize
}

/** = `CompressorSurface.drawSpectrum` + `drawSpectrumDelta` + `fillDelta`. `tick` only forces the snapshot read to count. */
private fun drawSpectrum(
    nc: Canvas,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    @Suppress("UNUSED_PARAMETER") tick: Int,
    scratch: CompressorGraphScratch,
    dryStrokePaint: Paint,
    wetStrokePaint: Paint,
    boostFillPaint: Paint,
    cutFillPaint: Paint,
) {
    scratch.wetPath.rewind()
    scratch.dryPath.rewind()
    for (i in 0..SPECTRUM_STEPS) {
        val fraction = i / SPECTRUM_STEPS.toFloat()
        val freq = PeqGraphMath.fractionToFrequency(
            fraction, CompressorSurfaceMath.MIN_FREQUENCY, CompressorSurfaceMath.MAX_FREQUENCY,
        )
        val x = left + fraction * (right - left)
        val wetY = yForDb(SpectrumEngine.magnitudeDbAt(freq).toDouble(), top, bottom)
        val dryY = yForDb(SpectrumEngine.dryMagnitudeDbAt(freq).toDouble(), top, bottom)
        scratch.xs[i] = x
        scratch.wetYs[i] = wetY
        scratch.dryYs[i] = dryY
        if (i == 0) {
            scratch.wetPath.moveTo(x, wetY); scratch.dryPath.moveTo(x, dryY)
        } else {
            scratch.wetPath.lineTo(x, wetY); scratch.dryPath.lineTo(x, dryY)
        }
    }
    drawSpectrumDelta(nc, scratch, boostFillPaint, cutFillPaint)
    nc.drawPath(scratch.dryPath, dryStrokePaint)
    nc.drawPath(scratch.wetPath, wetStrokePaint)
}

/** Shades the gap between the dry and wet traces, green where wet sits louder, red where quieter. */
private fun drawSpectrumDelta(
    nc: Canvas,
    scratch: CompressorGraphScratch,
    boostFillPaint: Paint,
    cutFillPaint: Paint,
) {
    var start = 0
    var boost = scratch.wetYs[0] <= scratch.dryYs[0]
    for (i in 1..SPECTRUM_STEPS) {
        val isBoost = scratch.wetYs[i] <= scratch.dryYs[i]
        if (isBoost != boost) {
            fillDelta(nc, scratch, start, i, boost, boostFillPaint, cutFillPaint)
            start = i
            boost = isBoost
        }
    }
    fillDelta(nc, scratch, start, SPECTRUM_STEPS, boost, boostFillPaint, cutFillPaint)
}

private fun fillDelta(
    nc: Canvas,
    scratch: CompressorGraphScratch,
    from: Int,
    to: Int,
    boost: Boolean,
    boostFillPaint: Paint,
    cutFillPaint: Paint,
) {
    if (to <= from) return
    scratch.fillPath.rewind()
    scratch.fillPath.moveTo(scratch.xs[from], scratch.dryYs[from])
    for (i in from..to) scratch.fillPath.lineTo(scratch.xs[i], scratch.dryYs[i])
    for (i in to downTo from) scratch.fillPath.lineTo(scratch.xs[i], scratch.wetYs[i])
    scratch.fillPath.close()
    nc.drawPath(scratch.fillPath, if (boost) boostFillPaint else cutFillPaint)
}

private fun drawThresholdLines(
    nc: Canvas,
    values: FloatArray,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    splits: DoubleArray,
    thresholdPaint: Paint,
) {
    for (band in 0 until CompressorSurfaceMath.BAND_COUNT) {
        val enabled = values[NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_ENABLED)] >= .5f
        val thr = values[NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_THRESHOLD)].toDouble()
        val (lowHz, highHz) = CompressorSurfaceMath.bandRange(band, splits)
        val x0 = xForFrequency(lowHz, left, right).coerceAtLeast(left)
        val x1 = xForFrequency(highHz, left, right).coerceAtMost(right)
        val y = yForDb(thr, top, bottom)
        thresholdPaint.alpha = if (enabled) 210 else 70
        nc.drawLine(x0, y, x1, y, thresholdPaint)
    }
}

/**
 * = `CompressorSurface.drawGainCurve`: the applied gain reduction as a line at the 0 dB
 * reference that dips to `-GR` within each band, piecewise-flat per band with a steep step at
 * each crossover.
 */
private fun drawGainCurve(
    nc: Canvas,
    mbcMeter: FloatArray?,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    splits: DoubleArray,
    scratch: CompressorGraphScratch,
    gridPaint: Paint,
    gainCurvePaint: Paint,
    gainGlowPaint: Paint,
) {
    scratch.gainPath.rewind()
    var started = false
    for (i in 0..SPECTRUM_STEPS) {
        val fraction = i / SPECTRUM_STEPS.toFloat()
        val freq = PeqGraphMath.fractionToFrequency(
            fraction, CompressorSurfaceMath.MIN_FREQUENCY, CompressorSurfaceMath.MAX_FREQUENCY,
        )
        val band = CompressorSurfaceMath.bandForFrequency(freq, splits)
        val gr = mbcMeter?.getOrNull(band * 3 + 2) ?: 0f
        val x = left + fraction * (right - left)
        val y = yForDb(CompressorSurfaceMath.gainCurveDbForReduction(gr), top, bottom)
        if (!started) {
            scratch.gainPath.moveTo(x, y); started = true
        } else {
            scratch.gainPath.lineTo(x, y)
        }
    }
    val zeroY = yForDb(0.0, top, bottom)
    nc.drawLine(left, zeroY, right, zeroY, gridPaint)
    nc.drawPath(scratch.gainPath, gainGlowPaint)
    nc.drawPath(scratch.gainPath, gainCurvePaint)
}

private fun drawBandReadouts(
    nc: Canvas,
    values: FloatArray,
    mbcMeter: FloatArray?,
    left: Float,
    right: Float,
    top: Float,
    density: Float,
    splits: DoubleArray,
    readoutPaint: Paint,
) {
    val mbcOn = values[NativeBmwDspValues.INDEX_MBC_ENABLED] >= .5f
    for (band in 0 until CompressorSurfaceMath.BAND_COUNT) {
        val (lowHz, highHz) = CompressorSurfaceMath.bandRange(band, splits)
        val cx = (xForFrequency(lowHz, left, right) + xForFrequency(highHz, left, right)) / 2f
        val enabled = mbcOn &&
            values[NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_ENABLED)] >= .5f
        val gr = mbcMeter?.getOrNull(band * 3 + 2) ?: 0f
        val text = if (enabled) "B${band + 1}  ${"%.1f".format(gr)} dB" else "B${band + 1}  —"
        readoutPaint.color = if (enabled) BandTints[band] else Color.rgb(150, 152, 160)
        nc.drawText(text, cx, top + 17f * density, readoutPaint)
    }
}

/**
 * Each enabled band's live gain reduction as a bar hanging from the top of its region, in its
 * colour (full height = [GR_BAR_FULL_SCALE_DB]), so which band is working, and how hard, reads at
 * a glance.
 */
private fun drawGainReductionBars(
    nc: Canvas,
    values: FloatArray,
    mbcMeter: FloatArray?,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    density: Float,
    splits: DoubleArray,
    bar: Paint,
    track: Paint,
) {
    val barTop = top + 24f * density
    val maxH = (bottom - barTop) * 0.55f
    for (band in 0 until CompressorSurfaceMath.BAND_COUNT) {
        if (values[NativeBmwDspValues.mbcBandIndex(band, NativeBmwDspValues.MBC_FIELD_ENABLED)] < .5f) continue
        val (lowHz, highHz) = CompressorSurfaceMath.bandRange(band, splits)
        val x0 = xForFrequency(lowHz, left, right)
        val x1 = xForFrequency(highHz, left, right)
        val w = minOf(36f * density, (x1 - x0) * 0.5f)
        if (w < 4f * density) continue
        val cx = (x0 + x1) / 2f
        val r = 6f * density
        nc.drawRoundRect(cx - w / 2, barTop, cx + w / 2, barTop + maxH, r, r, track)
        val gr = (mbcMeter?.getOrNull(band * 3 + 2) ?: 0f).coerceIn(0f, GR_BAR_FULL_SCALE_DB)
        if (gr <= 0.05f) continue
        bar.color = ColorUtils.setAlphaComponent(BandTints[band], 220)
        nc.drawRoundRect(cx - w / 2, barTop, cx + w / 2, barTop + maxH * gr / GR_BAR_FULL_SCALE_DB, r, r, bar)
    }
}

private const val GR_BAR_FULL_SCALE_DB = 12f

// --- coordinate mapping, 1:1 with CompressorSurface.xForFrequency / yForDb -----------------

private fun xForFrequency(hz: Double, left: Float, right: Float): Float =
    left + CompressorSurfaceMath.frequencyToFraction(hz) * (right - left)

private fun yForDb(db: Double, top: Float, bottom: Float): Float =
    top + CompressorSurfaceMath.dbToFraction(db) * (bottom - top)

/** = `CompressorSurface.themeColor` (resolves a `?android:attr` colour). */
private fun themeColor(context: Context, attribute: Int): Int {
    val typedValue = TypedValue()
    context.theme.resolveAttribute(attribute, typedValue, true)
    return if (typedValue.resourceId != 0) {
        ContextCompat.getColor(context, typedValue.resourceId)
    } else {
        typedValue.data
    }
}

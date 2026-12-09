package app.siphondsp.compose.screens

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import android.util.TypedValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.core.content.ContextCompat
import app.siphondsp.compose.state.WhileVisibleEffect
import app.siphondsp.compose.state.GraphDbRangeState
import app.siphondsp.view.GraphDbRange
import app.siphondsp.audio.SpectrumEngine
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.compose.home.HomePalette
import app.siphondsp.compose.theme.BmwTheme
import app.siphondsp.dsp.AutoHeadroomCalculator
import app.siphondsp.dsp.BmwOutputChannel
import app.siphondsp.dsp.BmwResponseCalculator
import app.siphondsp.dsp.BmwResponseCurves
import app.siphondsp.dsp.bandalign.MeasuredLowMid
import app.siphondsp.dsp.HouseCurve
import app.siphondsp.dsp.CarBaseline
import app.siphondsp.dsp.BmwSignalChain
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ThreeWayCrossover
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Compose port of [app.siphondsp.fragment.NativeBmwDspResponseView] -- the read-only "unified
 * live BMW DSP response" preview (Full-Range PEQ/preamp + headroom + low/mid crossover branches +
 * branch PEQ/gain/delay/polarity + complex summation + tilt + post gain, with a live spectrum
 * behind it). No nodes, no tap interaction.
 *
 * Drawing is kept 1:1 with `NativeBmwDspResponseView.onDraw` / `drawGrid` / `drawLegend` /
 * `drawSpectrum` / `drawResponse`. Two Compose-side differences, both deliberate:
 *  - the response curves are computed in a `remember` keyed on the DSP values, not re-run on
 *    every spectrum frame the way the View's `drawResponse` does (curves don't depend on the
 *    spectrum);
 *  - a dashed crossover-Hz marker is added at the Lowpass / Highpass corner frequencies -- the
 *    View has none, but this graph now lives on the Crossovers page where it earns its place
 *    (`CrossoverHandoffSurface` drew the same markers).
 *
 * Colours: the View resolves `lowPaint`/`midPaint`/`sumPaint` from the Android theme attrs
 * `colorAccent` / `textColorLink` / `textColorPrimary`. Here we use the already-resolved
 * appearance directly -- [BmwTheme.colors] `sliderLowBand` / `midBandYellow` / white -- and keep
 * the theme-attr lookup only for the grid/label/spectrum/marker greys (`textColorSecondary`) and
 * the legend text (`textColorPrimary`).
 *
 * `docs/ANALYZER_VISUAL_SPEC.md` polish applied on top of the 1:1 port:
 *  - §1 the summed curve drawn as a plain, sharp line (no blur glow: it read as a soft halo and was
 *    the heaviest thing in each spectrum frame);
 *  - §2 gradient area fill under the summed magnitude curve, fading to nothing at the 0 dB line
 *    (MAGNITUDE / MAGNITUDE_PHASE only -- a fill under a wrapped phase or a group-delay curve
 *    is meaningless);
 *  - §4 grid hierarchy: the 0 line is brightest, the 100 Hz / 1 k / 10 k octave verticals are
 *    mid, every other gridline recedes.
 * The live spectrum is third-octave bars ([GraphSpectrumBars], the front page's style, shared with
 * the PEQ graph) at [SPECTRUM_ALPHA], drawn behind the curves in only two of the four modes, so it
 * never reads as a competing element.
 *
 * 2026-10-01 restyle to match the redesigned PEQ graph: the whole graph sits on [graphPanel]; in
 * the magnitude modes the Low / Mid / High branches are soft washes under their curves instead of
 * plain lines, and the sum is drawn per channel -- L neon purple, R neon green, solid, with a glow
 * -- instead of one white L/R average with a white area fill. The crossover markers are faint solid
 * lines (no dashes). Phase and group delay keep their curves.
 *
 * When a crossover, filter or preset changes, the magnitude curves (the L / R sums and the band
 * washes) spring from the shape last drawn to the new one over about 250 ms ([MagnitudeMorph]),
 * read only while drawing. Phase and group delay switch straight to the new curves.
 */
enum class CrossoverGraphMode { MAGNITUDE, PHASE, MAGNITUDE_PHASE, GROUP_DELAY, ALIGN }

/** Which channels the crossover graph draws. */
enum class GraphChannels(val label: String) { BOTH("L+R"), LEFT("L"), RIGHT("R") }

/**
 * What the crossover graph shows beyond its mode, shared by every crossover page (so turning a
 * page keeps it) and kept while the app runs: the channels, and which band lines PHASE draws
 * under the sums -- none by default, so the view opens on just the two sum lines.
 */
internal object CrossoverGraphView {
    var channels by mutableStateOf(GraphChannels.BOTH)
    var lowPhase by mutableStateOf(false)
    var midPhase by mutableStateOf(false)
    var highPhase by mutableStateOf(false)
}

// --- geometry / constants, 1:1 with NativeBmwDspResponseView ---------------------------------
private const val PAD_LEFT_DP = 42f
private const val PAD_RIGHT_DP = 12f
private const val PAD_TOP_DP = 8f
private const val PAD_BOTTOM_DP = 28f
private const val LABEL_TEXT_SP = 14f
private const val LEGEND_TEXT_SP = 14f
private const val MARKER_TEXT_SP = 13f
private const val POINT_COUNT = 192
private const val SAMPLE_RATE = 48_000.0
// The live spectrum bars' opacity: behind the curves, not competing with them.
private const val SPECTRUM_ALPHA = 110
private const val SPECTRUM_TICK_MS = 33L

private val PhaseGridLines = floatArrayOf(180f, 90f, 0f, -90f, -180f)
/** ALIGN draws a phase difference only where Low and Mid are both within this of each other. */
private const val ALIGN_OVERLAP_DB = 15.0
/** Below this a band counts as silent (a muted branch reads as the calculator's -120 dB floor). */
private const val ALIGN_SILENT_DB = -100.0

/**
 * The group-delay view's y axis, fitted to the curves shown: [min]..[max] ms with [gridLines] on
 * whole steps. A correction IR mostly moves delay below 0 (it takes out the bass's lag), so a
 * fixed floor would cut off the very thing it does.
 */
internal class GroupDelayAxis(val min: Float, val max: Float, val gridLines: FloatArray)

/**
 * Fits [GroupDelayAxis] to the finite values of [curves], with a little room, inside
 * [GROUP_DELAY_FLOOR_MS]..[GROUP_DELAY_CEILING_MS] (past those a spike near a notch or the band
 * edge is clipped rather than squashing the rest) and at least [GROUP_DELAY_MIN_SPAN_MS] tall. The
 * ends snap to the grid step, and 0 ms is always on the axis.
 */
internal fun groupDelayAxis(curves: List<DoubleArray>): GroupDelayAxis {
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    for (c in curves) for (v in c) if (v.isFinite()) { if (v < lo) lo = v; if (v > hi) hi = v }
    if (lo > hi) { lo = 0.0; hi = 0.0 }
    lo = (minOf(lo, 0.0) - GROUP_DELAY_PAD_MS).coerceIn(GROUP_DELAY_FLOOR_MS, 0.0)
    hi = (maxOf(hi, 0.0) + GROUP_DELAY_PAD_MS).coerceIn(0.0, GROUP_DELAY_CEILING_MS)
    if (hi - lo < GROUP_DELAY_MIN_SPAN_MS) {
        // Grow upward first: delay is mostly positive without an IR.
        hi = (lo + GROUP_DELAY_MIN_SPAN_MS).coerceAtMost(GROUP_DELAY_CEILING_MS)
        lo = hi - GROUP_DELAY_MIN_SPAN_MS
    }
    val span = hi - lo
    val step = when {
        span <= 6.0 -> 1.0
        span <= 15.0 -> 2.0
        else -> 5.0
    }
    lo = (floor(lo / step) * step).coerceAtLeast(floor(GROUP_DELAY_FLOOR_MS / step) * step)
    hi = (ceil(hi / step) * step).coerceAtMost(ceil(GROUP_DELAY_CEILING_MS / step) * step)
    val lines = ArrayList<Float>()
    var g = hi
    while (g >= lo - 1e-9) { lines += g.toFloat(); g -= step }
    return GroupDelayAxis(lo.toFloat(), hi.toFloat(), lines.toFloatArray())
}

private const val GROUP_DELAY_FLOOR_MS = -20.0
private const val GROUP_DELAY_CEILING_MS = 10.0
private const val GROUP_DELAY_MIN_SPAN_MS = 4.0
private const val GROUP_DELAY_PAD_MS = 0.5
private val FreqGridLines =
    floatArrayOf(20f, 50f, 100f, 200f, 500f, 1000f, 2000f, 5000f, 10000f, 20000f)

// ANALYZER_VISUAL_SPEC.md polish
private const val BAND_WASH_ALPHA = 41   // band area wash at the top of the plot, -> 0 at the bottom
private const val BAND_EDGE_ALPHA = 90   // the band's own curve, as the wash's outline
private const val GRID_BASE_ALPHA = 42   // §4: everything that isn't a reference line recedes
private const val GRID_OCTAVE_ALPHA = 78 // §4: 100 Hz / 1 k / 10 k slightly brighter
private const val GRID_ZERO_ALPHA = 122  // §4: the 0 line is the brightest
private val OctaveFreqs = setOf(100f, 1000f, 10000f)

private fun CrossoverGraphMode.showsSpectrum() =
    this == CrossoverGraphMode.MAGNITUDE || this == CrossoverGraphMode.MAGNITUDE_PHASE

@Composable
fun CrossoverResponseGraph(
    mode: CrossoverGraphMode,
    systemValues: FloatArray,
    peqState: BmwPeqState,
    modifier: Modifier = Modifier,
    showSpectrum: Boolean = true,
    /** The car measured flat, added to every magnitude curve so they show what you'll hear (as on the PEQ graph). */
    carBaseline: CarBaseline? = null,
    /** The target to compare against, dashed, aligned to the curves as the PEQ graph aligns it. */
    houseCurve: HouseCurve? = null,
    /** The car's measured Low + Mid sum (REW, re-timed for today's delays) on the graph's axis, or null. */
    measured: ((frequencies: DoubleArray, side: BmwOutputChannel) -> MeasuredLowMid.Result?)? = null,
    /** The split whose markers stand out: 0 = Low / Mid, 1 = Mid / High, -1 = none. */
    highlightSplit: Int = -1,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val lowArgb = BmwTheme.colors.sliderLowBand.toArgb()
    val midArgb = BmwTheme.colors.midBandYellow.toArgb()
    val highArgb = BmwTheme.colors.highBandPink.toArgb()
    val sumArgb = android.graphics.Color.WHITE
    val gridArgb = remember(context) { themeColor(context, android.R.attr.textColorSecondary) }
    val legendArgb = remember(context) { themeColor(context, android.R.attr.textColorPrimary) }

    // Paints built in the same apply-order the View uses (alpha set, then colour). setColor()
    // overwrites the alpha channel, so this reproduces the View's final Paint state exactly
    // whatever alpha the resolved theme colour carries.
    // §4 grid hierarchy: three weights off the same grey. Base is dimmer than the View's so the
    // brightened reference lines actually read as emphasised. `alpha` is set AFTER `color` here
    // (unlike the 1:1 paints) precisely so it is not overwritten.
    val gridPaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = density
            color = gridArgb
            alpha = GRID_BASE_ALPHA
        }
    }
    val gridOctavePaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = density
            color = gridArgb
            alpha = GRID_OCTAVE_ALPHA
        }
    }
    val gridZeroPaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            color = gridArgb
            alpha = GRID_ZERO_ALPHA
        }
    }
    val labelPaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textSize = LABEL_TEXT_SP * density
            color = gridArgb
        }
    }
    val legendPaint = remember(density, legendArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textSize = LEGEND_TEXT_SP * density
            color = legendArgb
        }
    }
    // The View draws the "LOW" / "MID" legend words with the same STROKE paints it draws the
    // curves with (2.1dp stroke, alpha 180) -- reproduced here for 1:1.
    val lowPaint = remember(density, lowArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            alpha = 180
            color = lowArgb
        }
    }
    val midPaint = remember(density, midArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            alpha = 180
            color = midArgb
        }
    }
    val highPaint = remember(density, highArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            alpha = 180
            color = highArgb
        }
    }
    // The sum per channel (every mode): L neon purple, R neon green, plain sharp lines.
    val leftPaint = remember(density) { channelCurvePaint(density, LeftChannelColor) }
    val rightPaint = remember(density) { channelCurvePaint(density, RightChannelColor) }
    // Band areas: a wash under each branch curve (shader set per band) and its outline.
    val bandWashPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val bandEdgePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
    }
    val phasePaint = remember(density, sumArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
            color = sumArgb
        }
    }
    // Per-channel phase: R's branch lines dashed (L solid), and the phase overlay in the channel
    // colours -- L and R are never averaged (see drawResponse).
    val rightPhasePaints = remember(density, lowArgb, midArgb, highArgb) {
        RightPhasePaints(dashedCopy(lowPaint, density), dashedCopy(midPaint, density), dashedCopy(highPaint, density))
    }
    val phaseOverlayLeft = remember(density) { Paint(phasePaint).apply { color = LeftChannelColor } }
    val phaseOverlayRight = remember(density) { Paint(phasePaint).apply { color = RightChannelColor } }
    val spectrumBars = remember { GraphSpectrumBars() }
    val spectrumSignalArgb = BmwTheme.colors.sliderHeadroom.toArgb()
    val markerPaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = density
            color = gridArgb
            alpha = 70 // after color: a faint solid line, not a dashed one
        }
    }
    val markerLabelPaint = remember(density, gridArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textSize = MARKER_TEXT_SP * density
            alpha = 150
            color = gridArgb
        }
    }

    val overlays = remember(density) { OverlayPaints(density) }
    // Response curves -- same shared engine the View and the full PEQ visualiser use. Recomputed
    // only when the DSP values / PEQ snapshot change (not per spectrum frame).
    val calculator = remember { BmwResponseCalculator(pointCount = POINT_COUNT) }
    // With automatic headroom on, drawn at the computed headroom, as the engine runs it.
    val autoHeadroom = remember { AutoHeadroomCalculator() }
    val curves = remember { BmwResponseCurves(POINT_COUNT) }
    val valuesKey = ValuesKey(systemValues)
    val morph = remember { MagnitudeMorph(POINT_COUNT) }
    // The convolver IR in the sum, when the graph preference asks for it (nothing while it is off
    // or no IR is running).
    val convolverGrid = remember { responseGrid(POINT_COUNT, SAMPLE_RATE, 20.0, 20_000.0) }
    val convolver = rememberConvolverResponse(rememberShowConvolverInGraphs(), convolverGrid)
    val generation = remember(valuesKey, peqState, convolver, carBaseline) {
        if (systemValues.size == BmwSignalChain.VALUE_COUNT) {
            morph.freeze()
            calculator.configureAxis(SAMPLE_RATE, 20.0, 20_000.0)
            calculator.convolver = convolver
            calculator.invalidateAll()
            calculator.compute(autoHeadroom.effectiveValues(systemValues, peqState, SAMPLE_RATE), peqState, curves)
            // The car itself: magnitude only (its phase stays modelled), as the PEQ graph adds it.
            carBaseline?.applyTo(curves)
            // Only new curves start a morph. (Like the compute itself, this runs while composing; a
            // discarded composition just freezes the same on-screen shape again.)
            morph.generation++
        }
        morph.generation
    }
    // Reads the imported files (state) during composition, so a new import redraws it. The side
    // follows the graph's channel toggle (Left unless only Right is showing).
    val measuredSide = if (CrossoverGraphView.channels == GraphChannels.RIGHT) BmwOutputChannel.RIGHT else BmwOutputChannel.LEFT
    val measuredResult = measured?.invoke(curves.frequencies, measuredSide)
    // Where the measured line sits on the modelled sum; null when it can't be levelled (too little
    // overlap), and then neither the line nor its legend is shown.
    val measuredOffset = measuredResult?.let { measuredLevelOffset(curves, it, measuredSide) }
    // Runs from generation - 1 to generation for each new set of curves; until it starts, the
    // morph sits at the shape last drawn (see the draw below).
    val morphClock = remember { Animatable(0f) }
    LaunchedEffect(generation) {
        morphClock.snapTo(generation - 1f)
        morph.started = generation
        morphClock.animateTo(generation.toFloat(), MorphSpring)
    }

    // Live spectrum poll, scoped to composition and to the modes that draw it. Acquire/release
    // bracket SpectrumEngine; the tick is read only in the draw phase so it never recomposes.
    val spectrumActive = showSpectrum && mode.showsSpectrum()
    val spectrumTick = remember { mutableIntStateOf(0) }
    WhileVisibleEffect(spectrumActive) {
        if (!spectrumActive) return@WhileVisibleEffect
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

    // The dB axis: the user's fixed choice, shared with every response graph (see GraphDbRange).
    // The overlay's chip shows [dbRange]; the draw reads the live state itself, so a change
    // redraws the canvas from its draw phase.
    val dbRange = GraphDbRangeState.current()
    val rangeContext = LocalContext.current
    val view = CrossoverGraphView
    val showLeft = view.channels != GraphChannels.RIGHT
    val showRight = view.channels != GraphChannels.LEFT
    val bandLines = BandLines(view.lowPhase, view.midPhase, view.highPhase)
    // While the spectrum runs, everything else is drawn once into two layers and reused each tick
    // (see GraphLayerCache). Every input of those layers read while composing is read here, so any
    // recomposition is what marks them stale; the draw-phase ones go in the draw's key.
    val layers = remember { GraphLayerCache() }
    SideEffect { layers.invalidate() }
    DisposableEffect(layers) { onDispose { layers.recycle() } }
    Box(modifier) {
    ComposeCanvas(Modifier.fillMaxSize().graphPanel()) {
        val left = PAD_LEFT_DP * density
        val right = size.width - PAD_RIGHT_DP * density
        val top = PAD_TOP_DP * density
        val bottom = size.height - PAD_BOTTOM_DP * density
        if (right <= left || bottom <= top) return@ComposeCanvas
        val frame = spectrumTick.intValue // read in the draw phase -> redraws each spectrum tick
        val axis = DbAxis(GraphDbRangeState.read(rangeContext)) // likewise: a range change redraws
        // Before this generation's spring starts, the clock may still hold the last one's overshoot.
        val morphT = if (morph.started == generation) (morphClock.value - (generation - 1)).coerceAtLeast(0f) else 0f
        morph.blend(curves, morphT, generation)
        val spectrumOn = showSpectrum && mode.showsSpectrum()
        // Fitted to the channels shown, so hiding one rescales to the other.
        val delayAxis = if (mode == CrossoverGraphMode.GROUP_DELAY) {
            groupDelayAxis(listOfNotNull(
                curves.groupDelayMsFor(BmwOutputChannel.LEFT).takeIf { showLeft },
                curves.groupDelayMsFor(BmwOutputChannel.RIGHT).takeIf { showRight },
            ))
        } else null
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            val toY: (Float) -> Float = when (mode) {
                CrossoverGraphMode.MAGNITUDE, CrossoverGraphMode.MAGNITUDE_PHASE ->
                    { v -> dbToY(v, axis, top, bottom) }
                CrossoverGraphMode.PHASE, CrossoverGraphMode.ALIGN -> { v -> valueToY(v, -180f, 180f, top, bottom) }
                CrossoverGraphMode.GROUP_DELAY -> { v -> valueToY(v, delayAxis!!.min, delayAxis.max, top, bottom) }
            }
            val gridLines = when (mode) {
                CrossoverGraphMode.MAGNITUDE, CrossoverGraphMode.MAGNITUDE_PHASE -> axis.gridLines
                CrossoverGraphMode.PHASE, CrossoverGraphMode.ALIGN -> PhaseGridLines
                CrossoverGraphMode.GROUP_DELAY -> delayAxis!!.gridLines
            }
            // Under the spectrum: the mode's key line, the grid and the crossover markers.
            val drawBehind: (Canvas) -> Unit = { c ->
                if (mode == CrossoverGraphMode.MAGNITUDE_PHASE) drawBothModeKey(c, left, top, density, legendPaint)
                if (mode == CrossoverGraphMode.ALIGN) drawAlignKey(c, left, top, density, legendPaint)
                drawGrid(
                    c, left, right, top, bottom, density, gridLines,
                    gridPaint, gridOctavePaint, gridZeroPaint, labelPaint, toY,
                )
                drawCrossoverMarkers(c, systemValues, left, right, top, bottom, density, markerPaint, markerLabelPaint, highlightSplit, overlays)
            }
            val spectrum: (Canvas) -> Unit = { c ->
                spectrumBars.draw(
                    c, frame, top, bottom, spectrumSignalArgb, HomePalette.MeterHot.toArgb(), SPECTRUM_ALPHA, density,
                    minHz = 20.0,
                    maxHz = 20000.0,
                    xForHz = { hz -> left + (log10(hz / 20.0) / 3.0).toFloat() * (right - left) },
                    yForDb = { db ->
                        // The spectrum fills the plot whatever the dB range: it isn't a curve on it.
                        dbToY(
                            (db - SpectrumEngine.FLOOR_DB) / (SpectrumEngine.CEILING_DB - SpectrumEngine.FLOOR_DB) *
                                (axis.top - axis.bottom) + axis.bottom,
                            axis, top, bottom,
                        )
                    },
                )
            }
            // Over the spectrum: the band areas, the curves and the system overlays.
            val drawFront: (Canvas) -> Unit = { c ->
                if (mode == CrossoverGraphMode.MAGNITUDE || mode == CrossoverGraphMode.MAGNITUDE_PHASE) {
                    drawBandAreas(c, curves, morph, axis, left, right, top, bottom, intArrayOf(lowArgb, midArgb, highArgb), bandWashPaint, bandEdgePaint, view.channels)
                }
                drawResponse(
                    c, mode, curves, morph, axis, left, right, top, bottom, lowPaint, midPaint, highPaint,
                    ChannelPaints(leftPaint, rightPaint),
                    rightPhasePaints, phaseOverlayLeft, phaseOverlayRight,
                    showLeft, showRight, bandLines, delayAxis,
                )
                if (mode == CrossoverGraphMode.MAGNITUDE || mode == CrossoverGraphMode.MAGNITUDE_PHASE) {
                    drawSystemOverlays(
                        c, curves, axis, left, right, top, bottom, overlays, carBaseline, houseCurve,
                        measuredResult?.takeIf { measuredOffset != null }, measuredOffset ?: 0.0, showLeft, showRight,
                    )
                }
            }
            // The draw-phase inputs of the layers: the size, the dB range, the delay axis and where
            // the morph is (it moves every frame only while new curves spring in).
            val key = (((((size.width.toLong() * 31 + size.height.toLong()) * 31 + axis.top.toBits()) * 31 +
                axis.bottom.toBits()) * 31 + morphT.toBits()) * 31 + (delayAxis?.min?.toBits() ?: 0)) * 31 +
                (delayAxis?.max?.toBits() ?: 0)
            val cached = spectrumOn &&
                layers.draw(nc, size.width.toInt(), size.height.toInt(), key, drawBehind, drawFront, spectrum)
            if (!cached) {
                // No spectrum ticking (nothing redraws but a change), or no memory for the layers.
                if (!spectrumOn) layers.recycle()
                drawBehind(nc)
                if (spectrumOn) spectrum(nc)
                drawFront(nc)
            }
        }
    }
    GraphOverlay(mode, curves.highBranchActive, lowArgb, midArgb, highArgb, dbRange)
    if (mode == CrossoverGraphMode.MAGNITUDE || mode == CrossoverGraphMode.MAGNITUDE_PHASE) {
        SystemLegend(carBaseline != null, houseCurve != null, measuredResult?.takeIf { measuredOffset != null }, measuredSide)
    }
    }
}

/**
 * The graph's own toggles: the channels (every mode) at the top right and, in PHASE, which band
 * lines to draw at the bottom left, so the two groups never share a row (on a narrow phone graph
 * they'd overlap). Tappable and reachable with the iDrive knob.
 */
@Composable
private fun GraphOverlay(
    mode: CrossoverGraphMode,
    highActive: Boolean,
    lowArgb: Int,
    midArgb: Int,
    highArgb: Int,
    dbRange: GraphDbRange,
) {
    val context = LocalContext.current
    val view = CrossoverGraphView
    Box(Modifier.fillMaxSize().padding(start = PAD_LEFT_DP.dp, end = PAD_RIGHT_DP.dp, bottom = PAD_BOTTOM_DP.dp)) {
        if (mode == CrossoverGraphMode.PHASE) {
            Row(Modifier.align(Alignment.BottomStart), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GraphChip("LOW", view.lowPhase, ComposeColor(lowArgb)) { view.lowPhase = !view.lowPhase }
                GraphChip("MID", view.midPhase, ComposeColor(midArgb)) { view.midPhase = !view.midPhase }
                if (highActive) GraphChip("HIGH", view.highPhase, ComposeColor(highArgb)) { view.highPhase = !view.highPhase }
            }
        }
        if (mode == CrossoverGraphMode.MAGNITUDE || mode == CrossoverGraphMode.MAGNITUDE_PHASE) {
            // The dB axis, stepped through the fixed ranges on each tap (or knob press); saved and
            // shared with every response graph, including the PEQ graph's ⋮ "dB range".
            Row(Modifier.align(Alignment.BottomStart)) {
                GraphChip(dbRange.label, on = true, tint = ComposeColor.White) {
                    val ranges = GraphDbRange.entries
                    GraphDbRangeState.set(context, ranges[(dbRange.ordinal + 1) % ranges.size])
                }
            }
        }
        Row(Modifier.align(Alignment.TopEnd), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (option in GraphChannels.entries) {
                val tint = when (option) {
                    GraphChannels.LEFT -> ComposeColor(LeftChannelColor)
                    GraphChannels.RIGHT -> ComposeColor(RightChannelColor)
                    GraphChannels.BOTH -> ComposeColor.White
                }
                GraphChip(option.label, view.channels == option, tint) { view.channels = option }
            }
        }
    }
}

/** A small toggle whose tap target is the full 48dp tall (the pill drawn inside stays small). */
@Composable
private fun GraphChip(text: String, on: Boolean, tint: ComposeColor, onClick: () -> Unit) {
    // Shared with the pill's focus ring, so the iDrive knob shows which chip it's on.
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .height(48.dp)
            .clickable(interactionSource = interactionSource, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
    Box(
        Modifier
            .bmwFocusRing(interactionSource, cornerRadius = 10.dp)
            .background(ComposeColor.Black.copy(alpha = if (on) 0.75f else 0.55f), RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (on) tint else tint.copy(alpha = 0.4f),
            fontSize = 12.sp,
            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
        )
    }
    }
}

/** Which band phase lines PHASE draws under the sums. */
private class BandLines(val low: Boolean, val mid: Boolean, val high: Boolean)

// --- drawing, 1:1 with NativeBmwDspResponseView ---------------------------------------------

private fun drawGrid(
    nc: Canvas,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    density: Float,
    lines: FloatArray,
    gridPaint: Paint,
    octavePaint: Paint,
    zeroPaint: Paint,
    labelPaint: Paint,
    valueToY: (Float) -> Float,
) {
    lines.forEach { value ->
        val y = valueToY(value)
        nc.drawLine(left, y, right, y, if (value == 0f) zeroPaint else gridPaint)
        nc.drawText(value.toInt().toString(), 5f * density, y + 4f * density, labelPaint)
    }
    // Shrink the frequency labels to fit a narrow plot instead of letting them collide.
    val baseTextSize = labelPaint.textSize
    val freqs = FreqGridLines.toList()
    val xs = FloatArray(freqs.size) { frequencyToX(freqs[it], left, right) }
    val labels = Array(freqs.size) {
        val f = freqs[it]
        if (f >= 1000f) "${(f / 1000f).toInt()}k" else f.toInt().toString()
    }
    labelPaint.textSize = baseTextSize * graphLabelFitScale(
        minNeighbourSpacing(xs), labels.maxOf { labelPaint.measureText(it) }, gapPx = 3f * density,
    )
    freqs.forEachIndexed { i, frequency ->
        nc.drawLine(xs[i], top, xs[i], bottom, if (frequency in OctaveFreqs) octavePaint else gridPaint)
        nc.drawText(labels[i], xs[i] - labelPaint.measureText(labels[i]) / 2f, bottom + 18f * density, labelPaint)
    }
    labelPaint.textSize = baseTextSize
}

/**
 * BOTH overlays two curve types on one plot; this line is the only place that says which is which.
 * (The old LOW / MID colour key above the plot is gone -- the Lowpass / Highpass rows below are
 * already tinted to the same colours.)
 */
private fun drawBothModeKey(nc: Canvas, left: Float, top: Float, density: Float, legendPaint: Paint) {
    nc.drawText("SOLID = MAGNITUDE, DASHED = PHASE", left + 8f * density, top + 14f * density, legendPaint)
}

/** ALIGN's one line of explanation, under the overlay's toggles. */
private fun drawAlignKey(nc: Canvas, left: Float, top: Float, density: Float, legendPaint: Paint) {
    nc.drawText("LOW−MID  0 = ADD  ±180 = CANCEL", left + 8f * density, top + 58f * density, legendPaint)
}

/**
 * = `NativeBmwDspResponseView.drawResponse` (Low / Mid / Sum, per display mode, plus the 3-way
 * High branch whenever it's audible), plus
 * ANALYZER_VISUAL_SPEC §1: each channel's sum is stroked over its blurred glow, L and R apiece
 * (never averaged), while the low/mid branch curves stay plain.
 */
private fun drawResponse(
    nc: Canvas,
    mode: CrossoverGraphMode,
    curves: BmwResponseCurves,
    morph: MagnitudeMorph,
    axis: DbAxis,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    lowPaint: Paint,
    midPaint: Paint,
    highPaint: Paint,
    channels: ChannelPaints,
    rightPhase: RightPhasePaints,
    phaseOverlayLeft: Paint,
    phaseOverlayRight: Paint,
    showLeft: Boolean,
    showRight: Boolean,
    bands: BandLines,
    delayAxis: GroupDelayAxis?,
) {
    val lastIndex = POINT_COUNT - 1
    fun pathFor(sample: (Int) -> Float): Path = Path().apply {
        for (i in 0 until POINT_COUNT) {
            val x = left + (i.toFloat() / lastIndex) * (right - left)
            val y = sample(i)
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }
    // Magnitude modes: the sum per channel, L purple / R green. The branches
    // are drawn by drawBandAreas, so no branch lines here.
    fun strokeChannelSums() {
        val leftSum = morph.shown[MagnitudeMorph.SUM_L]
        val rightSum = morph.shown[MagnitudeMorph.SUM_R]
        val leftPath = pathFor { i -> dbToY(axis.clip(leftSum[i]), axis, top, bottom) }
        val rightPath = pathFor { i -> dbToY(axis.clip(rightSum[i]), axis, top, bottom) }
        if (showRight) {
            nc.drawPath(rightPath, channels.right)
        }
        if (showLeft) {
            nc.drawPath(leftPath, channels.left)
        }
    }
    // A channel's sum, if that channel is shown.
    fun strokeSum(path: Path, isLeft: Boolean) {
        if (isLeft && !showLeft || !isLeft && !showRight) return
        nc.drawPath(path, if (isLeft) channels.left else channels.right)
    }
    val l = BmwOutputChannel.LEFT
    val r = BmwOutputChannel.RIGHT
    // High is silent (highXoPass / muted) unless 3-way is on; a silent branch would otherwise
    // draw as a flat line pinned to the -24 dB floor.
    val drawHigh = curves.highBranchActive
    when (mode) {
        CrossoverGraphMode.MAGNITUDE -> strokeChannelSums()
        // Phase is drawn per channel, never as an L/R average: it wraps at +-180, so the mean of
        // +179 and -179 reads 0, and where the sides genuinely differ (their own delays or
        // polarity, as Band Align sets) an average is a curve neither channel has.
        CrossoverGraphMode.PHASE -> {
            fun phasePath(rad: DoubleArray) = pathFor { i -> valueToY(deg(rad[i]), -180f, 180f, top, bottom) }
            // A band's phase only where the band plays (see BandPhaseFade): full strength within
            // 15 dB of its passband, fading out by 20 dB, nothing beyond. Runs of one strength are
            // one path, so a dashed line keeps its dashes through them.
            fun fadedPhase(db: DoubleArray, rad: DoubleArray, paint: Paint) {
                val points = minOf(db.size, rad.size, POINT_COUNT)
                if (points < 2) return
                val strengths = BandPhaseFade.segmentStrengths(if (db.size == points) db else db.copyOf(points))
                fun x(i: Int) = left + (i.toFloat() / lastIndex) * (right - left)
                fun y(i: Int) = valueToY(deg(rad[i]), -180f, 180f, top, bottom)
                val baseAlpha = paint.alpha
                var i = 0
                while (i < strengths.size) {
                    val strength = strengths[i]
                    if (strength <= 0f) {
                        i++
                        continue
                    }
                    val path = Path().apply { moveTo(x(i), y(i)) }
                    var j = i
                    while (j < strengths.size && strengths[j] == strength) {
                        path.lineTo(x(j + 1), y(j + 1))
                        j++
                    }
                    paint.alpha = (baseAlpha * strength).roundToInt()
                    nc.drawPath(path, paint)
                    i = j
                }
                paint.alpha = baseAlpha
            }
            // Band lines only when switched on (the overlay's LOW / MID / HIGH), each per shown
            // channel, each faded by its own channel's magnitude.
            fun bandLines(
                on: Boolean,
                lDb: DoubleArray, lRad: DoubleArray,
                rDb: DoubleArray, rRad: DoubleArray,
                leftPaint: Paint, rightPaint: Paint,
            ) {
                if (!on) return
                if (showLeft) fadedPhase(lDb, lRad, leftPaint)
                if (showRight) fadedPhase(rDb, rRad, rightPaint)
            }
            bandLines(
                bands.low,
                curves.lowBranchDbFor(l), curves.lowBranchPhaseFor(l),
                curves.lowBranchDbFor(r), curves.lowBranchPhaseFor(r),
                lowPaint, rightPhase.low,
            )
            bandLines(
                bands.mid,
                curves.midBranchDbFor(l), curves.midBranchPhaseFor(l),
                curves.midBranchDbFor(r), curves.midBranchPhaseFor(r),
                midPaint, rightPhase.mid,
            )
            if (drawHigh) bandLines(
                bands.high,
                curves.highBranchDbFor(l), curves.highBranchPhaseFor(l),
                curves.highBranchDbFor(r), curves.highBranchPhaseFor(r),
                highPaint, rightPhase.high,
            )
            // The sum: always drawn in full.
            strokeSum(phasePath(curves.sumPhaseFor(r)), isLeft = false)
            strokeSum(phasePath(curves.sumPhaseFor(l)), isLeft = true)
        }
        CrossoverGraphMode.MAGNITUDE_PHASE -> {
            strokeChannelSums()
            if (showRight) nc.drawPath(pathFor { i -> valueToY(deg(curves.sumPhaseFor(r)[i]), -180f, 180f, top, bottom) }, phaseOverlayRight)
            if (showLeft) nc.drawPath(pathFor { i -> valueToY(deg(curves.sumPhaseFor(l)[i]), -180f, 180f, top, bottom) }, phaseOverlayLeft)
        }
        CrossoverGraphMode.GROUP_DELAY -> {
            // Per channel too: an average would hide the very L/R difference this view is for.
            val lo = delayAxis!!.min
            val hi = delayAxis.max
            fun delayPath(ms: DoubleArray) = pathFor { i -> valueToY(ms[i].toFloat().coerceIn(lo, hi), lo, hi, top, bottom) }
            strokeSum(delayPath(curves.groupDelayMsFor(r)), isLeft = false)
            strokeSum(delayPath(curves.groupDelayMsFor(l)), isLeft = true)
        }
        CrossoverGraphMode.ALIGN -> {
            // Each side's Low phase minus its Mid phase, through the crossover: 0 where the two add
            // in step, +-180 where they cancel. Drawn only where both bands play (within
            // ALIGN_OVERLAP_DB of each other) -- elsewhere one is silent and the angle means nothing.
            for (ch in listOf(r, l)) {
                if (ch == l && !showLeft || ch == r && !showRight) continue
                val lowDb = curves.lowBranchDbFor(ch)
                val midDb = curves.midBranchDbFor(ch)
                val lowPh = curves.lowBranchPhaseFor(ch)
                val midPh = curves.midBranchPhaseFor(ch)
                val path = Path()
                var penDown = false
                var lastDeg = 0f
                for (i in 0 until POINT_COUNT) {
                    // A muted or silent band reads as the calculator's -120 dB floor with a 0 phase; it
                    // has no phase to compare, so it counts as not playing.
                    val both = lowDb[i].isFinite() && midDb[i].isFinite() && lowPh[i].isFinite() && midPh[i].isFinite() &&
                        lowDb[i] > ALIGN_SILENT_DB && midDb[i] > ALIGN_SILENT_DB &&
                        kotlin.math.abs(lowDb[i] - midDb[i]) <= ALIGN_OVERLAP_DB
                    if (!both) {
                        penDown = false
                        continue
                    }
                    val d = wrapDeg(Math.toDegrees(lowPh[i] - midPh[i]))
                    val x = left + (i.toFloat() / lastIndex) * (right - left)
                    val y = valueToY(d, -180f, 180f, top, bottom)
                    // A wrap from +180 to -180 is the same angle: lift the pen rather than draw a
                    // vertical line across the plot.
                    if (penDown && kotlin.math.abs(d - lastDeg) <= 180f) path.lineTo(x, y) else path.moveTo(x, y)
                    penDown = true
                    lastDeg = d
                }
                strokeSum(path, isLeft = ch == l)
            }
        }
    }
}

/**
 * The magnitude curves as drawn: the L / R sums and the Low / Mid / High branches, each per
 * channel, [blend]ed from the shape last drawn ([freeze]) towards the newly computed curves.
 * [generation] counts the sets of curves computed, for the morph's clock; [started] is the last
 * generation whose spring has begun.
 */
private class MagnitudeMorph(pointCount: Int) {
    private val from = Array(CURVES) { DoubleArray(pointCount) }
    val shown = Array(CURVES) { DoubleArray(pointCount) }
    var generation = 0
    var started = 0
    private var drawn = false
    private var t = 1f
    private var highFrom = false
    private var highShown = false
    private var blendedGeneration = 0

    /** The curves' arrays, which the calculator fills in place; looked up once. */
    private var targets: Array<DoubleArray>? = null

    /** Starts the next morph from what is on screen now. */
    fun freeze() {
        if (drawn) for (c in 0 until CURVES) shown[c].copyInto(from[c])
        highFrom = highShown
    }

    /**
     * Whether the High band is drawn: while [curves] has it, and while it is still morphing out to
     * the floor after being switched off.
     */
    fun showsHigh(curves: BmwResponseCurves): Boolean {
        // Once the spring first reaches the floor it stays hidden, even while it overshoots back.
        if (t >= 1f) highFrom = false
        highShown = curves.highBranchActive || highFrom
        return highShown
    }

    /** [shown] at [t] of the way from the frozen shape to [curves]; past 1 while the spring overshoots. */
    fun blend(curves: BmwResponseCurves, t: Float, generation: Int) {
        // The spectrum redraws every frame; once settled there is nothing new to blend.
        if (drawn && generation == blendedGeneration && t == this.t) return
        this.t = t
        blendedGeneration = generation
        val l = BmwOutputChannel.LEFT
        val r = BmwOutputChannel.RIGHT
        val targets = targets ?: arrayOf(
            curves.sumDbFor(l), curves.sumDbFor(r),
            curves.lowBranchDbFor(l), curves.lowBranchDbFor(r),
            curves.midBranchDbFor(l), curves.midBranchDbFor(r),
            curves.highBranchDbFor(l), curves.highBranchDbFor(r),
        ).also { this.targets = it }
        // The first curves drawn appear as they are.
        if (!drawn) {
            for (c in 0 until CURVES) targets[c].copyInto(from[c])
            drawn = true
        }
        for (c in 0 until CURVES) {
            val a = from[c]
            val b = targets[c]
            val out = shown[c]
            // Kept above the calculator's floor while the spring overshoots.
            for (i in out.indices) out[i] = (a[i] + (b[i] - a[i]) * t).coerceAtLeast(FloorDb)
        }
    }

    companion object {
        const val SUM_L = 0
        const val SUM_R = 1
        const val LOW_L = 2
        const val LOW_R = 3
        const val MID_L = 4
        const val MID_R = 5
        const val HIGH_L = 6
        const val HIGH_R = 7
        const val CURVES = 8
        const val FloorDb = -120.0
    }
}

/** The magnitude morph: settles in about 250 ms with a slight overshoot, so the curve has weight. */
private val MorphSpring = spring<Float>(dampingRatio = 0.8f, stiffness = 700f)

/** The magnitude modes' L / R sum paints, bundled for [drawResponse]. */
private class ChannelPaints(val left: Paint, val right: Paint)

/** The right channel's branch phase lines: the branch colours, dashed. */
private class RightPhasePaints(val low: Paint, val mid: Paint, val high: Paint)

private fun dashedCopy(paint: Paint, density: Float) = Paint(paint).apply {
    pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
}

private fun channelCurvePaint(density: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 2.4f * density
    strokeJoin = Paint.Join.ROUND
    this.color = color
}

/**
 * The crossover branches as soft washes under their own (L/R-averaged) curves -- Low, Mid, and
 * High while 3-way is on -- each outlined by its curve: the same band areas as the PEQ graph, so
 * the per-channel sum reads on top of them. Magnitude modes only.
 */
private fun drawBandAreas(
    nc: Canvas,
    curves: BmwResponseCurves,
    morph: MagnitudeMorph,
    axis: DbAxis,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    colors: IntArray,
    washPaint: Paint,
    edgePaint: Paint,
    channels: GraphChannels,
) {
    val lastIndex = POINT_COUNT - 1
    val shown = morph.shown
    val branches = buildList {
        add(shown[MagnitudeMorph.LOW_L] to shown[MagnitudeMorph.LOW_R])
        add(shown[MagnitudeMorph.MID_L] to shown[MagnitudeMorph.MID_R])
        if (morph.showsHigh(curves)) add(shown[MagnitudeMorph.HIGH_L] to shown[MagnitudeMorph.HIGH_R])
    }
    branches.forEachIndexed { band, (leftDb, rightDb) ->
        val color = colors[band]
        val edge = Path()
        for (i in 0 until POINT_COUNT) {
            val x = left + (i.toFloat() / lastIndex) * (right - left)
            val db = when (channels) {
                GraphChannels.BOTH -> axis.clip((leftDb[i] + rightDb[i]) * 0.5)
                GraphChannels.LEFT -> axis.clip(leftDb[i])
                GraphChannels.RIGHT -> axis.clip(rightDb[i])
            }
            val y = dbToY(db, axis, top, bottom)
            if (i == 0) edge.moveTo(x, y) else edge.lineTo(x, y)
        }
        val area = Path(edge).apply {
            lineTo(right, bottom)
            lineTo(left, bottom)
            close()
        }
        washPaint.shader = LinearGradient(
            0f, top, 0f, bottom,
            ColorUtils.setAlphaComponent(color, BAND_WASH_ALPHA),
            ColorUtils.setAlphaComponent(color, 0),
            Shader.TileMode.CLAMP,
        )
        nc.drawPath(area, washPaint)
        edgePaint.color = color
        edgePaint.alpha = BAND_EDGE_ALPHA
        nc.drawPath(edge, edgePaint)
    }
}

/**
 * Faint vertical marker + Hz label at the Lowpass / Highpass corner frequencies (and, while 3-way
 * is on, Mid's lowpass and High's highpass). Not in
 * `NativeBmwDspResponseView`; matches what `CrossoverHandoffSurface.drawCornerMarker` showed on
 * this page.
 */
private fun drawCrossoverMarkers(
    nc: Canvas,
    values: FloatArray,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    density: Float,
    markerPaint: Paint,
    labelPaint: Paint,
    highlightSplit: Int = -1,
    overlays: OverlayPaints? = null,
) {
    if (values.size != BmwSignalChain.VALUE_COUNT) return
    // The selected split's two corners (lowpass and highpass), drawn bright over the faint markers.
    val highlighted = when (highlightSplit) {
        0 -> intArrayOf(NativeBmwDspValues.INDEX_LOW_CROSSOVER_FREQ, NativeBmwDspValues.INDEX_MID_CROSSOVER_FREQ)
        1 -> if (ThreeWayCrossover.isEnabled(values)) intArrayOf(ThreeWayCrossover.midLowpassIndex, ThreeWayCrossover.highHighpassIndex) else IntArray(0)
        else -> IntArray(0)
    }
    val markers = if (ThreeWayCrossover.isEnabled(values)) {
        intArrayOf(
            NativeBmwDspValues.INDEX_LOW_CROSSOVER_FREQ, NativeBmwDspValues.INDEX_MID_CROSSOVER_FREQ,
            ThreeWayCrossover.midLowpassIndex, ThreeWayCrossover.highHighpassIndex,
        )
    } else {
        intArrayOf(NativeBmwDspValues.INDEX_LOW_CROSSOVER_FREQ, NativeBmwDspValues.INDEX_MID_CROSSOVER_FREQ)
    }
    markers.forEach { index ->
        val freq = values[index]
        if (freq < 20f || freq > 20_000f) return@forEach
        val x = frequencyToX(freq, left, right).coerceIn(left, right)
        if (overlays != null && index in highlighted) {
            nc.drawLine(x, top, x, bottom, overlays.splitGlow)
            nc.drawLine(x, top, x, bottom, overlays.split)
            nc.drawText("${freq.toInt()}", x + 3f * density, top + 11f * density, overlays.splitLabel)
        } else {
            nc.drawLine(x, top, x, bottom, markerPaint)
            nc.drawText("${freq.toInt()}", x + 2f * density, top + 10f * density, labelPaint)
        }
    }
}

// --- axis mapping, 1:1 with the View's private helpers -------------------------------------

/** The magnitude axis in use: the chosen [GraphDbRange], with curves clipped at its edges. */
private class DbAxis(range: GraphDbRange) {
    val top = range.topDb.toFloat()
    val bottom = range.bottomDb.toFloat()
    val gridLines = FloatArray(range.gridLines.size) { range.gridLines[it].toFloat() }

    fun clip(db: Double): Float = db.toFloat().coerceIn(bottom, top)
}

private fun deg(rad: Double): Float = Math.toDegrees(rad).toFloat().coerceIn(-180f, 180f)

/** [degrees] wrapped into -180..180. */
private fun wrapDeg(degrees: Double): Float {
    var d = degrees % 360.0
    if (d > 180.0) d -= 360.0
    if (d < -180.0) d += 360.0
    return d.toFloat()
}

private fun dbToY(db: Float, axis: DbAxis, top: Float, bottom: Float): Float = valueToY(db, axis.bottom, axis.top, top, bottom)

private fun valueToY(value: Float, min: Float, max: Float, top: Float, bottom: Float): Float {
    val clamped = value.coerceIn(min, max)
    return top + (max - clamped) / (max - min) * (bottom - top)
}

private fun frequencyToX(frequency: Float, left: Float, right: Float): Float {
    val fraction = log10(frequency / 20f) / log10(1000f)
    return left + fraction * (right - left)
}

/** = `NativeBmwDspResponseView.resolveColor`. */
private fun themeColor(context: Context, attribute: Int): Int {
    val typedValue = TypedValue()
    context.theme.resolveAttribute(attribute, typedValue, true)
    return if (typedValue.resourceId != 0) {
        ContextCompat.getColor(context, typedValue.resourceId)
    } else {
        typedValue.data
    }
}


/** Paints for the system overlays: the selected split, the car alone, the house target, the measured sum. */
private class OverlayPaints(density: Float) {
    val split = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density; color = 0xE6FFFFFF.toInt() }
    val splitGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 12f * density; color = 0x26FFFFFF }
    val splitLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density; color = 0xFFFFFFFF.toInt(); typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    val car = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = 0x66C9CED6 }
    val house = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = 0xB3F3F6FA.toInt()
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(7f * density, 5f * density), 0f)
    }
    val measured = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * density; color = 0xFFFFFFFF.toInt(); strokeJoin = Paint.Join.ROUND
    }
    val measuredGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 9f * density; color = 0x2EFFFFFF; strokeJoin = Paint.Join.ROUND
    }
    val path = android.graphics.Path()
}

/**
 * Over the response: the car on its own (faint), the house target (dashed, aligned to the shown
 * sums as the PEQ graph aligns it) and the measured Low + Mid sum (bright white, levelled onto the
 * modelled sum of its side between [MEASURED_ALIGN_LOW_HZ] and [MEASURED_ALIGN_HIGH_HZ], since a
 * REW export is in absolute SPL).
 */
private fun drawSystemOverlays(
    nc: Canvas,
    curves: BmwResponseCurves,
    axis: DbAxis,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    p: OverlayPaints,
    carBaseline: CarBaseline?,
    houseCurve: HouseCurve?,
    measured: MeasuredLowMid.Result?,
    measuredOffset: Double,
    showLeft: Boolean,
    showRight: Boolean,
) {
    val f = curves.frequencies
    fun line(db: DoubleArray, offset: Double, paint: Paint, glow: Paint? = null) {
        p.path.rewind()
        var drawing = false
        for (i in f.indices) {
            val v = db[i]
            if (!v.isFinite()) { drawing = false; continue }
            val x = frequencyToX(f[i].toFloat(), left, right)
            val y = dbToY(axis.clip(v + offset), axis, top, bottom)
            if (drawing) p.path.lineTo(x, y) else p.path.moveTo(x, y)
            drawing = true
        }
        nc.save()
        nc.clipRect(left, top, right, bottom)
        glow?.let { nc.drawPath(p.path, it) }
        nc.drawPath(p.path, paint)
        nc.restore()
    }
    if (carBaseline != null) {
        val ch = if (showLeft || !showRight) BmwOutputChannel.LEFT else BmwOutputChannel.RIGHT
        line(carBaseline.offsetsFor(ch.ordinal, f), 0.0, p.car)
    }
    if (houseCurve != null) {
        val grid = houseCurve.onGrid(f)
        val shown = buildList {
            if (showLeft) add(curves.sumDb[BmwOutputChannel.LEFT.ordinal])
            if (showRight) add(curves.sumDb[BmwOutputChannel.RIGHT.ordinal])
        }
        if (shown.isNotEmpty()) line(grid, HouseCurve.alignmentOffset(grid, shown, f), p.house)
    }
    if (measured != null) line(measured.nowDb, measuredOffset, p.measured, p.measuredGlow)
}

/**
 * The offset that levels the measured sum (absolute SPL) onto the modelled sum of its side: their
 * mean difference between [MEASURED_ALIGN_LOW_HZ] and [MEASURED_ALIGN_HIGH_HZ], or null with fewer
 * than [MEASURED_ALIGN_MIN_POINTS] points to average over (a noisy level is worse than none).
 */
private fun measuredLevelOffset(curves: BmwResponseCurves, measured: MeasuredLowMid.Result, side: BmwOutputChannel): Double? {
    val f = curves.frequencies
    val model = curves.sumDb[side.ordinal]
    var sum = 0.0
    var n = 0
    for (i in f.indices) {
        if (f[i] < MEASURED_ALIGN_LOW_HZ || f[i] > MEASURED_ALIGN_HIGH_HZ) continue
        val m = measured.nowDb[i]
        if (m.isFinite() && model[i].isFinite()) { sum += model[i] - m; n++ }
    }
    return if (n >= MEASURED_ALIGN_MIN_POINTS) sum / n else null
}

private const val MEASURED_ALIGN_LOW_HZ = 200.0
private const val MEASURED_ALIGN_HIGH_HZ = 600.0
private const val MEASURED_ALIGN_MIN_POINTS = 5


/** Names the system overlays that are showing, top left of the plot. */
@Composable
private fun BoxScope.SystemLegend(car: Boolean, house: Boolean, measured: MeasuredLowMid.Result?, side: BmwOutputChannel) {
    if (!car && !house && measured == null) return
    androidx.compose.foundation.layout.Row(
        Modifier.align(Alignment.TopStart).padding(start = (PAD_LEFT_DP + 6f).dp, top = 4.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
    ) {
        if (measured != null) {
            Text(
                "— MEASURED ${if (side == BmwOutputChannel.LEFT) "L" else "R"}" +
                    (if (measured.source.isNotEmpty()) " · ${measured.source.lowercase(java.util.Locale.ROOT)}" else "") +
                    if (measured.crossoverChanged) " (crossover changed since)" else "",
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            )
        }
        if (house) Text("- - HOUSE", color = Color(0xFFDDE1E7), fontSize = 10.sp, fontWeight = FontWeight.Medium)
        if (car) Text("— CAR only", color = Color(0xFF9CA2AC), fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}

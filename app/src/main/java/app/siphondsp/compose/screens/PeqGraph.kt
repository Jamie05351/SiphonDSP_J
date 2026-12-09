package app.siphondsp.compose.screens

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.TypedValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.withStyledAttributes
import androidx.core.graphics.ColorUtils
import app.siphondsp.compose.state.WhileVisibleEffect
import app.siphondsp.audio.SpectrumEngine
import app.siphondsp.compose.controls.GlassItem
import app.siphondsp.compose.controls.GlassMenu
import app.siphondsp.compose.controls.GlassNote
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.compose.theme.BmwDspTheme
import app.siphondsp.dsp.AutoHeadroomCalculator
import app.siphondsp.dsp.BiquadCascade
import app.siphondsp.dsp.BmwOutputChannel
import app.siphondsp.dsp.BmwPeqBank
import app.siphondsp.dsp.BmwResponseCalculator
import app.siphondsp.dsp.CarBaseline
import app.siphondsp.dsp.HouseCurve
import app.siphondsp.compose.state.GraphDbRangeState
import app.siphondsp.view.GraphDbRange
import app.siphondsp.dsp.BmwResponseCurves
import app.siphondsp.dsp.BmwSignalChain
import app.siphondsp.dsp.ComplexAcc
import app.siphondsp.dsp.ConvolverResponse
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.MeasurementNeutral
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.ParametricEqFilterType
import app.siphondsp.utils.extensions.prettyNumberFormat
import app.siphondsp.view.PeakHoldMeter
import app.siphondsp.view.PeqGraphMath
import app.siphondsp.view.PeqPlotGeometry
import app.siphondsp.view.PeqSurfacePaints
import kotlinx.coroutines.delay
import android.graphics.Color as AndroidColor
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The Compose-drawn Parametric EQ response graph (roadmap Phase 10c-i) — the replacement for the
 * `AndroidView(ParametricEqSurface)` wrapper. Built in stacked sub-PRs:
 *
 *  - 10c-i-a: the static plot frame — grid, axis labels, crossover + mono-bass shading, legend.
 *  - **10c-i-b (this):** the branch / per-band / sum curves, the individual-filter overlays, and
 *    the live spectrum trace. Adds [PeqGraph]; still verified via a temporary side-by-side
 *    `ComposeView` next to the live `ParametricEqSurface`, not wired as the real graph yet.
 *  - 10c-i-c: numbered nodes, tap hit-testing, the auto-fading detail callout, tilt handles,
 *    gain meters, and the graph-options menu.
 *
 * Drawing is kept 1:1 with `ParametricEqSurface`: geometry routes through the same
 * [PeqPlotGeometry] / [PeqGraphMath], the modelled response comes from the same
 * [BmwResponseCalculator] / [BmwResponseCurves], and every stroke uses the very same
 * [PeqSurfacePaints] the View draws with, so "the Compose graph" and "the old View graph" render
 * identically until 10c-ii deliberately changes the paint treatment.
 *
 * The magnitude view no longer matches the View (2026-10-01 redesign, Figma "PEQ graph —
 * redesign"): band areas instead of branch lines and crossover shading, one bank in focus at a
 * time with its filters as translucent per-filter shapes and its nodes on its own curve, a
 * 5 s idle that hands focus back to the full curve, a cool-white sum, per-filter colours clear of
 * the bank colours, and a gain axis on the user's fixed [GraphDbRange] (no longer fitted to the curves). The phase view is unchanged.
 */

/**
 * Display modes the Compose graph supports. Deliberately just two (2026-09-09 direction):
 * `ParametricEqSurface.DisplayMode` still also carries `MAGNITUDE_PHASE` and `GROUP_DELAY` for the
 * not-yet-retired View fragment, but the port drops both.
 */
enum class PeqGraphMode { MAGNITUDE, PHASE }

/** Which channel(s) to draw — mirror of `ParametricEqSurface.ChannelDisplay`. */
enum class PeqChannelDisplay { BOTH, LEFT, RIGHT }

// --- constants, all 1:1 with ParametricEqSurface ------------------------------------------------

private const val SYSTEM_POINT_COUNT = 192
private const val SPECTRUM_STEPS = 240
// Band focus (2026-10-01 redesign): tapping the graph focuses the selected bank -- its own curve,
// its filters' shapes and its nodes -- in place of the full EQ'd curve (Pre EQ keeps the full
// curve). After
// FOCUS_IDLE_MS untouched that fades and the full curve takes focus again, whichever bank is
// selected; the next tap brings the bank back. The band areas stay throughout.
private const val FOCUS_IDLE_MS = 5_000L
private const val FOCUS_FADE_MS = 400

// Per-filter colours (node, shape and callout), by global filter number. Chosen to stay clear of
// the bank colours (Pre EQ white, Low cyan, Mid yellow, High pink) and the L purple / R green
// curves, so a filter never reads as a band or a channel, and different enough from each other
// that overlapping shapes stay tellable apart. All saturated: each filter is drawn as its own
// filled shape from 0 dB, so a washed-out hue (the old silver / bronze / peach) just read as grey.
private val FilterPalette = intArrayOf(
    AndroidColor.rgb(0x2D, 0xE1, 0xC2), // teal
    AndroidColor.rgb(0x3F, 0xA9, 0xF5), // azure
    AndroidColor.rgb(0xFF, 0x7A, 0x59), // coral
    AndroidColor.rgb(0xB5, 0xE6, 0x55), // lime
    AndroidColor.rgb(0xFF, 0xA2, 0x4C), // orange
    AndroidColor.rgb(0xE0, 0x8A, 0x3C), // copper
    AndroidColor.rgb(0x7D, 0xFF, 0xB2), // mint
    AndroidColor.rgb(0xFF, 0x4D, 0x4D), // red
    AndroidColor.rgb(0x7B, 0x8C, 0xFF), // periwinkle
    AndroidColor.rgb(0xFF, 0xA8, 0x7A), // salmon
)

internal fun peqFilterColor(globalIndex: Int): Int = FilterPalette[globalIndex.mod(FilterPalette.size)]

// The "SUM" label: a cool white, distinct from
// Pre EQ's pure white and every band. (The bright full curve itself uses the channel colours.)
private val SumCurveColor = AndroidColor.rgb(0xEA, 0xF2, 0xFF)

// Every response curve (the full curve and the focused bank's) uses the shared LeftChannelColor /
// RightChannelColor (GraphPanel.kt). The focused bank shows in its tab, area and label.

private const val ACTIVE_NODE_RADIUS_DP = 8f
private const val NODE_TOUCH_RADIUS_DP = 22f
/** The gap between a node's edge and the nearest tune line (see placeNodes). */
private const val NODE_CLEARANCE_DP = 6f
private const val TILT_HANDLE_DRAW_RADIUS_DP = 8f
private const val METER_FLOOR_DB = -50f
private const val METER_CEILING_DB = 0f

// Plot insets — 1:1 with ParametricEqSurface.padLeft/padTop/padRight/padBottom.
private val PlotPadLeft = 44.dp
private val PlotPadTop = 24.dp
private val PlotPadRight = 52.dp
private val PlotPadBottom = 30.dp

// Horizontal gridline values per mode — 1:1 with drawUnifiedGrid / drawPhaseGrid.
private val PhaseGridLines = floatArrayOf(180f, 90f, 0f, -90f, -180f)

// Decade-ish vertical frequency markers — 1:1 with ParametricEqSurface.FREQ_SCALE.
private val FreqScale = doubleArrayOf(
    25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0,
    1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0,
)

// --- public composables ----------------------------------------------------------------------

/**
 * The static plot frame only — grid + axis labels + crossover / Mono Bass shading + legend.
 * No modelled curves, no nodes, no interaction. Kept as a standalone for previews and any
 * future static-preview use; [PeqGraph] draws the same frame plus the response.
 *
 * @param systemValues the 192-float native BMW DSP config array ([BmwSignalChain.VALUE_COUNT]);
 *        only the crossover-frequency and mono-bass fields are read. A wrong-sized array is
 *        tolerated — the shading passes just no-op, exactly as the View guards.
 */
@Composable
fun PeqGraphFrame(
    systemValues: FloatArray,
    modifier: Modifier = Modifier,
    mode: PeqGraphMode = PeqGraphMode.MAGNITUDE,
    sampleRate: Double = 48_000.0,
) {
    val paints = rememberPeqSurfacePaints()
    val maxFrequency = remember(sampleRate) {
        min(PeqGraphMath.MAX_FREQUENCY, sampleRate * 0.5 * 0.999)
    }
    val dbRange = GraphDbRangeState.current()
    ComposeCanvas(modifier.graphPanel()) {
        val left = PlotPadLeft.toPx()
        val top = PlotPadTop.toPx()
        val right = size.width - PlotPadRight.toPx()
        val bottom = size.height - PlotPadBottom.toPx()
        if (right <= left || bottom <= top) return@ComposeCanvas
        val geometry = PeqPlotGeometry(left, right, top, bottom, maxFrequency, dbRange.bottomDb, dbRange.topDb)
        val gridLines = if (mode == PeqGraphMode.PHASE) PhaseGridLines else gainGridLines(geometry)
        val toY: (Double) -> Float =
            if (mode == PeqGraphMode.PHASE) geometry::yForPhaseDeg else geometry::yForGain
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            drawGrid(nc, geometry, paints, density, gridLines, toY)
            drawCrossoverShading(nc, geometry, paints, systemValues, maxFrequency)
            drawMonoBassShading(nc, geometry, paints, systemValues, density)
            drawLegend(nc, geometry, paints, density, mode)
        }
    }
}

/** The three graph-options callbacks, bundled so [PeqGraph] can host the ⋮ menu itself. Null =
 *  no menu affordance (the caller drives `mode` / `channelDisplay` / `showIndividualFilters` some
 *  other way). */
class PeqGraphOptions(
    val onModeChange: (PeqGraphMode) -> Unit,
    val onChannelDisplayChange: (PeqChannelDisplay) -> Unit,
    val onShowIndividualFiltersChange: (Boolean) -> Unit,
    /** Null = no "Show convolver in graphs" item. */
    val onShowConvolverChange: ((Boolean) -> Unit)? = null,
)

/**
 * The full response graph: [PeqGraphFrame]'s frame plus the modelled branch / per-band / sum
 * curves, the individual-filter overlays, the live spectrum trace (10c-i-b), and now (10c-i-c)
 * the numbered nodes with tap-to-detail, the read-only tilt handles, the L/R gain meters, and the
 * ⋮ graph-options menu.
 *
 * Magnitude view (2026-10-01 redesign): the band areas (Low / Mid / High) are always there. A tap
 * focuses [activeBank]: its own curve, each of its filters as a shape in that filter's colour, and
 * its numbered nodes on that curve; a Low, Mid or High bank's curve replaces the full EQ'd curve
 * (Pre EQ shows the full curve). After 5 s untouched the
 * filters fade and the full curve takes focus again, whichever bank is selected.
 *
 * Stateless: the caller passes the current native config, PEQ state, active bank and selection,
 * plus [onNodeTapped] (select the band + scroll its list row). Focus is owned here — any tap or any
 * change to [peqState] / [activeBank] brings the bank back into focus and restarts the timer.
 */
@Composable
fun PeqGraph(
    systemValues: FloatArray,
    peqState: BmwPeqState,
    activeBank: BmwPeqBank,
    selectedBandId: UUID?,
    modifier: Modifier = Modifier,
    mode: PeqGraphMode = PeqGraphMode.MAGNITUDE,
    channelDisplay: PeqChannelDisplay = PeqChannelDisplay.BOTH,
    showIndividualFilters: Boolean = true,
    // Multiply the convolver IR's response into the sum (PeqGraphPreferences.showConvolverInGraphs).
    // Contributes nothing while the convolver is off or no IR is running.
    showConvolver: Boolean = false,
    showSpectrum: Boolean = true,
    showTiltHandles: Boolean = false,
    showGainMeters: Boolean = false,
    sampleRate: Double = 48_000.0,
    onNodeTapped: (ParametricEqBand) -> Unit = {},
    onSelectionCleared: () -> Unit = {},
    showNodeCallout: Boolean = true,
    keepFilterShapesVisible: Boolean = false,
    compactPlotPadding: Boolean = false,
    graphOptions: PeqGraphOptions? = null,
    carBaseline: CarBaseline? = null,
    // The house-curve overlay (display only): drawn dashed, offset onto the displayed full curve's
    // 200 Hz - 5 kHz mean. [onShowHouseCurveChange] is the legend toggle; null = no toggle.
    houseCurve: HouseCurve? = null,
    showHouseCurve: Boolean = true,
    onShowHouseCurveChange: ((Boolean) -> Unit)? = null,
) {
    // The full PEQ page needs only its axis labels at the left and a small edge at the right.
    // Other graph callers retain their original geometry, including room for gain meters.
    val plotPadLeft = if (compactPlotPadding) 36.dp else PlotPadLeft
    val plotPadRight = if (compactPlotPadding && !showGainMeters) 12.dp else PlotPadRight
    val paints = rememberPeqSurfacePaints()
    val glass = rememberGlassPaints()
    val model = remember { PeqResponseModel() }
    val responseDrawVersion = remember { mutableIntStateOf(0) }
    DisposableEffect(model) { onDispose { model.recycleBitmaps() } }
    val maxFrequency = remember(sampleRate) {
        min(PeqGraphMath.MAX_FREQUENCY, sampleRate * 0.5 * 0.999)
    }

    // Synchronous recompute of the modelled curves on any real input change. ValuesKey keys it on
    // the contents (a copy), so it works even when the fragment mutates the same FloatArray in
    // place (it does, on the native-DSP broadcast). configureAxis() inside is a no-op when the
    // axis is unchanged.
    val convolverGrid = remember(sampleRate) {
        responseGrid(SYSTEM_POINT_COUNT, sampleRate, 20.0, min(20_000.0, sampleRate * 0.5 * 0.999))
    }
    val convolver = rememberConvolverResponse(showConvolver, convolverGrid)
    // The dB axis is the user's fixed choice, shared by every response graph: never fitted to the
    // curves, which are clipped at its edges instead.
    // The ⋮ menu's check mark comes from this; the draw and the tap handler each read the live
    // state themselves (GraphDbRangeState.read), so a change redraws the canvas from the draw
    // phase and a tap always hit-tests the window that is on screen. Nothing is written to the
    // axis preferences during composition.
    val dbRange = GraphDbRangeState.current()
    val rangeContext = LocalContext.current
    remember(ValuesKey(systemValues), peqState, sampleRate, carBaseline, convolver) {
        model.recompute(systemValues, peqState, sampleRate, carBaseline, convolver)
    }
    // Publish after composition. Only drawing reads this state; composition must not read and
    // increment a snapshot counter while it is computing the response.
    SideEffect { responseDrawVersion.intValue = model.version }

    // Spectrum + gain-meter poll, scoped to composition. Acquire/release bracket SpectrumEngine;
    // the tick counter is read only in the draw phase below so it never triggers recomposition.
    // The two PeakHoldMeters decay on the same tick (only while showGainMeters).
    //
    // ~20 fps: each tick redraws the spectrum between the two cached static layers (see
    // renderPeqGraph). 20 fps + the §7 peak-hold markers still read as "alive".
    val spectrumTick = remember { mutableIntStateOf(0) }
    val leftMeter = remember { PeakHoldMeter(floorDb = SpectrumEngine.LEVEL_FLOOR_DB) }
    val rightMeter = remember { PeakHoldMeter(floorDb = SpectrumEngine.LEVEL_FLOOR_DB) }
    // Only while the page can be seen: the analyser's FFTs (and the audio thread's copies for it)
    // must not keep running behind another app.
    WhileVisibleEffect(showSpectrum, showGainMeters) {
        if (!showSpectrum && !showGainMeters) return@WhileVisibleEffect
        val levels = FloatArray(4)
        SpectrumEngine.acquire()
        try {
            while (true) {
                if (showGainMeters) {
                    SpectrumEngine.channelLevelsInto(levels)
                    val now = System.currentTimeMillis()
                    leftMeter.update(levels[0], levels[1], now)
                    rightMeter.update(levels[2], levels[3], now)
                }
                spectrumTick.intValue++
                delay(50L)
            }
        } finally {
            SpectrumEngine.release()
            leftMeter.reset()
            rightMeter.reset()
        }
    }

    // Band focus: 1 = the selected bank in focus, 0 = the full EQ'd curve. Any tap, or any change to
    // peqState / activeBank, snaps it to 1 and restarts the idle timer; FOCUS_IDLE_MS later it
    // fades back to the full curve.
    val focus = remember { Animatable(1f) }
    var interactionTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(interactionTick, peqState, activeBank, keepFilterShapesVisible) {
        focus.snapTo(1f)
        if (!keepFilterShapesVisible) {
            delay(FOCUS_IDLE_MS)
            focus.animateTo(0f, tween(FOCUS_FADE_MS))
        }
    }

    var callout by remember { mutableStateOf<NodeHit?>(null) }
    LaunchedEffect(callout) {
        if (callout != null) {
            delay(5_000L)
            callout = null
        }
    }
    // The last tapped node stays lit until you tap somewhere else (independent of the callout,
    // which auto-hides). Cleared when peqState / bank changes so a stale uuid never lingers.
    var tappedNodeId by remember(peqState, activeBank) { mutableStateOf<UUID?>(null) }
    val houseShown by rememberUpdatedState(showHouseCurve)
    val onHouseToggle by rememberUpdatedState(onShowHouseCurveChange)

    Box(modifier.graphPanel()) {
        ComposeCanvas(
            Modifier
                .fillMaxSize()
                .pointerInput(peqState, activeBank, channelDisplay, mode, maxFrequency, showIndividualFilters, sampleRate, compactPlotPadding, showGainMeters) {
                    detectTapGestures { offset ->
                        // The legend's house-curve item toggles the overlay, and nothing else.
                        val toggle = onHouseToggle
                        if (toggle != null && model.houseLegendHit.contains(offset.x, offset.y)) {
                            toggle(!houseShown)
                            return@detectTapGestures
                        }
                        // While the full curve has focus the nodes aren't showing, so a tap only
                        // brings the bank back into focus; it doesn't pick a node it can't see.
                        val wasIdle = focus.value < 0.5f
                        interactionTick++
                        if (mode != PeqGraphMode.MAGNITUDE || wasIdle) {
                            callout = null
                            return@detectTapGestures
                        }
                        val left = plotPadLeft.toPx()
                        val top = PlotPadTop.toPx()
                        val right = size.width - plotPadRight.toPx()
                        val bottom = size.height - PlotPadBottom.toPx()
                        if (right <= left || bottom <= top) return@detectTapGestures
                        val geometry = model.geometry(left, right, top, bottom, maxFrequency, GraphDbRangeState.read(rangeContext))
                        val hit = hitTestFocusedBank(
                            offset, geometry, model.curves, peqState, activeBank, channelDisplay, maxFrequency, density,
                            model, showIndividualFilters, sampleRate,
                        )
                        tappedNodeId = hit?.band?.uuid
                        // Keep the callout on-screen: pin its top-left inside the graph bounds.
                        callout = if (!showNodeCallout) null else hit?.let {
                            val maxX = (this.size.width - 190.dp.toPx()).coerceAtLeast(0f)
                            val maxY = (this.size.height - 64.dp.toPx()).coerceAtLeast(0f)
                            NodeHit(
                                it.band, it.bank, it.number,
                                Offset(it.anchor.x.coerceIn(0f, maxX), it.anchor.y.coerceIn(0f, maxY)),
                            )
                        }
                        // Match ParametricEqSurface: only an active-bank node opens in the list.
                        if (hit != null && hit.bank == activeBank) onNodeTapped(hit.band)
                        else onSelectionCleared()
                    }
                },
        ) {
            // Read the tick + focus here (draw phase), not in composition.
            val spectrumFrame = spectrumTick.intValue
            // A silent selected bank (High with 3-way off) has no curve, filters or nodes to focus,
            // so the full curve keeps focus instead of dimming to a near-blank graph.
            val selectedSilent = activeBank == BmwPeqBank.HIGH && !model.curves.highBranchActive
            val bandFocus = if (selectedSilent) 0f else focus.value
            val left = plotPadLeft.toPx()
            val top = PlotPadTop.toPx()
            val right = size.width - plotPadRight.toPx()
            val bottom = size.height - PlotPadBottom.toPx()
            if (right <= left || bottom <= top) return@ComposeCanvas
            val geometry = model.geometry(left, right, top, bottom, maxFrequency, GraphDbRangeState.read(rangeContext))
            val house = houseCurve?.let { model.houseOverlay(it, channelDisplay) }
            val ctx = PeqDrawContext(
                geometry = geometry,
                paints = paints,
                glass = glass,
                model = model,
                modelVersion = responseDrawVersion.intValue,
                density = density,
                systemValues = systemValues,
                peqState = peqState,
                activeBank = activeBank,
                selectedId = selectedBandId,
                channelDisplay = channelDisplay,
                showIndividualFilters = showIndividualFilters,
                sampleRate = sampleRate,
                maxFrequency = maxFrequency,
                mode = mode,
                showTiltHandles = showTiltHandles,
                showGainMeters = showGainMeters,
                legendControlsInsetDp = if (graphOptions != null) 220f else 0f,
                focus = bandFocus,
                calloutBandId = callout?.band?.uuid,
                highlightId = tappedNodeId,
                leftMeter = leftMeter,
                rightMeter = rightMeter,
                baselineKey = System.identityHashCode(carBaseline),
                house = house,
                houseShown = showHouseCurve,
            )
            drawIntoCanvas { canvas ->
                renderPeqGraph(
                    canvas.nativeCanvas, ctx,
                    canvasW = size.width.roundToInt(),
                    canvasH = size.height.roundToInt(),
                    drawSpectrum = showSpectrum,
                    spectrumFrame = spectrumFrame,
                )
            }
        }

        callout?.let { hit ->
            // Border in the tapped filter's own colour, the same one as its node and shape.
            val calloutAccent = Color(peqFilterColor((hit.number - 1).coerceAtLeast(0)))
            PeqNodeCallout(
                hit = hit,
                accent = calloutAccent,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset { IntOffset(hit.anchor.x.roundToInt(), hit.anchor.y.roundToInt()) },
            )
        }

        graphOptions?.let { opts ->
            androidx.compose.foundation.layout.Row(
                Modifier.align(Alignment.TopEnd).padding(6.dp),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PeqChannelDisplay.entries.forEach { channel ->
                    PeqActionButton(
                        when (channel) { PeqChannelDisplay.BOTH -> "L/R"; PeqChannelDisplay.LEFT -> "L"; PeqChannelDisplay.RIGHT -> "R" },
                        { opts.onChannelDisplayChange(channel) },
                        Modifier.width(48.dp), selected = channelDisplay == channel,
                        contentPadding = 4.dp,
                    )
                }
                PeqGraphOptionsButton(
                    mode = mode,
                    channelDisplay = channelDisplay,
                    showIndividualFilters = showIndividualFilters,
                    showConvolver = showConvolver,
                    options = opts,
                    dbRange = dbRange,
                )
            }
        }
    }
}

@Composable
private fun rememberPeqSurfacePaints(): PeqSurfacePaints {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    return remember(context, density) {
        PeqSurfacePaints(
            density = density,
            themeTextColor = themeColor(context, android.R.attr.textColorPrimary),
            themeAccentColor = themeColor(context, android.R.attr.colorAccent),
        ).apply {
            // ANALYZER_VISUAL_SPEC §4 grid hierarchy: recede the regular mesh so the brightened
            // 0 dB / octave lines actually read as emphasised rather than one-more-line.
            unifiedGridPaint.alpha = 90
            unifiedZeroPaint.color = AndroidColor.rgb(132, 136, 146)
            unifiedZeroPaint.alpha = 255
            // The pre-DSP reference line stays faint, behind the live spectrum bars.
            dryStrokePaint.alpha = 120

            // The summed-response curve: a cool white (the old warm yellow read as the Mid band),
            // a little heavier so the bloom underneath reads. Compose-only override —
            // PeqSurfacePaints.sumColor stays white for the legacy view and the gain meters.
            sumPaintSolid.color = LeftChannelColor
            sumPaintSolid.strokeWidth = 2.2f * density
            sumPaintDashed.color = RightChannelColor
            sumPaintDashed.strokeWidth = 2.2f * density
            sumPaintDashed.pathEffect = null // R: solid neon green, not dashed (name kept from the View)
        }
    }
}

@Composable
private fun rememberGlassPaints(): PeqGlassPaints {
    val density = LocalDensity.current.density
    return remember(density) { PeqGlassPaints(density) }
}

// --- render orchestration — mirrors ParametricEqSurface.drawUnifiedSystem ----------------------

/**
 * Draws a frame. The static layers (grid + shading in `bg`, curves + nodes + tilt + legend +
 * vignette in `fg`) are cached in bitmaps and rebuilt only when [staticKeyOf] changes; only the
 * live spectrum trace and the gain meters are painted fresh every [spectrumFrame].
 */
private fun renderPeqGraph(
    nc: Canvas,
    ctx: PeqDrawContext,
    canvasW: Int,
    canvasH: Int,
    drawSpectrum: Boolean,
    spectrumFrame: Int,
) {
    val m = ctx.model
    val w = canvasW.coerceAtLeast(1)
    val h = canvasH.coerceAtLeast(1)

    val bg = ensureBitmap(m.bgBitmap, w, h)?.also { m.bgBitmap = it } ?: return
    val fg = ensureBitmap(m.fgBitmap, w, h)?.also { m.fgBitmap = it } ?: return
    val key = staticKeyOf(ctx, w, h)
    if (key != m.staticKey) {
        m.bgCanvas.setBitmap(bg)
        m.fgCanvas.setBitmap(fg)
        bg.eraseColor(AndroidColor.TRANSPARENT)
        fg.eraseColor(AndroidColor.TRANSPARENT)
        renderStaticLayers(m.bgCanvas, m.fgCanvas, ctx)
        m.bgCanvas.setBitmap(null)
        m.fgCanvas.setBitmap(null)
        m.staticKey = key
    }

    nc.drawBitmap(bg, 0f, 0f, null)
    if (drawSpectrum && ctx.mode == PeqGraphMode.MAGNITUDE) drawUnifiedSpectrum(nc, ctx, spectrumFrame)
    nc.drawBitmap(fg, 0f, 0f, null)
    if (ctx.showGainMeters && ctx.mode == PeqGraphMode.MAGNITUDE) drawGainMeters(nc, ctx)
}

private fun ensureBitmap(existing: android.graphics.Bitmap?, w: Int, h: Int): android.graphics.Bitmap? {
    if (existing != null && existing.width == w && existing.height == h) return existing
    existing?.recycle()
    return runCatching { android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888) }.getOrNull()
}

/** Everything that changes only when a non-spectrum input changes (see [renderPeqGraph]). */
private fun staticKeyOf(ctx: PeqDrawContext, w: Int, h: Int): Int {
    var k = 17
    k = 31 * k + w
    k = 31 * k + h
    // The model's recompute count, not the values' hash (see ValuesKey): it moves on every real
    // change to the values, and only then.
    k = 31 * k + ctx.modelVersion
    // Bands are not a data class — hashCode is identity — but the same instances are re-listed
    // each frame from the same peqState, so this stays stable between commits and flips on any
    // commit (applyCandidate always deep-copies).
    k = 31 * k + ctx.fullBands.hashCode()
    k = 31 * k + 31 * ctx.lowBands.hashCode()
    k = 31 * k + 961 * ctx.midBands.hashCode()
    k = 31 * k + ctx.mode.ordinal
    k = 31 * k + ctx.channelDisplay.ordinal
    k = 31 * k + ctx.legendControlsInsetDp.hashCode()
    k = 31 * k + if (ctx.showIndividualFilters) 1 else 0
    k = 31 * k + if (ctx.showTiltHandles) 1 else 0
    k = 31 * k + (ctx.selectedId?.hashCode() ?: 0)
    k = 31 * k + (ctx.calloutBandId?.hashCode() ?: 0)
    k = 31 * k + (ctx.highlightId?.hashCode() ?: 0)
    k = 31 * k + ctx.activeBank.ordinal
    k = 31 * k + ctx.geometry.maxGain.hashCode()
    k = 31 * k + ctx.geometry.minGain.hashCode()
    k = 31 * k + ctx.baselineKey
    k = 31 * k + (ctx.house?.let { System.identityHashCode(it.source) * 31 + it.offsetDb.hashCode() } ?: 0)
    k = 31 * k + if (ctx.houseShown) 1 else 0
    k = 31 * k + (ctx.focus * 12f).roundToInt() // bucketed: ~12 rebuilds across the 400ms fade
    return k
}

private fun renderStaticLayers(bg: Canvas, fg: Canvas, ctx: PeqDrawContext) {
    val g = ctx.geometry
    when (ctx.mode) {
        PeqGraphMode.MAGNITUDE -> {
            drawGrid(bg, g, ctx.paints, ctx.density, gainGridLines(g), { g.yForGain(it) }, ctx.glass.octaveGridPaint)
            drawMonoBassShading(bg, g, ctx.paints, ctx.systemValues, ctx.density)

            // Back to front: band areas (context), the focused bank's filter shapes, the tuned
            // curve (the full result, or a focused band on its own), then its nodes on top.
            drawBandAreas(fg, ctx)
            if (ctx.showIndividualFilters) drawFocusedFilterShapes(fg, ctx)
            if (ctx.houseShown) drawHouseCurve(fg, ctx)
            drawSumCurve(fg, ctx)
            if (ctx.showTiltHandles) drawTiltHandles(fg, ctx)
            drawFocusedNodes(fg, ctx)
        }
        PeqGraphMode.PHASE -> {
            drawGrid(bg, g, ctx.paints, ctx.density, PhaseGridLines, { g.yForPhaseDeg(it) }, ctx.glass.octaveGridPaint)
            drawCrossoverShading(bg, g, ctx.paints, ctx.systemValues, ctx.maxFrequency)
            drawMonoBassShading(bg, g, ctx.paints, ctx.systemValues, ctx.density)
            drawPhaseCurves(fg, ctx)
        }
    }
    val houseItem = ctx.house?.takeIf { ctx.mode == PeqGraphMode.MAGNITUDE }
    drawLegend(
        fg, g, ctx.paints, ctx.density, ctx.mode, isolatedBank = isolatedBank(ctx)?.takeIf { ctx.focus >= 0.5f },
        house = houseItem, houseShown = ctx.houseShown, houseHit = ctx.model.houseLegendHit, housePaint = ctx.glass.houseCurvePaint, controlsInsetDp = ctx.legendControlsInsetDp,
    )
    drawVignette(fg, ctx)
}

// --- frame helpers (raw Canvas, shared by PeqGraphFrame and renderPeqGraph) --------------------

/** Horizontal gridlines every 6 dB across the geometry's (fitted) gain window, top to bottom. */
private fun gainGridLines(g: PeqPlotGeometry): FloatArray {
    val lines = ArrayList<Float>()
    var db = g.maxGain
    while (db >= g.minGain - 1e-6) {
        lines.add(db.toFloat())
        db -= 6.0
    }
    return lines.toFloatArray()
}

// ANALYZER_VISUAL_SPEC §4: octave-boundary verticals get their own weight.
private val OctaveFreqs = setOf(100.0, 1_000.0, 10_000.0)

private fun drawGrid(
    nc: Canvas,
    g: PeqPlotGeometry,
    p: PeqSurfacePaints,
    density: Float,
    lines: FloatArray,
    toY: (Double) -> Float,
    octavePaint: Paint? = null,
) {
    lines.forEach { value ->
        val y = toY(value.toDouble())
        nc.drawLine(g.left, y, g.right, y, if (value == 0f) p.unifiedZeroPaint else p.unifiedGridPaint)
        nc.drawText(value.toInt().toString(), 5f * density, y + 5f * density, p.unifiedLabelPaint)
    }
    // Narrow plots (a phone, the home-screen graphs) shrink the frequency labels to fit rather than
    // dropping any; only if they still overlap at the smallest size is a label skipped.
    val labelPaint = p.unifiedLabelPaint
    val baseTextSize = labelPaint.textSize
    val xs = FloatArray(FreqScale.size) { g.xForFrequency(FreqScale[it]) }
    val labels = Array(FreqScale.size) { FreqScale[it].prettyNumberFormat() }
    val widest = labels.maxOf { labelPaint.measureText(it) }
    labelPaint.textSize = baseTextSize *
        graphLabelFitScale(minNeighbourSpacing(xs), widest, gapPx = 3f * density)
    var lastLabelEnd = Float.NEGATIVE_INFINITY
    FreqScale.forEachIndexed { i, frequency ->
        val x = xs[i]
        val linePaint = if (octavePaint != null && frequency in OctaveFreqs) octavePaint else p.unifiedGridPaint
        nc.drawLine(x, g.top, x, g.bottom, linePaint)
        val labelWidth = labelPaint.measureText(labels[i])
        val labelStart = x - labelWidth / 2f
        if (labelStart >= lastLabelEnd + 2f * density) {
            nc.drawText(labels[i], labelStart, g.bottom + 21f * density, labelPaint)
            lastLabelEnd = labelStart + labelWidth
        }
    }
    labelPaint.textSize = baseTextSize
}

private fun drawCrossoverShading(
    nc: Canvas,
    g: PeqPlotGeometry,
    p: PeqSurfacePaints,
    values: FloatArray,
    maxFrequency: Double,
) {
    if (values.size != BmwSignalChain.VALUE_COUNT) return
    // No band split running (the crossover bypass, or measurement neutral): nothing to shade.
    if (MeasurementNeutral.crossoverBypassed(values)) return
    val lowFreq = values[
        NativeBmwDspValues.outputIndex(NativeBmwDspValues.OUTPUT_LOW_LEFT, NativeBmwDspValues.FIELD_CROSSOVER_FREQ),
    ].toDouble().coerceIn(20.0, maxFrequency)
    val midFreq = values[
        NativeBmwDspValues.outputIndex(NativeBmwDspValues.OUTPUT_MID_LEFT, NativeBmwDspValues.FIELD_CROSSOVER_FREQ),
    ].toDouble().coerceIn(20.0, maxFrequency)
    if (midFreq <= lowFreq) return
    nc.drawRect(
        g.xForFrequency(lowFreq).coerceIn(g.left, g.right),
        g.top,
        g.xForFrequency(midFreq).coerceIn(g.left, g.right),
        g.bottom,
        p.crossoverShadePaint,
    )
}

/** Shades the plot from its left edge up to Mono Bass's split, labelled, while it's on. */
private fun drawMonoBassShading(
    nc: Canvas,
    g: PeqPlotGeometry,
    p: PeqSurfacePaints,
    values: FloatArray,
    density: Float,
) {
    if (values.size != BmwSignalChain.VALUE_COUNT) return
    val splitHz = NativeBmwDspValues.monoBassSplitHz(values)
    if (splitHz <= 0.0) return
    val right = g.xForFrequency(splitHz).coerceIn(g.left, g.right)
    if (right <= g.left) return
    nc.drawRect(g.left, g.top, right, g.bottom, p.monoBassShadePaint)
    val label = "MONO"
    if (p.monoBassLabelPaint.measureText(label) <= right - g.left - 8f * density) {
        nc.drawText(label, g.left + 4f * density, g.bottom - 6f * density, p.monoBassLabelPaint)
    }
}

private fun drawLegend(
    nc: Canvas,
    g: PeqPlotGeometry,
    p: PeqSurfacePaints,
    density: Float,
    mode: PeqGraphMode,
    isolatedBank: BmwPeqBank? = null,
    house: HouseOverlay? = null,
    houseShown: Boolean = true,
    houseHit: RectF? = null,
    housePaint: Paint? = null,
    controlsInsetDp: Float = 0f,
) {
    houseHit?.setEmpty()
    val baseline = g.top - 8f * density
    val legendRight = (g.right - controlsInsetDp * density).coerceAtLeast(g.left)
    fun tinted(color: Int) = Paint(p.unifiedLegendPaint).apply { this.color = color }
    when (mode) {
        PeqGraphMode.PHASE -> {
            nc.save()
            nc.clipRect(g.left, 0f, legendRight, g.top)
            nc.drawText("LOW", g.left, baseline, tinted(p.bankColorLow))
            nc.drawText("MID", g.left + 48f * density, baseline, tinted(p.bankColorMid))
            nc.drawText("HIGH", g.left + 92f * density, baseline, tinted(p.bankColorHigh))
            nc.drawText(
                "FINAL SUM PHASE (L purple / R green) · compressor not shown (nonlinear)",
                g.left + 146f * density, baseline, p.unifiedLegendPaint,
            )
            nc.restore()
        }
        PeqGraphMode.MAGNITUDE -> {
            // Left: the bank colour key. Right: what the L purple / R green lines show (SUM, or the band).
            var x = g.left
            for ((label, color) in listOf(
                "PRE EQ" to p.bankColorFull, "LOW" to p.bankColorLow,
                "MID" to p.bankColorMid, "HIGH" to p.bankColorHigh,
            )) {
                val paint = tinted(color)
                if (x + paint.measureText(label) > legendRight) break
                nc.drawText(label, x, baseline, paint)
                x += paint.measureText(label) + 14f * density
            }
            // A compact graph keeps the bank key that fits; the channel buttons provide the rest.
            if (legendRight - x < 150f * density) return
            val focusLabel = when (isolatedBank) {
                BmwPeqBank.LOW -> "LOW"
                BmwPeqBank.MID -> "MID"
                BmwPeqBank.HIGH -> "HIGH"
                else -> "SUM"
            }
            val focusColor = isolatedBank?.let { bankColor(p, it) } ?: SumCurveColor
            val sample = 20f * density
            val gap = 6f * density
            val labelPaint = tinted(focusColor)
            val keyPaint = tinted(AndroidColor.argb(190, 255, 255, 255))
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f * density
                color = focusColor
            }
            val midY = baseline - p.unifiedLegendPaint.textSize * 0.32f
            var right = legendRight
            right -= keyPaint.measureText("R"); nc.drawText("R", right, baseline, keyPaint)
            right -= gap + sample
            line.color = RightChannelColor
            nc.drawLine(right, midY, right + sample, midY, line)
            right -= 14f * density + keyPaint.measureText("L"); nc.drawText("L", right, baseline, keyPaint)
            right -= gap + sample
            line.color = LeftChannelColor
            nc.drawLine(right, midY, right + sample, midY, line)
            right -= 12f * density + labelPaint.measureText(focusLabel)
            nc.drawText(focusLabel, right, baseline, labelPaint)
            if (house != null && housePaint != null) {
                // The house curve's key and its applied offset, between the bank key and the
                // focus key. Tapping it toggles the overlay; hidden, it stays here dimmed so it
                // can be brought back. Where the label doesn't fit (a narrow graph) only the key
                // line is drawn; where even that doesn't, nothing (the chip menu still toggles it).
                val start = x + 10f * density
                val limit = right - 12f * density
                val sampleLength = 20f * density
                val label = if (houseShown) "HOUSE ${formatOffsetDb(house.offsetDb)}" else "HOUSE (hidden)"
                val alpha = if (houseShown) 230 else 110
                val text = tinted(AndroidColor.argb(alpha, 220, 222, 228))
                val textX = start + sampleLength + 6f * density
                val withLabel = textX + text.measureText(label) <= limit
                if (withLabel || start + sampleLength <= limit) {
                    val sample = Paint(housePaint).apply { this.alpha = alpha }
                    nc.drawLine(start, midY, start + sampleLength, midY, sample)
                    var end = start + sampleLength
                    if (withLabel) {
                        nc.drawText(label, textX, baseline, text)
                        end = textX + text.measureText(label)
                    }
                    // A finger-sized target over the legend strip only: it stops at the plot's top
                    // edge, so a tap on the plot under it still reaches the plot. A margin either
                    // side, but never into the focus key.
                    houseHit?.set(start - 8f * density, 0f, minOf(end + 8f * density, limit), g.top)
                }
            }
        }
    }
}

private fun bankColor(p: PeqSurfacePaints, bank: BmwPeqBank): Int = when (bank) {
    BmwPeqBank.FULL -> p.bankColorFull
    BmwPeqBank.LOW -> p.bankColorLow
    BmwPeqBank.MID -> p.bankColorMid
    BmwPeqBank.HIGH -> p.bankColorHigh
}

// --- curve helpers — each mirrors the same-named ParametricEqSurface method --------------------

/** = ParametricEqSurface.drawSystemCurveForChannel. */
private fun drawCurveForChannel(
    nc: Canvas,
    ctx: PeqDrawContext,
    values: DoubleArray,
    paint: Paint,
    toY: (Double) -> Float,
) {
    if (values.isEmpty()) return
    val g = ctx.geometry
    val path = Path()
    for (i in values.indices) {
        val x = g.left + (i.toFloat() / (values.size - 1).coerceAtLeast(1)) * (g.right - g.left)
        val y = toY(values[i])
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    nc.drawPath(path, paint)
}

private fun drawPhaseCurves(nc: Canvas, ctx: PeqDrawContext) {
    val toY: (Double) -> Float = { ctx.geometry.yForPhaseDeg(Math.toDegrees(it)) }
    // Each band per channel, never an L/R average: phase wraps at +-180, so the mean of +179 and
    // -179 reads 0, and where the two sides genuinely differ (their own delays or polarity) an
    // average is a curve neither channel has. L solid, R dashed, as everywhere else.
    // Only the selected bank's band lines: all three per channel on top of the sums was eight
    // lines through the bass, too many to read. PRE EQ shows the sums alone.
    val p = ctx.paints
    val branches = when (ctx.activeBank) {
        BmwPeqBank.LOW -> listOf(Triple(ctx.curves.lowBranchPhase, p.lowBranchPaint, p.lowBranchPaintDashed))
        BmwPeqBank.MID -> listOf(Triple(ctx.curves.midBranchPhase, p.midBranchPaint, p.midBranchPaintDashed))
        BmwPeqBank.HIGH -> if (ctx.curves.highBranchActive) {
            listOf(Triple(ctx.curves.highBranchPhase, p.highBranchPaint, p.highBranchPaintDashed))
        } else {
            emptyList()
        }
        BmwPeqBank.FULL -> emptyList()
    }
    for ((phase, left, right) in branches) {
        if (ctx.channelDisplay != PeqChannelDisplay.RIGHT) drawCurveForChannel(nc, ctx, phase[BmwOutputChannel.LEFT.ordinal], left, toY)
        if (ctx.channelDisplay != PeqChannelDisplay.LEFT) drawCurveForChannel(nc, ctx, phase[BmwOutputChannel.RIGHT.ordinal], right, toY)
    }
    if (ctx.channelDisplay != PeqChannelDisplay.RIGHT) {
        drawCurveForChannel(nc, ctx, ctx.curves.sumPhase[BmwOutputChannel.LEFT.ordinal], ctx.paints.sumPaintSolid, toY)
    }
    if (ctx.channelDisplay != PeqChannelDisplay.LEFT) {
        drawCurveForChannel(nc, ctx, ctx.curves.sumPhase[BmwOutputChannel.RIGHT.ordinal], ctx.paints.sumPaintDashed, toY)
    }
}

/** Index of the channel whose curve is drawn as "the" curve (L, unless showing R only). */
private fun primaryChannel(ctx: PeqDrawContext): Int =
    if (ctx.channelDisplay == PeqChannelDisplay.RIGHT) BmwOutputChannel.RIGHT.ordinal else BmwOutputChannel.LEFT.ordinal

/**
 * Which channel's curve [band] sits on: its own for an L-only or R-only filter, the primary one for
 * L+R. Null when the display hides the only channel it applies to (an L-only filter while showing
 * R only, or the reverse), so it isn't drawn on a curve it doesn't touch.
 */
private fun channelFor(band: ParametricEqBand, display: PeqChannelDisplay): Int? = when (band.channel) {
    ParametricEqChannel.LEFT -> if (display == PeqChannelDisplay.RIGHT) null else BmwOutputChannel.LEFT.ordinal
    ParametricEqChannel.RIGHT -> if (display == PeqChannelDisplay.LEFT) null else BmwOutputChannel.RIGHT.ordinal
    ParametricEqChannel.LEFT_RIGHT ->
        if (display == PeqChannelDisplay.RIGHT) BmwOutputChannel.RIGHT.ordinal else BmwOutputChannel.LEFT.ordinal
}

/** [values] (evenly spaced across the plot's log-frequency axis) as a path across the plot. */
private fun curvePath(g: PeqPlotGeometry, values: DoubleArray, into: Path = Path()): Path {
    into.rewind()
    for (i in values.indices) {
        val x = g.left + (i.toFloat() / (values.size - 1).coerceAtLeast(1)) * (g.right - g.left)
        val y = g.yForGain(values[i])
        if (i == 0) into.moveTo(x, y) else into.lineTo(x, y)
    }
    return into
}

/** "+1.2 dB", "-0.4 dB", "0.0 dB". */
private fun formatOffsetDb(db: Double): String {
    // + 0.0 turns a -0.0 (an offset rounding to nothing from below) into 0.0.
    val rounded = (db * 10.0).roundToInt() / 10.0 + 0.0
    val sign = if (rounded > 0.0) "+" else ""
    return "$sign${"%.1f".format(java.util.Locale.ROOT, rounded)} dB"
}

/**
 * The house curve as a dashed neutral line, one for both channels, on the same log grid as the
 * other curves; broken wherever the file has no data (it's never extended past its own range).
 */
private fun drawHouseCurve(nc: Canvas, ctx: PeqDrawContext) {
    val house = ctx.house ?: return
    val values = house.db
    val g = ctx.geometry
    val path = ctx.model.scratchPath
    path.rewind()
    var drawing = false
    for (i in values.indices) {
        val v = values[i]
        if (!v.isFinite()) {
            drawing = false
            continue
        }
        val x = g.left + (i.toFloat() / (values.size - 1).coerceAtLeast(1)) * (g.right - g.left)
        val y = g.yForGain(v)
        if (drawing) path.lineTo(x, y) else path.moveTo(x, y)
        drawing = true
    }
    nc.drawPath(path, ctx.glass.houseCurvePaint)
}

/**
 * The tuned curve, L neon purple and R neon green. With Pre EQ selected (or once the graph has gone
 * idle) it's the full result. With Low, Mid or High in focus it's that band on its own: its branch
 * through the crossover with its EQ, so moving a filter shows straight away what it does to the
 * band. The two crossfade with focus; the full result is never left faint behind the band.
 */
private fun drawSumCurve(nc: Canvas, ctx: PeqDrawContext) {
    val band = isolatedBank(ctx)
    if (band == null) {
        drawCurvePair(nc, ctx, ctx.curves.sumDb, 1f)
    } else {
        drawCurvePair(nc, ctx, ctx.curves.sumDb, 1f - ctx.focus)
        drawCurvePair(nc, ctx, bankCurves(ctx.curves, band), ctx.focus)
    }
}

private fun drawCurvePair(nc: Canvas, ctx: PeqDrawContext, perChannel: Array<DoubleArray>, strength: Float) {
    if (strength <= 0f) return
    val g = ctx.geometry
    val p = ctx.paints
    if (ctx.channelDisplay != PeqChannelDisplay.RIGHT) {
        val values = perChannel[BmwOutputChannel.LEFT.ordinal]
        if (values.isNotEmpty()) {
            p.sumPaintSolid.alpha = scaleAlpha(255, strength)
            nc.drawPath(curvePath(g, values), p.sumPaintSolid)
        }
    }
    if (ctx.channelDisplay != PeqChannelDisplay.LEFT) {
        val values = perChannel[BmwOutputChannel.RIGHT.ordinal]
        if (values.isNotEmpty()) {
            p.sumPaintDashed.alpha = scaleAlpha(230, strength)
            nc.drawPath(curvePath(g, values), p.sumPaintDashed)
        }
    }
}

/** The band (Low, Mid or High) shown on its own while it has focus; null for Pre EQ or a silent High. */
private fun isolatedBank(ctx: PeqDrawContext): BmwPeqBank? =
    ctx.activeBank.takeIf { it != BmwPeqBank.FULL && ctx.focus > 0f && bankAudible(ctx, it) }

/** The curve a selected bank's nodes sit on: its own band curve for Low/Mid/High, else the full result. */
private fun nodeCurves(curves: BmwResponseCurves, bank: BmwPeqBank): Array<DoubleArray> =
    if (bank == BmwPeqBank.FULL) curves.sumDb else bankCurves(curves, bank)

/** A bank's own modelled curve: Pre EQ's pre-split response, or a band's branch. */
private fun bankCurves(curves: BmwResponseCurves, bank: BmwPeqBank): Array<DoubleArray> = when (bank) {
    BmwPeqBank.FULL -> curves.preSplitDb
    BmwPeqBank.LOW -> curves.lowBranchDb
    BmwPeqBank.MID -> curves.midBranchDb
    BmwPeqBank.HIGH -> curves.highBranchDb
}

/** [values] (evenly spaced across the plot's log-frequency axis) read at [frequency]. */
private fun curveDbAt(values: DoubleArray, frequency: Double, maxFrequency: Double): Double {
    if (values.isEmpty()) return 0.0
    if (values.size == 1) return values[0]
    val position = PeqGraphMath.frequencyToFraction(frequency, PeqGraphMath.MIN_FREQUENCY, maxFrequency) * (values.size - 1)
    val i = floor(position).toInt().coerceIn(0, values.size - 2)
    val t = (position - i).coerceIn(0f, 1f)
    return values[i] + (values[i + 1] - values[i]) * t
}

/** Whether [bank] makes any sound (High only with the Crossovers page's 3-way switch on). */
private fun bankAudible(ctx: PeqDrawContext, bank: BmwPeqBank): Boolean =
    bank != BmwPeqBank.HIGH || ctx.curves.highBranchActive

/**
 * The crossover bands as tinted areas under their own branch curves (Low / Mid / High, High only
 * with 3-way on): the context behind whatever has focus, always drawn. While a band has focus the
 * other bands recede and the focused one keeps its wash without the outline (its bright curve is
 * the outline).
 */
private fun drawBandAreas(nc: Canvas, ctx: PeqDrawContext) {
    val g = ctx.geometry
    val p = ctx.paints
    val areaPaint = ctx.glass.bandAreaPaint
    val edgePaint = ctx.glass.bandAreaEdgePaint
    val path = ctx.model.scratchPath
    for (bank in listOf(BmwPeqBank.LOW, BmwPeqBank.MID, BmwPeqBank.HIGH)) {
        if (!bankAudible(ctx, bank)) continue
        val values = bankCurves(ctx.curves, bank)[primaryChannel(ctx)]
        if (values.isEmpty()) continue
        val color = bankColor(p, bank)
        val focused = bank == ctx.activeBank
        val recede = if (focused) 1f else 1f - 0.7f * ctx.focus
        val washAlpha = if (focused) 0.16f - 0.04f * ctx.focus else 0.16f * recede
        val edgeAlpha = if (focused) 0.35f * (1f - ctx.focus) else 0.35f * recede
        curvePath(g, values, path)
        path.lineTo(g.right, g.bottom)
        path.lineTo(g.left, g.bottom)
        path.close()
        areaPaint.shader = LinearGradient(
            0f, g.top, 0f, g.bottom,
            ColorUtils.setAlphaComponent(color, (washAlpha * 255f).roundToInt().coerceIn(0, 255)),
            ColorUtils.setAlphaComponent(color, 0),
            Shader.TileMode.CLAMP,
        )
        nc.drawPath(path, areaPaint)
        if (edgeAlpha > 0f) {
            edgePaint.color = color
            edgePaint.alpha = (edgeAlpha * 255f).roundToInt().coerceIn(0, 255)
            nc.drawPath(curvePath(g, values, path), edgePaint)
        }
    }
}

/** ANALYZER_VISUAL_SPEC §5: a subtle corner vignette so the plot ground doesn't read as flat. */
private fun drawVignette(nc: Canvas, ctx: PeqDrawContext) {
    val g = ctx.geometry
    val glass = ctx.glass
    val key = g.left.roundToInt() * 92821 + g.bottom.roundToInt() * 131 + g.right.roundToInt()
    if (glass.vignetteKey != key) {
        val cx = (g.left + g.right) / 2f
        val cy = (g.top + g.bottom) / 2f
        val radius = hypot(g.right - g.left, g.bottom - g.top) / 2f
        if (radius <= 0f) return
        glass.vignettePaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT, AndroidColor.argb(34, 0, 0, 0)),
            floatArrayOf(0f, 0.68f, 1f),
            Shader.TileMode.CLAMP,
        )
        glass.vignetteKey = key
    }
    nc.drawRect(g.left, g.top, g.right, g.bottom, glass.vignettePaint)
}

/** [band]'s own response in dB at [frequency] (the filter alone, no crossover, no other bands). */
private fun bandDbAt(m: PeqResponseModel, band: ParametricEqBand, frequency: Double, sampleRate: Double): Double {
    m.bandCascade.clear()
    m.bandCascade.addPeqBand(band, sampleRate)
    val w = 2.0 * PI * frequency / sampleRate
    val cosW = cos(w)
    val sinW = sin(w)
    m.bandAcc.setUnity()
    m.bandCascade.accumulate(cosW, sinW, 2.0 * cosW * cosW - 1.0, 2.0 * sinW * cosW, m.bandAcc)
    return m.bandAcc.magnitudeDb()
}

/**
 * Where a filter's node sits, in dB. With the individual filters showing it caps the filter's own
 * shape (its peak / dip at its frequency, the knee of a shelf or pass), so the dot and its shape read
 * as one object, as in a desktop PEQ. With them hidden it rides the bank's curve, as before. Kept
 * inside the plot so a deep cut's node (or a notch's, -inf at its centre) stays on screen at the
 * bottom, where its shape goes.
 */
private fun nodeDb(
    m: PeqResponseModel,
    band: ParametricEqBand,
    resultCurve: DoubleArray,
    showIndividualFilters: Boolean,
    sampleRate: Double,
    maxFrequency: Double,
    g: PeqPlotGeometry,
): Double {
    // A bypassed filter isn't in the bank's curve, so its node caps its own (dashed) shape instead.
    val db = if (showIndividualFilters || !band.enabled) bandDbAt(m, band, band.frequency, sampleRate)
        else curveDbAt(resultCurve, band.frequency, maxFrequency)
    // A notch's own response at its centre is -inf: clamp it to the bottom with its shape, not 0 dB.
    return if (db.isNaN()) 0.0 else db.coerceIn(g.minGain, g.maxGain)
}

/**
 * Each of the focused bank's filters as its own shape in its own colour, in the desktop-PEQ style:
 * the filter's own response, filled from the 0 dB line, densest at its peak / dip and fading to
 * nothing at 0 dB, with a crisp outline along its curve. Every shape shares the 0 dB baseline, so
 * neighbours read side by side -- where two overlap their washes mix, and how far one reaches into
 * the next is plain -- while the bank's bright curve on top shows what they add up to. Fades with
 * focus, so idle shows no stacked shapes at all.
 */
private fun drawFocusedFilterShapes(nc: Canvas, ctx: PeqDrawContext) {
    if (ctx.focus <= 0f || !bankAudible(ctx, ctx.activeBank)) return
    val bands = ctx.bandsOf(ctx.activeBank)
    if (bands.isEmpty()) return
    val g = ctx.geometry
    val m = ctx.model
    val fill = ctx.glass.filterShapePaint
    val edge = ctx.glass.filterEdgePaint
    val shape = Path()
    val outline = Path()
    val zeroY = g.yForGain(0.0)
    val offset = ctx.bankNumberOffset(ctx.activeBank)
    // Keep a pass filter's plunge to -inf (or a cut deeper than the window) a sane path.
    val floorDb = g.minGain - 6.0
    val ceilDb = g.maxGain + 6.0
    nc.save()
    nc.clipRect(g.left, g.top, g.right, g.bottom)
    bands.forEachIndexed { index, band ->
        channelFor(band, ctx.channelDisplay) ?: return@forEachIndexed
        m.bandCascade.clear()
        m.bandCascade.addPeqBand(band, ctx.sampleRate)
        var extremeDb = 0.0
        for (i in 0 until SYSTEM_POINT_COUNT) {
            val frequency = ctx.curves.frequencies[i]
            val w = 2.0 * PI * frequency / ctx.sampleRate
            val cosW = cos(w)
            val sinW = sin(w)
            m.bandAcc.setUnity()
            m.bandCascade.accumulate(cosW, sinW, 2.0 * cosW * cosW - 1.0, 2.0 * sinW * cosW, m.bandAcc)
            val raw = m.bandAcc.magnitudeDb()
            val db = if (raw.isFinite()) raw.coerceIn(floorDb, ceilDb) else floorDb
            if (abs(db) > abs(extremeDb)) extremeDb = db
            m.fillX[i] = g.left + (i.toFloat() / (SYSTEM_POINT_COUNT - 1)) * (g.right - g.left)
            m.fillTopY[i] = g.yForGain(db)
            m.fillBottomY[i] = db.toFloat() // reused as the dB row for the outline pass below
        }
        if (abs(extremeDb) < 0.05) return@forEachIndexed // a 0 dB filter has no shape to show

        if (!band.enabled) {
            // Bypassed: its whole would-be response as a faint dashed line, no fill -- it's kept but
            // isn't part of what you hear (nor of the bank curve above it).
            outline.rewind()
            outline.moveTo(m.fillX[0], m.fillTopY[0])
            for (i in 1 until SYSTEM_POINT_COUNT) outline.lineTo(m.fillX[i], m.fillTopY[i])
            bypassedShapePaint.color = peqFilterColor(offset + index)
            bypassedShapePaint.strokeWidth = 1.5f * ctx.density
            bypassedShapePaint.pathEffect = DashPathEffect(floatArrayOf(5f * ctx.density, 5f * ctx.density), 0f)
            bypassedShapePaint.alpha = scaleAlpha(150, ctx.focus)
            nc.drawPath(outline, bypassedShapePaint)
            return@forEachIndexed
        }

        shape.rewind()
        shape.moveTo(g.left, zeroY)
        for (i in 0 until SYSTEM_POINT_COUNT) shape.lineTo(m.fillX[i], m.fillTopY[i])
        shape.lineTo(g.right, zeroY)
        shape.close()

        val color = peqFilterColor(offset + index)
        val extremeY = g.yForGain(extremeDb).coerceIn(g.top, g.bottom)
        fill.shader = LinearGradient(
            0f, extremeY, 0f, zeroY,
            intArrayOf(
                ColorUtils.setAlphaComponent(color, scaleAlpha(150, ctx.focus)),
                ColorUtils.setAlphaComponent(color, scaleAlpha(70, ctx.focus)),
                ColorUtils.setAlphaComponent(color, scaleAlpha(10, ctx.focus)),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        nc.drawPath(shape, fill)
        fill.shader = null

        // The outline only where the filter actually does something, so a dozen filters' flat
        // tails don't stack a rainbow along the 0 dB line.
        outline.rewind()
        var drawing = false
        for (i in 0 until SYSTEM_POINT_COUNT) {
            val active = abs(m.fillBottomY[i]) >= OUTLINE_MIN_DB
            if (active) {
                if (drawing) outline.lineTo(m.fillX[i], m.fillTopY[i]) else outline.moveTo(m.fillX[i], m.fillTopY[i])
            }
            drawing = active
        }
        edge.color = ColorUtils.blendARGB(color, AndroidColor.WHITE, 0.15f)
        edge.alpha = scaleAlpha(210, ctx.focus)
        nc.drawPath(outline, edge)
    }
    nc.restore()
}

// Single-threaded draw scratch for a bypassed filter's dashed shape.
private val bypassedShapePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

// A filter's outline is drawn only where it moves the response by at least this much.
private const val OUTLINE_MIN_DB = 0.15f

// --- live spectrum: a fluid purple surface, with the faint pre-DSP reference line ----------------

// The live spectrum's opacity: background to the curves, not competing with them.
private const val SPECTRUM_FLUID_ALPHA = 120

/**
 * The live spectrum behind the curves: the processed output as one smooth, glowing purple surface
 * ([GraphSpectrumBars.drawFluid] -- the same third-octave analysis as the front page's and the
 * crossover graph's bars, drawn as a flowing curve), stepped once per [frame], and the faint
 * pre-DSP trace over it as the reference for what the DSP changed.
 */
private fun drawUnifiedSpectrum(nc: Canvas, ctx: PeqDrawContext, frame: Int) {
    val g = ctx.geometry
    val p = ctx.paints
    val m = ctx.model
    m.spectrumBars.drawFluid(
        nc, frame, g.top, g.bottom, LeftChannelColor, SPECTRUM_FLUID_ALPHA, ctx.density,
        minHz = PeqGraphMath.MIN_FREQUENCY,
        maxHz = ctx.maxFrequency,
        xForHz = { hz -> g.xForFrequency(hz) },
        yForDb = { db ->
            g.yForGain(PeqGraphMath.spectrumDbToGraphGain(db, SpectrumEngine.FLOOR_DB, SpectrumEngine.CEILING_DB, g.minGain, g.maxGain))
        },
    )
    m.dryStrokePath.rewind()
    for (i in 0..SPECTRUM_STEPS) {
        val fraction = i / SPECTRUM_STEPS.toFloat()
        val freq = PeqGraphMath.fractionToFrequency(fraction, PeqGraphMath.MIN_FREQUENCY, ctx.maxFrequency)
        val dryGain = PeqGraphMath.spectrumDbToGraphGain(
            SpectrumEngine.dryMagnitudeDbAt(freq), SpectrumEngine.FLOOR_DB, SpectrumEngine.CEILING_DB, g.minGain, g.maxGain,
        )
        val x = g.left + fraction * (g.right - g.left)
        val y = g.yForGain(dryGain)
        if (i == 0) m.dryStrokePath.moveTo(x, y) else m.dryStrokePath.lineTo(x, y)
    }
    nc.drawPath(m.dryStrokePath, p.dryStrokePaint)
}

// --- nodes (focused bank) / tilt handles / gain meters --------------------------------------------

/** Scale a 0–255 paint alpha by a 0–1 fade factor, clamped to a legal channel value. */
private fun scaleAlpha(base: Int, factor: Float) = (base * factor).roundToInt().coerceIn(0, 255)

/**
 * The focused bank's numbered nodes in their filters' colours (the same colour as its shape and
 * callout), kept clear of the tune (see [placeNodes]), each with a thin stem to the point it marks.
 * They fade with focus: while the full curve has focus there are none.
 */
private fun drawFocusedNodes(nc: Canvas, ctx: PeqDrawContext) {
    if (ctx.focus <= 0f || !bankAudible(ctx, ctx.activeBank)) return
    val bands = ctx.bandsOf(ctx.activeBank)
    if (bands.isEmpty()) return
    val p = ctx.paints
    val gl = ctx.glass
    val d = ctx.density
    val numberOffset = ctx.bankNumberOffset(ctx.activeBank)
    val dotAlpha = ctx.focus.coerceIn(0f, 1f)
    fun withAlpha(a: Int) = scaleAlpha(a, dotAlpha)
    val placements = placeNodes(
        bands, ctx.channelDisplay, nodeCurves(ctx.curves, ctx.activeBank), ctx.model, ctx.showIndividualFilters,
        ctx.sampleRate, ctx.maxFrequency, ctx.geometry, d,
    )
    // Stems first, so every node sits over them: from the node's edge to the point it marks, with
    // a small dot there when that's the cap of its shape. A stem to the tune itself stops just short
    // of the line, so nothing is drawn on it.
    for (n in placements) {
        val color = peqFilterColor(numberOffset + n.index)
        val onTune = !ctx.showIndividualFilters && n.band.enabled
        val dir = if (n.anchorY >= n.y) 1f else -1f
        val from = n.y + dir * ACTIVE_NODE_RADIUS_DP * d
        val to = if (onTune) n.anchorY - dir * 3f * d else n.anchorY
        nodeStemPaint.strokeWidth = 1.25f * d
        nodeStemPaint.color = color
        nodeStemPaint.alpha = withAlpha(170)
        if ((to - from) * dir > 0f) nc.drawLine(n.x, from, n.x, to, nodeStemPaint)
        if (!onTune) {
            nodeAnchorPaint.color = color
            nodeAnchorPaint.alpha = withAlpha(230)
            nc.drawCircle(n.x, n.anchorY, 2.5f * d, nodeAnchorPaint)
        }
    }
    for (n in placements) {
        val band = n.band
        val index = n.index
        val x = n.x
        val y = n.y
        // §3 glass treatment: radial "lit from above" fill, real blurred glow when highlighted,
        // crisp ring + border, a top-left highlight arc, the R-channel dark ring and a
        // luminance-contrasted number.
        val color = peqFilterColor(numberOffset + index)
        val highlighted = band.uuid == ctx.selectedId ||
            band.uuid == ctx.calloutBandId ||
            band.uuid == ctx.highlightId
        val radius = (if (highlighted) ACTIVE_NODE_RADIUS_DP + 3f else ACTIVE_NODE_RADIUS_DP) * d

        if (band.uuid == ctx.selectedId && band.enabled) drawBandwidthMarkers(nc, ctx, band, x, n.anchorY, color)

        if (!band.enabled) {
            // Bypassed: a hollow, dashed node in its colour (still tappable, so it can be re-enabled).
            bypassedNodePaint.style = Paint.Style.FILL
            bypassedNodePaint.pathEffect = null
            bypassedNodePaint.color = BYPASSED_NODE_FILL
            bypassedNodePaint.alpha = withAlpha(235)
            nc.drawCircle(x, y, radius, bypassedNodePaint)
            bypassedNodePaint.style = Paint.Style.STROKE
            bypassedNodePaint.strokeWidth = (if (highlighted) 2.5f else 1.75f) * d
            bypassedNodePaint.pathEffect = DashPathEffect(floatArrayOf(3f * d, 3f * d), 0f)
            bypassedNodePaint.color = if (highlighted) AndroidColor.WHITE else color
            bypassedNodePaint.alpha = withAlpha(230)
            nc.drawCircle(x, y, radius, bypassedNodePaint)
            p.nodeTextPaint.color = color
            p.nodeTextPaint.alpha = withAlpha(230)
            val bypassBaseline = y - (p.nodeTextPaint.ascent() + p.nodeTextPaint.descent()) / 2
            nc.drawText((numberOffset + index + 1).toString(), x, bypassBaseline, p.nodeTextPaint)
            continue
        }

        if (highlighted) {
            p.nodeHaloPaint.color = color
            p.nodeHaloPaint.alpha = withAlpha(160)
            nc.drawCircle(x, y, ACTIVE_NODE_RADIUS_DP * d + 11f * d, p.nodeHaloPaint)
            gl.nodeGlowPaint.color = color
            gl.nodeGlowPaint.alpha = withAlpha(180)
            nc.drawCircle(x, y, radius + 5f * d, gl.nodeGlowPaint)
            gl.nodeRingPaint.color = ColorUtils.blendARGB(color, AndroidColor.WHITE, 0.8f)
            gl.nodeRingPaint.alpha = withAlpha(255)
            nc.drawCircle(x, y, radius + 2.5f * d, gl.nodeRingPaint)
        }

        gl.nodeFillPaint.shader = RadialGradient(
            x, y - 0.16f * radius, radius.coerceAtLeast(1f),
            ColorUtils.blendARGB(color, AndroidColor.WHITE, 0.30f),
            color,
            Shader.TileMode.CLAMP,
        )
        gl.nodeFillPaint.alpha = withAlpha(255)
        nc.drawCircle(x, y, radius, gl.nodeFillPaint)
        gl.nodeFillPaint.shader = null

        gl.nodeRingPaint.color = ColorUtils.blendARGB(color, AndroidColor.WHITE, 0.45f)
        gl.nodeRingPaint.alpha = withAlpha(200)
        nc.drawCircle(x, y, radius, gl.nodeRingPaint)
        gl.nodeBorderPaint.color = ColorUtils.blendARGB(color, AndroidColor.BLACK, 0.35f)
        gl.nodeBorderPaint.alpha = withAlpha(220)
        nc.drawCircle(x, y, radius, gl.nodeBorderPaint)

        gl.nodeHighlightArcPaint.alpha = withAlpha(150)
        nodeArcRect.set(x - radius * 0.62f, y - radius * 0.72f, x + radius * 0.62f, y + radius * 0.44f)
        nc.drawArc(nodeArcRect, 200f, 70f, false, gl.nodeHighlightArcPaint)

        if (band.channel == ParametricEqChannel.RIGHT) {
            p.nodeRingPaint.alpha = withAlpha(255)
            nc.drawCircle(x, y, radius, p.nodeRingPaint)
        }

        p.nodeTextPaint.color =
            if (ColorUtils.calculateLuminance(color) > 0.5) AndroidColor.BLACK else AndroidColor.WHITE
        p.nodeTextPaint.alpha = withAlpha(255)
        val baseline = y - (p.nodeTextPaint.ascent() + p.nodeTextPaint.descent()) / 2
        nc.drawText((numberOffset + index + 1).toString(), x, baseline, p.nodeTextPaint)
    }
}

private val bypassedNodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
private val nodeStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
private val nodeAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

/** A node as drawn: at [x], [y], clear of the tune; [anchorY] is the point on its shape it marks. */
private class NodePlacement(val index: Int, val band: ParametricEqBand, val x: Float, val y: Float, val anchorY: Float)

/**
 * Where the focused bank's nodes go, so none sits on the tune (the purple / green lines) or on
 * another node. Each marks a point (its anchor: the cap of its own shape, or the curve, see
 * [nodeDb]) but is drawn [NODE_CLEARANCE_DP] clear of every tune line shown within its width: above
 * the tune for a filter that lifts it, below for one that cuts, on the other side when there's no
 * room. A node that would overlap one already placed moves further out. Values are set with
 * steppers, so a node is only a marker and a tap target: it needn't sit on its point.
 * [drawFocusedNodes] and [hitTestFocusedBank] both use this, so a tap finds the node where it's drawn.
 */
private fun placeNodes(
    bands: List<ParametricEqBand>,
    channelDisplay: PeqChannelDisplay,
    tune: Array<DoubleArray>,
    model: PeqResponseModel,
    showIndividualFilters: Boolean,
    sampleRate: Double,
    maxFrequency: Double,
    g: PeqPlotGeometry,
    density: Float,
): List<NodePlacement> {
    val radius = (ACTIVE_NODE_RADIUS_DP + 3f) * density // room for a highlighted node too
    val clearance = radius + NODE_CLEARANCE_DP * density
    val spacing = 2 * radius + 2f * density
    val shown = buildList {
        if (channelDisplay != PeqChannelDisplay.RIGHT) add(tune[BmwOutputChannel.LEFT.ordinal])
        if (channelDisplay != PeqChannelDisplay.LEFT) add(tune[BmwOutputChannel.RIGHT.ordinal])
    }.filter { it.isNotEmpty() }
    val topLimit = g.top + radius
    val bottomLimit = g.bottom - radius
    val placed = ArrayList<NodePlacement>()
    // Left to right, so a crowded group fans out the same way every time.
    val order = bands.indices.sortedBy { bands[it].frequency }
    for (index in order) {
        val band = bands[index]
        val channel = channelFor(band, channelDisplay) ?: continue
        val x = g.xForFrequency(band.frequency)
        val anchorY = g.yForGain(
            nodeDb(model, band, tune[channel], showIndividualFilters, sampleRate, maxFrequency, g),
        )
        // The tune's highest and lowest point across the node's width.
        var tuneTop = Float.POSITIVE_INFINITY
        var tuneBottom = Float.NEGATIVE_INFINITY
        for (values in shown) {
            val last = values.size - 1
            if (last < 1) continue
            fun indexAt(px: Float) = ((px - g.left) / (g.right - g.left) * last)
            val from = floor(indexAt(x - radius)).toInt().coerceIn(0, last)
            val to = ceil(indexAt(x + radius)).toInt().coerceIn(0, last)
            for (i in from..to) {
                val y = g.yForGain(values[i])
                if (y < tuneTop) tuneTop = y
                if (y > tuneBottom) tuneBottom = y
            }
        }
        if (tuneTop > tuneBottom) { tuneTop = anchorY; tuneBottom = anchorY }
        val aboveBase = tuneTop - clearance
        val belowBase = tuneBottom + clearance
        // A cut's anchor is under the tune: its node goes under too, near its shape.
        val preferBelow = anchorY > (tuneTop + tuneBottom) / 2 + 1f
        fun fits(y: Float) = y in topLimit..bottomLimit
        fun clear(y: Float) = placed.none { hypot(it.x - x, it.y - y) < spacing }
        fun search(below: Boolean): Float? {
            var y = if (below) belowBase else aboveBase
            while (fits(y)) {
                if (clear(y)) return y
                y += if (below) spacing else -spacing
            }
            return null
        }
        val y = search(preferBelow) ?: search(!preferBelow)
            // No clear spot either side (a crowded, very tall tune): the roomier side's edge.
            ?: if (aboveBase - topLimit > bottomLimit - belowBase) topLimit else bottomLimit
        placed += NodePlacement(index, band, x, y, anchorY)
    }
    return placed
}
private val bandwidthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
private val bandwidthPath = Path()
private val BYPASSED_NODE_FILL = AndroidColor.rgb(0x0B, 0x0C, 0x0F)

/**
 * The selected bell / notch's bandwidth: a dashed span between its band edges (f / 2^(N/2) and
 * f * 2^(N/2) for N octaves from its Q) with a small diamond at each, half-way between its node and
 * 0 dB, so its width reads on the graph as Q changes. Shelves have no bandwidth to show.
 */
private fun drawBandwidthMarkers(nc: Canvas, ctx: PeqDrawContext, band: ParametricEqBand, x: Float, y: Float, color: Int) {
    if (band.filterType != ParametricEqFilterType.PEAKING && band.filterType != ParametricEqFilterType.NOTCH) return
    val g = ctx.geometry
    val d = ctx.density
    val half = Math.pow(2.0, bandwidthOctaves(band.q) / 2.0)
    val left = g.xForFrequency((band.frequency / half).coerceAtLeast(20.0)).coerceIn(g.left, g.right)
    val right = g.xForFrequency((band.frequency * half).coerceAtMost(ctx.maxFrequency)).coerceIn(g.left, g.right)
    val markerY = ((y + g.yForGain(0.0)) / 2f).coerceIn(g.top, g.bottom)
    if (right - left < 4f * d) return
    val alpha = scaleAlpha(230, ctx.focus.coerceIn(0f, 1f))
    bandwidthPaint.style = Paint.Style.STROKE
    bandwidthPaint.strokeWidth = 1.5f * d
    bandwidthPaint.pathEffect = DashPathEffect(floatArrayOf(3f * d, 3f * d), 0f)
    bandwidthPaint.color = color
    bandwidthPaint.alpha = alpha
    nc.drawLine(left, markerY, right, markerY, bandwidthPaint)
    bandwidthPaint.pathEffect = null
    val r = 5f * d
    for (mx in floatArrayOf(left, right)) {
        bandwidthPath.rewind()
        bandwidthPath.moveTo(mx, markerY - r)
        bandwidthPath.lineTo(mx + r, markerY)
        bandwidthPath.lineTo(mx, markerY + r)
        bandwidthPath.lineTo(mx - r, markerY)
        bandwidthPath.close()
        bandwidthPaint.style = Paint.Style.FILL
        bandwidthPaint.color = BYPASSED_NODE_FILL
        bandwidthPaint.alpha = alpha
        nc.drawPath(bandwidthPath, bandwidthPaint)
        bandwidthPaint.style = Paint.Style.STROKE
        bandwidthPaint.color = color
        bandwidthPaint.alpha = alpha
        nc.drawPath(bandwidthPath, bandwidthPaint)
    }
}

// Scratch rect for the node highlight arc (single-threaded draw; never escapes a frame).
private val nodeArcRect = android.graphics.RectF()

/** Read-only tilt markers — pivot diamond (frequency) + amount circle. 1:1 with the View. */
private fun drawTiltHandles(nc: Canvas, ctx: PeqDrawContext) {
    val g = ctx.geometry
    val p = ctx.paints
    val d = ctx.density
    val values = ctx.systemValues
    if (values.size != BmwSignalChain.VALUE_COUNT) return
    val enabled = values[NativeBmwDspValues.INDEX_TILT_ENABLED] >= .5f
    val pivotX = g.xForFrequency(values[NativeBmwDspValues.INDEX_TILT_FREQ].toDouble())
    val pivotY = g.yForGain(0.0)
    val amountX = pivotX + 22f * d
    // At the real low-end gain, so the marker sits where the curve's bass shelf levels out.
    val amountY = g.yForGain(
        values[NativeBmwDspValues.INDEX_TILT_AMOUNT].toDouble() * NativeBmwDspValues.TILT_END_GAIN_PER_AMOUNT,
    )
    val paint = if (enabled) p.tiltHandlePaint else p.tiltHandleDimPaint

    nc.drawLine(pivotX, amountY, amountX, amountY, paint)
    nc.drawLine(pivotX, pivotY, pivotX, amountY, paint)

    val r = TILT_HANDLE_DRAW_RADIUS_DP * d
    val diamond = Path().apply {
        moveTo(pivotX, pivotY - r)
        lineTo(pivotX + r, pivotY)
        lineTo(pivotX, pivotY + r)
        lineTo(pivotX - r, pivotY)
        close()
    }
    nc.drawPath(diamond, paint)
    nc.drawCircle(amountX, amountY, r, paint)

    if (!enabled) {
        nc.drawText("TILT BYPASSED", pivotX + r + 6f * d, pivotY - 6f * d, p.tiltLabelPaint)
    }
}

private fun drawGainMeters(nc: Canvas, ctx: PeqDrawContext) {
    val left = ctx.leftMeter ?: return
    val right = ctx.rightMeter ?: return
    val g = ctx.geometry
    val p = ctx.paints
    val d = ctx.density
    val barWidth = 8f * d
    val gap = 4f * d
    val leftBarX = g.right + 5f * d
    val rightBarX = leftBarX + barWidth + gap
    drawMeterBar(nc, p, d, leftBarX, g.top, g.bottom, barWidth, left)
    drawMeterBar(nc, p, d, rightBarX, g.top, g.bottom, barWidth, right)
    nc.drawText("L", leftBarX + barWidth / 2f, g.bottom + 21f * d, p.meterLabelPaint)
    nc.drawText("R", rightBarX + barWidth / 2f, g.bottom + 21f * d, p.meterLabelPaint)
}

private fun drawMeterBar(
    nc: Canvas,
    p: PeqSurfacePaints,
    d: Float,
    x: Float,
    top: Float,
    bottom: Float,
    width: Float,
    meter: PeakHoldMeter,
) {
    nc.drawRect(x, top, x + width, bottom, p.meterTrackPaint)
    val rmsFraction = PeakHoldMeter.fractionFor(meter.rmsDb, METER_FLOOR_DB, METER_CEILING_DB)
    val rmsY = bottom - rmsFraction * (bottom - top)
    nc.drawRect(x, rmsY, x + width, bottom, p.meterRmsPaint)
    val peakFraction = PeakHoldMeter.fractionFor(meter.peakDb, METER_FLOOR_DB, METER_CEILING_DB)
    val peakY = bottom - peakFraction * (bottom - top)
    nc.drawLine(x, peakY, x + width, peakY, p.meterPeakPaint)
    val holdFraction = PeakHoldMeter.fractionFor(meter.holdDb, METER_FLOOR_DB, METER_CEILING_DB)
    val holdY = (bottom - holdFraction * (bottom - top)).coerceIn(top, bottom - 1.5f * d)
    nc.drawRect(x, holdY - 1.5f * d, x + width, holdY + 1.5f * d, p.meterHoldPaint)
}

// --- node hit-testing + detail callout + options menu ----------------------------------------

/** A tapped node: its band, which bank, its global 1-based number, and where it sits in px. */
private class NodeHit(
    val band: ParametricEqBand,
    val bank: BmwPeqBank,
    val number: Int,
    val anchor: Offset,
)

/**
 * Nearest of [bank]'s nodes within [NODE_TOUCH_RADIUS_DP] of [tap], at the same place
 * [drawFocusedNodes] draws them (see [nodeDb]). Only the focused bank's nodes are on
 * screen, so only they can be hit. Numbers are global 1-based (Pre EQ, then Low, Mid, High).
 */
private fun hitTestFocusedBank(
    tap: Offset,
    geometry: PeqPlotGeometry,
    curves: BmwResponseCurves,
    peqState: BmwPeqState,
    bank: BmwPeqBank,
    channelDisplay: PeqChannelDisplay,
    maxFrequency: Double,
    density: Float,
    model: PeqResponseModel,
    showIndividualFilters: Boolean,
    sampleRate: Double,
): NodeHit? {
    val full = peqState.fullRangeBands.toList()
    val low = peqState.lowBandBands.toList()
    val mid = peqState.midBandBands.toList()
    val high = peqState.highBandBands.toList()
    val (bands, numberOffset) = when (bank) {
        BmwPeqBank.FULL -> full to 0
        BmwPeqBank.LOW -> low to full.size
        BmwPeqBank.MID -> mid to full.size + low.size
        BmwPeqBank.HIGH -> high to full.size + low.size + mid.size
    }
    // Mirrors drawFocusedNodes: a silent High band (3-way off) draws no nodes, so none can be hit.
    if (bank == BmwPeqBank.HIGH && !curves.highBranchActive) return null
    // Mirrors drawFocusedNodes: where the nodes are drawn, clear of the tune.
    val placements = placeNodes(
        bands, channelDisplay, nodeCurves(curves, bank), model, showIndividualFilters, sampleRate, maxFrequency,
        geometry, density,
    )
    val radius = NODE_TOUCH_RADIUS_DP * density
    var best: NodeHit? = null
    var bestDistance = Float.MAX_VALUE
    for (n in placements) {
        val distance = hypot(tap.x - n.x, tap.y - n.y)
        if (distance <= radius && distance < bestDistance) {
            bestDistance = distance
            best = NodeHit(n.band, bank, numberOffset + n.index + 1, Offset(n.x, n.y))
        }
    }
    return best
}

private fun bankLabel(bank: BmwPeqBank): String = when (bank) {
    BmwPeqBank.FULL -> "Pre EQ"
    BmwPeqBank.LOW -> "Low Band"
    BmwPeqBank.MID -> "Mid Band"
    BmwPeqBank.HIGH -> "High Band"
}

/** The tapped-node detail card — the [drawInfoCard] content, as a small Compose surface. */
@Composable
private fun PeqNodeCallout(hit: NodeHit, accent: Color, modifier: Modifier = Modifier) {
    val band = hit.band
    // A thin, bright "neon" edge in the node's own colour — accent lifted toward white so it
    // reads as a lit outline around the text body rather than a heavy frame.
    val neon = lerp(accent, Color.White, 0.3f)
    Column(
        modifier = modifier
            .padding(6.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF121316))
            .border(1.dp, neon, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            "#${hit.number} · ${band.filterType.displayLabel} · ${band.channel.displayLabel}",
            color = accent,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
        )
        Text(
            "${band.frequency.roundToInt()} Hz · ${"%+.1f".format(band.gain)} dB · Q ${"%.2f".format(band.q)}",
            color = Color(0xFFE8EAF0),
            fontSize = 14.sp,
        )
        Text("${bankLabel(hit.bank)} band", color = Color(0xFF9AA0AA), fontSize = 14.sp)
    }
}

/** The ⋮ graph-options menu — the Compose replacement for the fragment's `showGraphOptionsPopup`. */
@Composable
private fun PeqGraphOptionsButton(
    mode: PeqGraphMode,
    channelDisplay: PeqChannelDisplay,
    showIndividualFilters: Boolean,
    showConvolver: Boolean,
    options: PeqGraphOptions,
    dbRange: GraphDbRange,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    Box(modifier) {
        IconButton(
            onClick = { expanded = true },
            interactionSource = interactionSource,
            modifier = Modifier.bmwFocusRing(interactionSource),
        ) {
            // material-icons isn't on the classpath here (see PeqBandList) — glyph it.
            Text("⋮", fontSize = 20.sp, color = Color(0xFFB0B2BA))
        }
        GlassMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            GlassItem(
                text = "Show individual filters",
                checked = showIndividualFilters,
                onClick = { options.onShowIndividualFiltersChange(!showIndividualFilters); expanded = false },
            )
            options.onShowConvolverChange?.let { onChange ->
                GlassItem(
                    text = "Show convolver in graphs",
                    checked = showConvolver,
                    onClick = { onChange(!showConvolver); expanded = false },
                )
            }
            GlassNote("Display channel")
            PeqChannelDisplay.entries.forEach { option ->
                GlassItem(
                    text = option.name.lowercase().replaceFirstChar { it.uppercase() },
                    checked = option == channelDisplay,
                    onClick = { options.onChannelDisplayChange(option); expanded = false },
                )
            }
            GlassNote("Response mode")
            PeqGraphMode.entries.forEach { option ->
                GlassItem(
                    text = option.name.lowercase().replaceFirstChar { it.uppercase() },
                    checked = option == mode,
                    onClick = { options.onModeChange(option); expanded = false },
                )
            }
            // Every response graph's (fixed) dB axis; saved, and shared with the crossover graphs.
            GlassNote("dB range")
            GraphDbRange.entries.forEach { option ->
                GlassItem(
                    text = option.label,
                    checked = option == dbRange,
                    onClick = { GraphDbRangeState.set(context, option); expanded = false },
                )
            }
        }
    }
}

// --- draw-call context + reusable scratch -----------------------------------------------------

/** Everything [renderPeqGraph]'s helpers read — the Compose equivalent of the View's fields. */
private class PeqDrawContext(
    val geometry: PeqPlotGeometry,
    val paints: PeqSurfacePaints,
    val glass: PeqGlassPaints,
    val model: PeqResponseModel,
    val modelVersion: Int,
    val density: Float,
    val systemValues: FloatArray,
    peqState: BmwPeqState,
    val activeBank: BmwPeqBank,
    val selectedId: UUID?,
    val channelDisplay: PeqChannelDisplay,
    val showIndividualFilters: Boolean,
    val sampleRate: Double,
    val maxFrequency: Double,
    val mode: PeqGraphMode,
    val showTiltHandles: Boolean = false,
    val showGainMeters: Boolean = false,
    val legendControlsInsetDp: Float = 0f,
    /** 1 = [activeBank] in focus (its curve, filter shapes, nodes); 0 = the full curve. */
    val focus: Float = 1f,
    val calloutBandId: UUID? = null,
    val highlightId: UUID? = null,
    val leftMeter: PeakHoldMeter? = null,
    val rightMeter: PeakHoldMeter? = null,
    /** Identity of the car baseline added to the curves (0 = none), for the static-layer key. */
    val baselineKey: Int = 0,
    /** The house curve on the grid, offset onto the displayed curve (null = none loaded). */
    val house: HouseOverlay? = null,
    /** The legend toggle: draw [house] or only its (dimmed) legend item. */
    val houseShown: Boolean = true,
) {
    val curves: BmwResponseCurves get() = model.curves

    val fullBands: List<ParametricEqBand> = peqState.fullRangeBands.toList()
    val lowBands: List<ParametricEqBand> = peqState.lowBandBands.toList()
    val midBands: List<ParametricEqBand> = peqState.midBandBands.toList()
    val highBands: List<ParametricEqBand> = peqState.highBandBands.toList()

    /** Global 1-based filter numbering: Full, then Low, then Mid, then High — = ParametricEqSurface.bankNumberOffset. */
    fun bankNumberOffset(bank: BmwPeqBank): Int = when (bank) {
        BmwPeqBank.FULL -> 0
        BmwPeqBank.LOW -> fullBands.size
        BmwPeqBank.MID -> fullBands.size + lowBands.size
        BmwPeqBank.HIGH -> fullBands.size + lowBands.size + midBands.size
    }

    fun bandsOf(bank: BmwPeqBank): List<ParametricEqBand> = when (bank) {
        BmwPeqBank.FULL -> fullBands
        BmwPeqBank.LOW -> lowBands
        BmwPeqBank.MID -> midBands
        BmwPeqBank.HIGH -> highBands
    }
}

/** The house curve as drawn: [db] on the curves' grid with [offsetDb] applied (NaN = no data). */
private class HouseOverlay(val source: HouseCurve, val db: DoubleArray, val offsetDb: Double)

/**
 * The calculator + curves + all the reused per-frame scratch, held across recompositions by a
 * `remember`. Mirrors the equivalent private fields on `ParametricEqSurface` (nothing here is
 * reallocated after construction).
 */
private class PeqResponseModel {
    private val calculator = BmwResponseCalculator(SYSTEM_POINT_COUNT)
    // With automatic headroom on, the curves are drawn at the computed headroom, as the engine
    // runs them, not at the saved manual one.
    private val autoHeadroom = AutoHeadroomCalculator()
    val curves = BmwResponseCurves(SYSTEM_POINT_COUNT)

    val bandCascade = BiquadCascade(1)
    val bandAcc = ComplexAcc()
    val fillX = FloatArray(SYSTEM_POINT_COUNT)
    val fillTopY = FloatArray(SYSTEM_POINT_COUNT)
    val fillBottomY = FloatArray(SYSTEM_POINT_COUNT)
    val scratchPath = Path()

    val dryStrokePath = Path()
    val spectrumBars = GraphSpectrumBars()

    // Cached static layers so the per-frame spectrum tick doesn't re-run the grid, the curves,
    // the filter shapes and the glass nodes (the nodes' blur is what pegs a software-GL head
    // unit). `bg` = grid + shading (behind the spectrum), `fg` = curves + nodes + tilt +
    // legend + vignette (in front). Both rebuilt only when a static input changes; the spectrum
    // and the live gain meters draw straight onto the frame between / on top of them.
    var bgBitmap: android.graphics.Bitmap? = null
    var fgBitmap: android.graphics.Bitmap? = null
    val bgCanvas = Canvas()
    val fgCanvas = Canvas()
    var staticKey = Int.MIN_VALUE

    fun recycleBitmaps() {
        bgBitmap?.recycle(); bgBitmap = null
        fgBitmap?.recycle(); fgBitmap = null
        staticKey = Int.MIN_VALUE
    }

    /** Plot geometry on [range], the user's fixed gain window (see [GraphDbRange]); draw and
     *  hit-test both build theirs here, each passing the range it is working with. */
    fun geometry(left: Float, right: Float, top: Float, bottom: Float, maxFrequency: Double, range: GraphDbRange) =
        PeqPlotGeometry(left, right, top, bottom, maxFrequency, range.bottomDb, range.topDb)

    // The house curve resampled onto the curves' grid, kept until the curve or the grid changes.
    private var houseSource: HouseCurve? = null
    private var houseAxis = DoubleArray(0)
    private var houseGrid = DoubleArray(0)
    private val houseOut = DoubleArray(SYSTEM_POINT_COUNT)

    /** Where the legend's house item was last drawn (empty = none): the tap target. */
    val houseLegendHit = RectF()

    /**
     * [house] on the curves' grid, offset so its 200 Hz - 5 kHz mean equals the displayed full
     * curve's (both channels' joint mean with L+R shown). Read at draw time, after [recompute],
     * so the offset follows every EQ, baseline or channel-view change.
     */
    fun houseOverlay(house: HouseCurve, display: PeqChannelDisplay): HouseOverlay {
        val axis = curves.frequencies
        if (house !== houseSource || !houseAxis.contentEquals(axis)) {
            houseGrid = house.onGrid(axis)
            houseAxis = axis.copyOf()
            houseSource = house
        }
        val shown = when (display) {
            PeqChannelDisplay.LEFT -> listOf(curves.sumDb[BmwOutputChannel.LEFT.ordinal])
            PeqChannelDisplay.RIGHT -> listOf(curves.sumDb[BmwOutputChannel.RIGHT.ordinal])
            PeqChannelDisplay.BOTH -> listOf(curves.sumDb[BmwOutputChannel.LEFT.ordinal], curves.sumDb[BmwOutputChannel.RIGHT.ordinal])
        }
        val offset = HouseCurve.alignmentOffset(houseGrid, shown, axis)
        for (i in houseOut.indices) houseOut[i] = houseGrid.getOrElse(i) { Double.NaN } + offset
        return HouseOverlay(house, houseOut, offset)
    }

    /** Bumped by every [recompute]: the static layers' cache key for "the curves changed". */
    var version = 0
        private set

    /** [baseline], when given, is added to every magnitude curve (see [CarBaseline]); [convolver]
     *  is multiplied into the sum when it was computed on this grid (see BmwResponseCalculator). */
    fun recompute(
        values: FloatArray,
        peq: BmwPeqState,
        sampleRate: Double,
        baseline: CarBaseline? = null,
        convolver: ConvolverResponse? = null,
    ) {
        version++
        if (values.size != BmwSignalChain.VALUE_COUNT) return
        val maxFreq = min(20_000.0, sampleRate * 0.5 * 0.999)
        calculator.configureAxis(sampleRate, 20.0, maxFreq)
        calculator.convolver = convolver
        calculator.invalidateAll()
        calculator.compute(autoHeadroom.effectiveValues(values, peq, sampleRate), peq, curves)
        baseline?.applyTo(curves)
    }
}

/**
 * Extra paints for the 10c-ii visual pass (`ANALYZER_VISUAL_SPEC.md` §1–5, §7) — constructed
 * once per composition, reused every frame. Real Gaussian blur comes from [BlurMaskFilter] (the
 * same mechanism `GlassSwitchThumbDrawable` uses); no `RenderEffect` layer juggling.
 */
private class PeqGlassPaints(density: Float) {
    // Band areas: a wash under each band's curve (shader set per band) and its thin outline.
    val bandAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val bandAreaEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    // A focused bank's filters: one gradient-filled shape each from 0 dB, and its outline.
    val filterShapePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val filterEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    // The house-curve overlay: a dashed neutral grey, clear of every channel and bank colour.
    val houseCurvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeJoin = Paint.Join.ROUND
        color = AndroidColor.argb(230, 214, 216, 222)
        pathEffect = DashPathEffect(floatArrayOf(7f * density, 5f * density), 0f)
    }

    // §4: octave-boundary verticals (100 / 1k / 10k) — brighter than the mesh, dimmer than 0 dB.
    val octaveGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = AndroidColor.rgb(92, 96, 106)
    }

    // §3: glass node treatment.
    val nodeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        maskFilter = BlurMaskFilter((6f * density).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
    }
    val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val nodeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    val nodeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    val nodeHighlightArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        strokeCap = Paint.Cap.ROUND
        color = AndroidColor.argb(150, 255, 255, 255)
    }


    // §5: corner vignette; shader rebuilt when the plot rect changes.
    val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    var vignetteKey = Int.MIN_VALUE
}

/** Compose equivalent of `ParametricEqSurface.themeColor` — resolves a `?android:attr` colour. */
private fun themeColor(context: Context, attribute: Int): Int {
    var color = AndroidColor.BLACK
    context.withStyledAttributes(TypedValue().data, intArrayOf(attribute)) {
        color = getColor(0, AndroidColor.BLACK)
    }
    return color
}

@Preview(widthDp = 760, heightDp = 300, backgroundColor = 0xFF0B0B0B, showBackground = true)
@Composable
private fun PeqGraphFramePreview() {
    val values = remember {
        FloatArray(BmwSignalChain.VALUE_COUNT).apply {
            this[NativeBmwDspValues.outputIndex(NativeBmwDspValues.OUTPUT_LOW_LEFT, NativeBmwDspValues.FIELD_CROSSOVER_FREQ)] = 120f
            this[NativeBmwDspValues.outputIndex(NativeBmwDspValues.OUTPUT_MID_LEFT, NativeBmwDspValues.FIELD_CROSSOVER_FREQ)] = 640f
        }
    }
    BmwDspTheme {
        Box(Modifier.fillMaxSize()) {
            PeqGraphFrame(systemValues = values, modifier = Modifier.size(760.dp, 300.dp))
        }
    }
}

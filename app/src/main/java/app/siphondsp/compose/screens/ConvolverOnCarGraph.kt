package app.siphondsp.compose.screens

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.atan2
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import app.siphondsp.dsp.GroupDelay
import androidx.compose.runtime.produceState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.compose.controls.BmwSegmentedControl
import app.siphondsp.compose.controls.DspColors
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.dsp.CarBaseline
import app.siphondsp.dsp.ConvolverResponse
import app.siphondsp.view.BmwDashboardSkin
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

/**
 * The convolver on your car, as group delay: the car baseline's (from the measurement's phase,
 * dashed grey), the running IR's own (cyan; its bulk latency is already taken out by the engine)
 * and the two together (white). Each is smoothed to 1/6 octave and moved so its 1–5 kHz median
 * sits at 0 ms, so a constant delay doesn't hide the shape. Per-band mode draws the three band
 * FIRs in their band colours. Magnitude lives on the PEQ graph. With the convolver off the engine
 * bypasses it (the IR stays loaded), so the IR is drawn faded and dashed as "not applied" and the
 * result is the car as it is.
 */
@Composable
internal fun ConvolverOnCarGraph(enabled: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val holder = remember(context) { PeqStateHolder(context.applicationContext) }
    LaunchedEffect(holder) { holder.loadCarBaseline() }
    val baseline = holder.graphBaseline
    val response = rememberConvolverResponse(show = true, grid = PhaseGrid)
    var side by rememberSaveable { mutableIntStateOf(0) }
    val curves by produceState<DelayCurves?>(null, response, baseline, side) {
        value = withContext(Dispatchers.Default) { response?.let { delayCurves(it, baseline, side) } }
    }
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier.clip(shape).background(Color(0xE60B0C0F)).border(1.5.dp, DspColors.Output, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("CONVOLVER ON YOUR CAR", color = DspColors.Output, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("  · group delay", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            if (!enabled && response != null) {
                Text("  · OFF: IR not applied", color = Color(0xFFFFA24C), fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.weight(1f))
            BmwSegmentedControl(
                options = listOf("L", "R"), selectedIndex = side, onSelect = { side = it },
                optionAccents = listOf(Color(LeftChannelColor), Color(RightChannelColor)),
                modifier = Modifier.width(96.dp), segmentHeight = 28.dp, segmentGap = 4.dp,
            )
        }
        if (response == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    "Load an IR and start the DSP to see its group delay on your car.",
                    color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
            return@Column
        }
        val shown = curves
        if (shown != null) GroupDelayPlot(shown, enabled, Modifier.fillMaxWidth().weight(1f)) else Box(Modifier.fillMaxWidth().weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (response.bands != null) {
                Text("— Low", color = LowColor, fontSize = 10.sp)
                Text("— Mid", color = MidColor, fontSize = 10.sp)
                if (response.bands.size > 2) Text("— High", color = HighColor, fontSize = 10.sp)
                if (shown?.car != null) Text("- - car baseline", color = Muted, fontSize = 10.sp)
            } else {
                Text(if (enabled) "— IR" else "- - IR (off)", color = DspColors.Output, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                if (shown?.car != null) {
                    Text("- - car baseline", color = Muted, fontSize = 10.sp)
                    Text("— result", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
            Box(Modifier.weight(1f))
            Text(
                "peak %+.1f · latency %.1f ms".format(Locale.ROOT, response.peakGainDb, 1000.0 * response.latencyFrames / response.sampleRate),
                color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
            )
        }
        when {
            baseline == null -> Text("Load a car baseline on PEQ (Graph menu) to see the result on your car.", color = Muted, fontSize = 11.sp)
            shown != null && shown.car == null -> Text(
                "This car baseline has no phase column: export it from REW with phase to see the car's group delay.",
                color = Muted, fontSize = 11.sp,
            )
        }
    }
}

/** Smoothed group delay in ms on [DelayGrid], each normalised to 0 ms over 1–5 kHz; NaN where there's nothing to show. */
internal class DelayCurves(val ir: DoubleArray?, val bands: List<DoubleArray>?, val car: DoubleArray?, val result: DoubleArray?)

/** [response]'s and [baseline]'s group delay for [side], and their sum. Off the main thread: the baseline can be 30k points. */
internal fun delayCurves(response: ConvolverResponse, baseline: CarBaseline?, side: Int): DelayCurves {
    fun irDelay(r: ConvolverResponse): DoubleArray {
        val re = r.re[side]
        val im = r.im[side]
        val phase = DoubleArray(re.size) { atan2(im[it], re[it]) }
        val db = DoubleArray(re.size) { 10 * log10((re[it] * re[it] + im[it] * im[it]).coerceAtLeast(1e-20)) }
        return GroupDelay.smooth(GroupDelay.fromPhase(r.frequencies, phase, db), DelayGrid)
    }
    val car = baseline?.measurementFor(side)?.let { m ->
        val phase = m.phaseDeg ?: return@let null
        GroupDelay.smooth(GroupDelay.fromPhase(m.frequencies, DoubleArray(phase.size) { Math.toRadians(phase[it]) }, m.db), DelayGrid)
    }
    val bands = response.bands
    if (bands != null) {
        return DelayCurves(null, bands.map { GroupDelay.normalise(DelayGrid, irDelay(it)) }, car?.let { GroupDelay.normalise(DelayGrid, it) }, null)
    }
    val ir = irDelay(response)
    val result = car?.let { c -> GroupDelay.normalise(DelayGrid, DoubleArray(DelayGrid.size) { ir[it] + c[it] }) }
    return DelayCurves(GroupDelay.normalise(DelayGrid, ir), null, car?.let { GroupDelay.normalise(DelayGrid, it) }, result)
}

/** The group delay axes and [curves]. */
@Composable
internal fun GroupDelayPlot(curves: DelayCurves, enabled: Boolean, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) { drawGroupDelay(curves, enabled, measurer) }
}

/**
 * The y range in ms, fitted both ways to what the curves show: the car's bass delay (often well
 * over +10 ms) and the IR taking it out (below 0). Each curve's outermost [DelayTrim] of points at
 * either end is left out of the fit, so a narrow spike (group delay at a dip in the car's response,
 * not real delay) runs off the edge instead of squashing the rest. With a little room, never past
 * [MinDelayMs]…[MaxDelayMs] and never under [MinSpanMs] tall.
 */
internal fun delayRange(curves: List<DoubleArray>): Pair<Double, Double> {
    var dataLo = Double.POSITIVE_INFINITY
    var dataHi = Double.NEGATIVE_INFINITY
    for (c in curves) {
        val finite = c.filter { it.isFinite() }.sorted()
        if (finite.isEmpty()) continue
        val cut = (finite.size * DelayTrim).toInt()
        dataLo = minOf(dataLo, finite[cut])
        dataHi = maxOf(dataHi, finite[finite.lastIndex - cut])
    }
    if (dataLo > dataHi) return -1.0 to 3.0
    var lo = (dataLo - DelayPadMs).coerceIn(MinDelayMs, MaxDelayMs)
    var hi = (dataHi + DelayPadMs).coerceIn(MinDelayMs, MaxDelayMs)
    if (hi - lo < MinSpanMs) {
        val mid = (hi + lo) / 2
        lo = (mid - MinSpanMs / 2).coerceAtLeast(MinDelayMs)
        hi = (lo + MinSpanMs).coerceAtMost(MaxDelayMs)
        lo = hi - MinSpanMs
    }
    return lo to hi
}

private fun DrawScope.drawGroupDelay(curves: DelayCurves, enabled: Boolean, measurer: androidx.compose.ui.text.TextMeasurer) {
    val left = 34.dp.toPx()
    val bottom = size.height - 16.dp.toPx()
    // Off, the engine bypasses the IR: what you hear is the car as it is.
    val result = if (enabled) curves.result else curves.car
    val plotted = listOfNotNull(curves.ir, curves.car, result) + curves.bands.orEmpty()
    val (lo, hi) = delayRange(plotted)
    fun x(f: Double) = left + (log10(f / DelayGrid.first()) / log10(DelayGrid.last() / DelayGrid.first())).toFloat() * (size.width - left)
    fun y(ms: Double) = ((hi - ms.coerceIn(lo, hi)) / (hi - lo)).toFloat() * bottom
    val label = TextStyle(color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
    val step = when {
        hi - lo <= 6 -> 1.0
        hi - lo <= 15 -> 2.0
        hi - lo <= 40 -> 5.0
        else -> 10.0
    }
    var g = ceil(lo / step) * step
    while (g <= hi + 1e-9) {
        drawLine(if (abs(g) < 1e-9) Color(0xFF3A3F4B) else Color(0xFF1E2128), Offset(left, y(g)), Offset(size.width, y(g)), 1.dp.toPx())
        val text = if (abs(g) < 1e-9) "0 ms" else if (g > 0) "+${g.toInt()}" else "${g.toInt()}".replace('-', '−')
        val t = measurer.measure(text, label)
        drawText(t, topLeft = Offset(left - t.size.width - 4.dp.toPx(), (y(g) - t.size.height / 2).coerceIn(0f, bottom - t.size.height)))
        g += step
    }
    for ((f, s) in listOf(20.0 to "20", 50.0 to "50", 100.0 to "100", 200.0 to "200", 500.0 to "500", 1000.0 to "1k",
        2000.0 to "2k", 5000.0 to "5k", 10000.0 to "10k", 20000.0 to "20k")) {
        drawLine(Color(0xFF1E2128), Offset(x(f), 0f), Offset(x(f), bottom), 1.dp.toPx())
        val t = measurer.measure(s, label)
        drawText(t, topLeft = Offset((x(f) - t.size.width / 2).coerceIn(left, size.width - t.size.width), bottom + 2.dp.toPx()))
    }
    // Gaps (NaN: a stopband or no points) break the line rather than bridging them.
    fun curve(ms: DoubleArray, color: Color, width: Float, dash: Boolean = false) {
        val path = Path()
        var open = false
        for (i in DelayGrid.indices) {
            val v = ms[i]
            if (!v.isFinite()) { open = false; continue }
            if (open) path.lineTo(x(DelayGrid[i]), y(v)) else path.moveTo(x(DelayGrid[i]), y(v))
            open = true
        }
        drawPath(path, color, style = Stroke(width, pathEffect = if (dash) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())) else null))
    }
    curves.car?.let { curve(it, Muted, 1.5.dp.toPx(), dash = true) }
    val bands = curves.bands
    if (bands != null) {
        listOf(LowColor, MidColor, HighColor).forEachIndexed { i, c ->
            bands.getOrNull(i)?.let { curve(it, if (enabled) c else c.copy(alpha = .35f), 2.dp.toPx(), dash = !enabled) }
        }
        return
    }
    curves.ir?.let { curve(it, if (enabled) DspColors.Output else DspColors.Output.copy(alpha = .35f), 2.dp.toPx(), dash = !enabled) }
    result?.let { curve(it, Color.White, 2.5.dp.toPx()) }
}

internal val DelayGrid = DoubleArray(240) { 20.0 * 1000.0.pow(it / 239.0) } // 20 Hz .. 20 kHz
/** The IR is fetched at 1/48 octave so its phase steps are small enough to difference. */
private val PhaseGrid = DoubleArray(481) { 20.0 * 1000.0.pow(it / 480.0) }
private const val MinDelayMs = -30.0
private const val MaxDelayMs = 40.0
/** The share of each curve's points left out of the range fit at either end (its spikes). */
private const val DelayTrim = 0.03
private const val DelayPadMs = 1.0
private const val MinSpanMs = 4.0
private val Muted = Color(0xFF9AA1AB)
private val LowColor = Color(BmwDashboardSkin.LIGHT_BLUE)
private val MidColor = Color(BmwDashboardSkin.MID_BAND_YELLOW)
private val HighColor = Color(BmwDashboardSkin.HIGH_BAND_PINK)

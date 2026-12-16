package app.siphondsp.compose.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.R
import app.siphondsp.compose.controls.ArtGroupHeader
import app.siphondsp.compose.controls.ArtLabel
import app.siphondsp.compose.controls.ArtSwitchRow
import app.siphondsp.compose.controls.BmwSegmentedControl
import app.siphondsp.compose.state.BmwDspState
import app.siphondsp.compose.state.rememberBmwDspState
import app.siphondsp.compose.theme.BmwTheme
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.view.isHeadUnitDisplay

/**
 * Measurement signal generator controls (native sweep/pink noise, PRs #344/#345) -- a standalone
 * screen, deliberately separate from the Measurement capture screen (that one captures/exports raw
 * input+output WAVs; this one drives what's playing in the first place). Reachable from the main
 * overflow menu, same as Measurement Capture.
 *
 * Laid out the same way on both screens (Figma "SiphonDSP Front Panel (from code)", Steppers
 * page): a top bar that is always visible -- three tabs (Signal / Timing ref / Isolation &
 * routing) and the OFF/SWEEP/PINK generator control -- then the chosen tab's two columns, so
 * nothing scrolls.
 *
 * The OFF/SWEEP/PINK segmented control doubles as both the signal-type selector and the
 * start/stop control: `NativeBmwDspProcessor` treats `measGenType == 0` as fully inactive and any
 * other value as "generating right now" (see `processFrame()`), so there's no separate
 * "armed but stopped" state to model in the UI -- picking a type starts it immediately, and OFF
 * stops it. Keeping it in the top bar means the signal can be stopped from any tab.
 *
 * Timing reference (only meaningful while SWEEP is selected) wraps the sweep in a REW Acoustic
 * Timing Reference cycle -- reverse-engineered from real REW-exported measurement files, not
 * REW's own published spec, see `NativeBmwMeasurementGenerator::configureTimingRef()`. Like the
 * generator type itself, its enable toggle uses `preview()` not `commit()` for the same
 * don't-persist-a-surprise-on-restart reason.
 *
 * Routing mutes one channel (for measuring one side) and shows the final L/R output swap (also on
 * the Output page). Band isolation and the per-band mutes went with the band split: the DTX480E
 * mutes its own outputs.
 *
 * Neutral accent colour throughout ([BmwTheme.colors.sliderDefault]) rather than the band
 * colours -- this screen isn't band-specific in that sense.
 */
@Composable
fun SignalGeneratorScreen(modifier: Modifier = Modifier) {
    val dsp = rememberBmwDspState()
    val accent = BmwTheme.colors.sliderDefault
    val headUnit = LocalContext.current.isHeadUnitDisplay()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val type = dsp.get(NativeBmwDspValues.INDEX_MEAS_GEN_TYPE).toInt().coerceIn(0, 2)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (headUnit) 40.dp else 20.dp)
                .padding(top = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BmwSegmentedControl(
                options = listOf("SIGNAL", "TIMING REF", "ROUTING"),
                selectedIndex = tab,
                onSelect = { tab = it },
                optionAccents = List(3) { accent },
                modifier = Modifier.weight(1f, fill = false).width(TabsWidth),
                segmentHeight = 36.dp,
                segmentGap = 4.dp,
            )
            Spacer(Modifier.weight(1f))
            if (headUnit) ArtLabel("Generator", Modifier.padding(end = 16.dp))
            BmwSegmentedControl(
                options = listOf("OFF", "SWEEP", "PINK"),
                selectedIndex = type,
                // preview(), not commit(): the active generator type must stay transient runtime
                // state, never written to disk. Otherwise engine init on the next service/device
                // restart would reload a nonzero type and silently replace normal playback with
                // the test signal with no new user action. Sweep/pink parameters still use
                // onCommit as normal -- only "which generator is currently running" is transient.
                onSelect = { dsp.preview(NativeBmwDspValues.INDEX_MEAS_GEN_TYPE, it.toFloat()) },
                optionAccents = List(3) { accent },
                modifier = Modifier.width(GeneratorWidth),
                segmentHeight = 36.dp,
                segmentGap = 4.dp,
            )
        }
        val left: @Composable () -> Unit
        val right: @Composable () -> Unit
        when (tab) {
            0 -> {
                left = { SweepColumn(dsp, accent, enabled = type == 1) }
                right = { PinkColumn(dsp, accent, enabled = type == 2) }
            }
            1 -> {
                left = { TimingSwitchesColumn(dsp, accent) }
                right = { TimingBandsColumn(dsp, accent, enabled = type == 1 && dsp.isOn(NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_ENABLED)) }
            }
            else -> {
                left = { RoutingColumn(dsp, accent) }
                right = { OutputSwapColumn(dsp, accent) }
            }
        }
        TwoColumns(if (headUnit) 94.dp else 61.dp, left, right, Modifier.weight(1f))
    }
}

/** The tab's two columns side by side and centred; a screen too narrow for both stacks them and
 *  scrolls. */
@Composable
private fun TwoColumns(gap: Dp, left: @Composable () -> Unit, right: @Composable () -> Unit, modifier: Modifier) {
    val column: @Composable (@Composable () -> Unit) -> Unit = { content ->
        Column(Modifier.width(ColumnWidth), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val sideBySide = maxWidth >= ColumnWidth * 2 + gap + 24.dp
        Box(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 18.dp, bottom = 12.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (sideBySide) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    column(left)
                    column(right)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    column(left)
                    column(right)
                }
            }
        }
    }
}

@Composable
private fun SweepColumn(dsp: BmwDspState, accent: Color, enabled: Boolean) {
    ArtGroupHeader("Sweep", accent, Modifier.fillMaxWidth().height(40.dp))
    GenStepper(dsp, "Start", NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_START_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
    GenStepper(dsp, "End", NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_END_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
    GenStepper(dsp, "Duration", NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_DURATION_S, 0.5f..60f, 0.1f, "s", accent, enabled)
    GenStepper(dsp, "Level", NativeBmwDspValues.INDEX_MEAS_GEN_SWEEP_LEVEL_DB, -60f..0f, 1f, "dB", accent, enabled)
}

@Composable
private fun PinkColumn(dsp: BmwDspState, accent: Color, enabled: Boolean) {
    ArtGroupHeader("Pink noise", accent, Modifier.fillMaxWidth().height(40.dp))
    GenStepper(dsp, "Period", NativeBmwDspValues.INDEX_MEAS_GEN_PINK_PERIOD_S, 0.1f..10f, 0.1f, "s", accent, enabled)
    GenStepper(dsp, "Level", NativeBmwDspValues.INDEX_MEAS_GEN_PINK_LEVEL_DB, -60f..0f, 1f, "dB", accent, enabled)
    Note(stringResource(R.string.signal_generator_explainer))
}

@Composable
private fun TimingSwitchesColumn(dsp: BmwDspState, accent: Color) {
    ArtGroupHeader(stringResource(R.string.signal_generator_section_timing_ref), accent, Modifier.fillMaxWidth().height(40.dp))
    ArtSwitchRow(
        label = "Timing sequence",
        checked = dsp.isOn(NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_ENABLED),
        // preview(), not commit(): same reasoning as the OFF/SWEEP/PINK control -- this must
        // never persist as a "resume where I left off" surprise on restart.
        onCheckedChange = { dsp.preview(NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_ENABLED, if (it) 1f else 0f) },
        labelWidth = SwitchLabelWidth,
        modifier = Modifier.fillMaxWidth().height(40.dp),
    )
    ArtSwitchRow(
        label = "Split channels",
        checked = dsp.isOn(NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_SPLIT_CHANNELS),
        onCheckedChange = { dsp.commit(NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_SPLIT_CHANNELS, if (it) 1f else 0f) },
        labelWidth = SwitchLabelWidth,
        modifier = Modifier.fillMaxWidth().height(40.dp),
    )
    Note(stringResource(R.string.signal_generator_timing_ref_explainer))
}

@Composable
private fun TimingBandsColumn(dsp: BmwDspState, accent: Color, enabled: Boolean) {
    ArtGroupHeader("Chirp bands", accent, Modifier.fillMaxWidth().height(40.dp))
    GenStepper(dsp, "Mid start", NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_MID_START_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
    GenStepper(dsp, "Mid end", NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_MID_END_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
    GenStepper(dsp, "Low start", NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_LOW_START_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
    GenStepper(dsp, "Low end", NativeBmwDspValues.INDEX_MEAS_GEN_TIMING_REF_LOW_END_HZ, 10f..24000f, 10f, "Hz", accent, enabled, WideBox)
}

@Composable
private fun RoutingColumn(dsp: BmwDspState, accent: Color) {
    ArtGroupHeader(stringResource(R.string.signal_generator_section_routing), accent, Modifier.fillMaxWidth().height(40.dp))
    Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
        ArtLabel("Channels", Modifier.width(110.dp))
        BmwSegmentedControl(
            options = listOf("BOTH", "MUTE L", "MUTE R"),
            selectedIndex = dsp.get(NativeBmwDspValues.INDEX_CHANNEL_MUTE).toInt().coerceIn(0, 2),
            onSelect = { dsp.commit(NativeBmwDspValues.INDEX_CHANNEL_MUTE, it.toFloat()) },
            optionAccents = List(3) { accent },
            modifier = Modifier.weight(1f),
            segmentHeight = 36.dp,
            segmentGap = 4.dp,
        )
    }
    Note(stringResource(R.string.signal_generator_channel_mute_note))
}

@Composable
private fun OutputSwapColumn(dsp: BmwDspState, accent: Color) {
    ArtGroupHeader(stringResource(R.string.output_swap_title), accent, Modifier.fillMaxWidth().height(40.dp))
    ArtSwitchRow(
        label = stringResource(R.string.output_swap_label),
        checked = dsp.isOn(NativeBmwDspValues.INDEX_OUTPUT_SWAP),
        onCheckedChange = { dsp.commit(NativeBmwDspValues.INDEX_OUTPUT_SWAP, if (it) 1f else 0f) },
        labelWidth = SwitchLabelWidth,
        modifier = Modifier.fillMaxWidth().height(40.dp),
    )
    Note(stringResource(R.string.output_swap_note))
}

/** A label + value box + −/+ row; [boxWidth] widens the box for values up to 24000 Hz, taking
 *  the room from the label column so the row stays [ColumnWidth] wide. */
@Composable
private fun GenStepper(
    dsp: BmwDspState,
    label: String,
    index: Int,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    unit: String,
    accent: Color,
    enabled: Boolean,
    boxWidth: Dp = 96.dp,
) = DspArtSlider(
    dsp, label, index, range, step, unit, accent,
    Modifier.fillMaxWidth().height(48.dp),
    valueWidth = boxWidth,
    labelWidth = ColumnWidth - boxWidth - StepperControlsWidth,
    enabled = enabled,
)

@Composable
private fun Note(text: String) = Text(
    text = text,
    color = Color.White.copy(alpha = 0.5f),
    fontSize = 13.sp,
    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
)

private val ColumnWidth = 333.dp
private val TabsWidth = 520.dp
private val GeneratorWidth = 300.dp
private val WideBox = 110.dp
/** The −/+ pill and the gap before it. */
private val StepperControlsWidth = 87.dp
/** A switch row's label column, which puts the switch at the column's end. */
private val SwitchLabelWidth = 271.dp

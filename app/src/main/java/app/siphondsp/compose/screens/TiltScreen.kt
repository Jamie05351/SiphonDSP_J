package app.siphondsp.compose.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.siphondsp.R
import app.siphondsp.compose.controls.ArtGroupHeader
import app.siphondsp.compose.controls.ArtSideColumnWidth
import app.siphondsp.compose.controls.ArtSideLabelWidth
import app.siphondsp.compose.controls.BmwSegmentedControl
import app.siphondsp.compose.controls.WorkspaceArtBox
import app.siphondsp.compose.controls.artDp
import app.siphondsp.compose.state.BmwDspState
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.compose.state.rememberBmwDspState
import app.siphondsp.compose.theme.BmwDspTheme
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import app.siphondsp.view.BmwDashboardSkin
import app.siphondsp.view.isHeadUnitDisplay

/**
 * Where one row of the page's controls goes: [y] down the head unit's 1280x480 editor space (its
 * position there) and [h] tall in dp. The head unit places the row at that spot in its controls
 * column; the phone stacks the rows in order and uses only [h].
 */
private typealias ControlRow = (y: Int, h: Int) -> Modifier

/**
 * The Tilt page: Tonality Tilt beside the full modelled response (the PEQ graph, with the tilt's
 * read-only handles), so Amount and Pivot show on it as they change. The crossovers that used to
 * share this workspace are the DTX480E's job now. The section switch sits in the column's header;
 * Amount and Pivot stay adjustable while it is off, so they can be set before it is switched on.
 */
@Composable
fun CrossoverTiltPage(modifier: Modifier = Modifier) {
    val dsp = rememberBmwDspState()
    val tiltColor = Color(BmwDashboardSkin.SLIDER_TILT_COLOR)
    val title = stringResource(R.string.bmw_dsp_tilt_section)
    val amount = stringResource(R.string.bmw_dsp_tilt_amount)
    val pivot = stringResource(R.string.bmw_dsp_tilt_pivot)
    var phase by rememberSaveable { mutableStateOf(false) }

    val controls: @Composable (ControlRow) -> Unit = { row ->
        ArtGroupHeader(
            title = title,
            accent = tiltColor,
            modifier = row(80, 40),
            checked = dsp.isOn(NativeBmwDspValues.INDEX_TILT_ENABLED),
            onCheckedChange = { on -> dsp.commit(NativeBmwDspValues.INDEX_TILT_ENABLED, if (on) 1f else 0f) },
        )
        // Shown as the real gain at each end (see TILT_END_GAIN_PER_AMOUNT): +x is x dB more bass
        // and x dB less treble. Stored range -6..6 -> shown -9..9.
        val endGain = NativeBmwDspValues.TILT_END_GAIN_PER_AMOUNT
        DspArtSlider(
            dsp, amount, NativeBmwDspValues.INDEX_TILT_AMOUNT, -6f * endGain..6f * endGain, 0.1f, "dB",
            tiltColor, row(132, 48), displayScale = endGain,
            labelWidth = ArtSideLabelWidth,
        )
        DspArtSlider(dsp, pivot, NativeBmwDspValues.INDEX_TILT_FREQ, 200f..2000f, 1f, "Hz", tiltColor, row(192, 48), labelWidth = ArtSideLabelWidth)
    }

    val graph: @Composable (Modifier) -> Unit = { graphModifier -> TiltGraph(dsp, phase, graphModifier) }
    val picker: @Composable (Modifier) -> Unit = { pickerModifier ->
        BmwSegmentedControl(
            options = listOf("MAG", "PHASE"),
            selectedIndex = if (phase) 1 else 0,
            onSelect = { phase = it == 1 },
            modifier = pickerModifier,
            segmentHeight = 34.dp,
            segmentGap = 4.dp,
        )
    }

    BmwDspTheme {
        if (LocalContext.current.isHeadUnitDisplay()) {
            WorkspaceArtBox(modifier.fillMaxSize()) {
                graph(Modifier.artRect(artDp(GraphX, 76, GraphWidth, 305)))
                Box(Modifier.artRect(artDp(GraphX, 388, GraphWidth, 42)), contentAlignment = Alignment.Center) {
                    picker(Modifier.fillMaxWidth())
                }
                controls { y, h -> Modifier.artRect(artDp(ControlX, y, ArtSideColumnWidth, h)) }
            }
        } else {
            Row(
                modifier = modifier
                    .fillMaxSize()
                    .padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    graph(Modifier.fillMaxWidth().weight(1f))
                    Spacer(Modifier.height(8.dp))
                    picker(Modifier.fillMaxWidth())
                }
                Column(
                    modifier = Modifier
                        .width(ArtSideColumnWidth.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    controls { _, h -> Modifier.fillMaxWidth().height(h.dp) }
                }
            }
        }
    }
}

/** The modelled chain response with the Pre EQ, tilt handles on, car baseline and house curve as the PEQ page shows them. */
@Composable
private fun TiltGraph(dsp: BmwDspState, phase: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val holder = remember(context) { PeqStateHolder(context.applicationContext) }
    LaunchedEffect(holder) { holder.loadCarBaseline(); holder.loadHouseCurve() }
    // A Tune A/B switch, preset or restore replaces the PEQ (and the DSP values) on disk: re-read
    // both, or the graph keeps drawing the old tune until the page is left and reopened.
    LaunchedEffect(holder, dsp) {
        AppEvents.flow.collect { event ->
            when (event) {
                AppEvent.ParametricEqChanged -> holder.refreshFromDisk()
                AppEvent.PresetLoaded, AppEvent.BackupRestored -> {
                    holder.refreshFromDisk()
                    dsp.refreshFromDisk()
                }
                else -> Unit
            }
        }
    }
    val sampleRate = (RootlessAudioProcessorService.nativeBmwPeqSampleRate()?.takeIf { it >= 8000f } ?: 48_000f).toDouble()
    PeqGraph(
        systemValues = dsp.values,
        peqState = holder.peqState,
        selectedBandId = null,
        modifier = modifier,
        mode = if (phase) PeqGraphMode.PHASE else PeqGraphMode.MAGNITUDE,
        showIndividualFilters = false,
        showTiltHandles = true,
        sampleRate = sampleRate,
        showNodeCallout = false,
        carBaseline = holder.graphBaseline,
        houseCurve = holder.houseCurve?.takeIf { holder.showHouseCurve },
    )
}

// Head-unit layout, in the 1280x480 editor's dp: the graph from x 168, then the controls column
// (ArtSideColumnWidth: a label column, then a stepper) ending at x 1250, 30dp after the graph.
private const val ControlX = 1250 - ArtSideColumnWidth
private const val GraphX = 168
private const val GraphWidth = ControlX - 30 - GraphX

package app.siphondsp.compose.screens

import androidx.compose.foundation.layout.widthIn
import app.siphondsp.R
import app.siphondsp.compose.controls.BmwSegmentedControl
import app.siphondsp.compose.controls.GlassButton
import app.siphondsp.compose.controls.GlassButtonKind
import app.siphondsp.compose.controls.GlassChip
import app.siphondsp.compose.controls.GlassDialog
import app.siphondsp.compose.controls.GlassDialogText
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.fillMaxHeight
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.siphondsp.compose.controls.ArtGroupHeader
import app.siphondsp.compose.controls.ArtLabel
import app.siphondsp.compose.controls.ArtSlider
import app.siphondsp.compose.controls.WorkspaceArtBox
import app.siphondsp.compose.controls.artDp
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.compose.state.BmwDspState
import app.siphondsp.compose.state.rememberBmwDspState
import app.siphondsp.compose.theme.BmwDspTheme
import app.siphondsp.interop.ConvolverStatus
import app.siphondsp.model.ConvolverIrStore
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.view.BmwDashboardSkin
import app.siphondsp.view.isHeadUnitDisplay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The stereo FIR after the Pre EQ, tilt and gains (the DTX480E does the band split now). */
@Composable
fun ConvolverScreen(modifier: Modifier = Modifier) {
    val dsp = rememberBmwDspState()
    val context = LocalContext.current.applicationContext
    val ir = rememberIrState(context)
    val controls: @Composable (ConvolverRow) -> Unit = { row -> ConvolverGroup(dsp, ir, row) }
    val impulse: @Composable (ConvolverRow) -> Unit = { row -> IrGroup(ir, dsp, row) }
    BmwDspTheme {
        if (LocalContext.current.isHeadUnitDisplay()) {
            WorkspaceArtBox(modifier.fillMaxSize()) {
                ConvolverOnCarGraph(
                    dsp.isOn(NativeBmwDspValues.INDEX_CONVOLVER_ENABLED),
                    Modifier.artRect(artDp(GraphX, GroupTop, GraphWidth, GraphHeight)),
                )
                controls { y, h -> Modifier.artRect(artDp(LeftX, GroupTop + y, HeadGroupWidth, h)) }
                impulse { y, h -> Modifier.artRect(artDp(RightX, GroupTop + y, HeadGroupWidth, h)) }
            }
        } else {
            PhoneConvolverPage(controls, impulse, modifier) { m ->
                ConvolverOnCarGraph(dsp.isOn(NativeBmwDspValues.INDEX_CONVOLVER_ENABLED), m)
            }
        }
    }
}

/** Where one row of a group goes: [y] dp down the group on the head unit, [h] tall. */
private typealias ConvolverRow = (y: Int, h: Int) -> Modifier

/** The stored IR's name, the running engine's view of it, and the import/clear actions. */
private class ConvolverIrUiState(private val context: Context) {
    var loadError by mutableStateOf<String?>(null)
    var name by mutableStateOf<String?>(null)
    var status by mutableStateOf<ConvolverStatus?>(null)
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var serviceRunning by mutableStateOf(false)

    /** Blocking (file + native mutex): IO dispatcher only. */
    fun refreshBlocking() {
        name = ConvolverIrStore.displayName(context)
        status = RootlessAudioProcessorService.convolverStatus()
        loadError = RootlessAudioProcessorService.convolverLoadError()
        serviceRunning = RootlessAudioProcessorService.nativeBmwPeqHandleReady() != null
    }

    suspend fun importIr(uri: android.net.Uri) = runAction {
        ConvolverIrStore.importIr(context, uri) ?: RootlessAudioProcessorService.reloadConvolverIr()
    }

    suspend fun clear() = runAction {
        ConvolverIrStore.clear(context)
        RootlessAudioProcessorService.reloadConvolverIr()
    }

    private suspend fun runAction(action: () -> String?) {
        if (busy) return
        busy = true
        message = null
        try {
            message = withContext(Dispatchers.IO) {
                val result = action()
                refreshBlocking()
                result
            }
        } finally {
            busy = false
        }
    }
}

@Composable
private fun rememberIrState(context: Context): ConvolverIrUiState {
    val state = remember { ConvolverIrUiState(context) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    // The engine rebuilds the kernel on a stream-rate change and loads the IR at service start,
    // so keep polling while the page is up (off the main thread: the native read waits out a load).
    LaunchedEffect(resumed) {
        while (resumed) {
            withContext(Dispatchers.IO) { state.refreshBlocking() }
            delay(StatusPollMs)
        }
    }
    return state
}

@Composable
private fun ConvolverGroup(dsp: BmwDspState, ir: ConvolverIrUiState, row: ConvolverRow) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    ArtGroupHeader(
        title = "Convolver",
        accent = ConvolverAccent,
        modifier = row(0, HeaderHeight),
        checked = dsp.isOn(NativeBmwDspValues.INDEX_CONVOLVER_ENABLED),
        onCheckedChange = { on -> dsp.commit(NativeBmwDspValues.INDEX_CONVOLVER_ENABLED, if (on) 1f else 0f) },
    )
    ArtSlider(
        label = "Gain",
        value = dsp.get(NativeBmwDspValues.INDEX_CONVOLVER_GAIN),
        valueRange = NativeBmwDspValues.CONVOLVER_MIN_GAIN_DB..NativeBmwDspValues.CONVOLVER_MAX_GAIN_DB,
        step = .5f, unit = "dB", accentColor = ConvolverAccent,
        onPreview = { dsp.preview(NativeBmwDspValues.INDEX_CONVOLVER_GAIN, it) },
        onCommit = { gain -> dsp.commit(NativeBmwDspValues.INDEX_CONVOLVER_GAIN, gain) },
        enabled = !ir.busy, modifier = row(48, 48), labelWidth = 96.dp,
    )
    InfoLine("Stereo IR after the Pre EQ, tilt and gains", row(108, 28))
    val error = ir.message ?: ir.loadError
    when {
        error != null -> InfoLine(error, row(144, 56), color = ErrorColor, maxLines = 2)
        !ir.serviceRunning -> InfoLine("Saved; loads when the DSP engine starts", row(144, 28))
        else -> InfoLine("Active: stereo convolution", row(144, 28), Color.White)
    }
}

@Composable
private fun IrGroup(ir: ConvolverIrUiState, dsp: BmwDspState, row: ConvolverRow) {
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { scope.launch { ir.importIr(it) } }
    }
    ArtGroupHeader("Impulse response", Color.White, row(0, HeaderHeight))
    SlotTile(
        label = "Stereo", file = ir.name, selected = true,
        enabled = !ir.busy, modifier = row(48, SlotHeight),
    ) {}
    val s = ir.status
    val bufferMs = if (s != null && s.streamRate > 0) 1024_000.0 / s.streamRate else 0.0
    val lines = when {
        ir.name == null -> listOf("Load a mono or stereo correction WAV")
        s == null || !ir.serviceRunning -> listOf("Stored; loads when the DSP engine starts")
        !s.loaded -> listOf("Not loaded by the engine")
        else -> listOf(
            "${if (s.channels == 2) "Stereo" else "Mono"}, ${s.sourceRate} Hz, ${s.sourceFrames} samples",
            "${"%.0f".format(s.lengthMs)} ms at ${s.streamRate} Hz; peak ${formatDb(s.peakGainDb.toFloat())}",
            "IR bulk ${"%.1f".format(s.latencyMs)} + buffer ${"%.1f".format(bufferMs)} = ${"%.1f".format(s.latencyMs + bufferMs)} ms",
        )
    }
    lines.forEachIndexed { i, text -> InfoLine(text, row(164 + 26 * i, 26)) }
    Row(row(248, 48), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // "Load…" replaces the stored IR with a WAV.
        GlassChip(if (ir.busy) "Loading…" else "Load…", arrow = false, enabled = !ir.busy, onClick = {
            picker.launch(arrayOf("audio/wav", "audio/x-wav", "audio/wave", "audio/*", "application/octet-stream"))
        })
        // Red, apart at the end: it throws the file away.
        GlassChip("Clear", arrow = false, enabled = !ir.busy && ir.name != null, accent = ErrorColor, onClick = { scope.launch { ir.clear() } })
    }
    s?.error?.let { InfoLine(it, row(330, 28), ErrorColor) }
}

@Composable
private fun InfoLine(text: String, modifier: Modifier, color: Color = InfoColor, maxLines: Int = 1) {
    // One line by default: the head unit's rows are absolutely placed ~30dp apart, so a second
    // line would overlap the next row. Rows given 56dp pass maxLines = 2.
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Text(text, color = color, fontSize = 13.sp, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

/** An IR slot: its name and the file in it, edged in the convolver's blue while it's the one being worked on. */
@Composable
private fun SlotTile(label: String, file: String?, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val source = remember { MutableInteractionSource() }
    Column(
        modifier
            .clip(shape)
            .background(Color(0xFF111216))
            .border(if (selected) 2.dp else 1.dp, if (selected) ConvolverAccent else Color(0xFF353840), shape)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Tab, onClick = onClick)
            .bmwFocusRing(source, cornerRadius = 12.dp)
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(label, color = if (selected) Color.White else Color(0xFFB4B8C2), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(file ?: "No IR", color = if (file != null) InfoColor else Color(0xFF5A5F6A), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Phone: the two groups side by side when they fit, else stacked, then the graph; scrolls. */
@Composable
private fun PhoneConvolverPage(
    left: @Composable (ConvolverRow) -> Unit,
    right: @Composable (ConvolverRow) -> Unit,
    modifier: Modifier,
    graph: @Composable (Modifier) -> Unit,
) {
    val stack: ConvolverRow = { _, h -> Modifier.fillMaxWidth().height(h.dp) }
    val group: @Composable (@Composable (ConvolverRow) -> Unit) -> Unit = { content ->
        Column(Modifier.width(GroupWidth.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content(stack) }
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val sideBySide = maxWidth >= GroupWidth.dp * 2 + PhoneGroupGap + 24.dp
        Box(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (sideBySide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(PhoneGroupGap)) { group(left); group(right) }
                } else {
                    group(left)
                    group(right)
                }
                graph(Modifier.widthIn(max = GroupWidth.dp * 2 + PhoneGroupGap).fillMaxWidth().height(300.dp))
            }
        }
    }
}

private fun formatDb(db: Float): String = "%+.1f dB".format(db)

private val ConvolverAccent = Color(BmwDashboardSkin.LIGHT_BLUE_BRIGHT)
private val InfoColor = Color(0xFF969EA8)
private val ErrorColor = Color(0xFFFF6B6B)
private val CapColor = Color(BmwDashboardSkin.SLIDER_LIMITER_COLOR)
private const val StatusPollMs = 1000L
private const val MaxIrSeconds = "1.36"

// Head-unit layout, in the 1280x480 editor's dp: the IR-on-your-car graph on the left (x 152..626,
// like the Output page's gain budget), then the two 296dp columns (x 646..1250), all starting
// under the toolbar line. The phone keeps 370dp columns.
private const val GroupWidth = 370
private const val HeadGroupWidth = 296
private const val GraphX = 152
private const val GraphWidth = 474
private const val GraphHeight = 384
private const val LeftX = 646
private const val RightX = 954
private const val GroupTop = 76
private const val HeaderHeight = 40
// The stored IR's tile.
private const val SlotHeight = 56
private val PhoneGroupGap = 60.dp

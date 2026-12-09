package app.siphondsp.compose.nav

import android.content.Context
import androidx.compose.runtime.Stable
import app.siphondsp.compose.controls.GlassItem
import app.siphondsp.compose.controls.GlassMenu
import kotlinx.coroutines.CoroutineScope
import android.content.Intent
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.R
import app.siphondsp.activity.EngineLauncherActivity
import app.siphondsp.compose.dialogs.AppDialog
import app.siphondsp.compose.dialogs.AppDialogs
import app.siphondsp.compose.state.SelfTestState
import app.siphondsp.interop.NativeDsp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.siphondsp.compose.state.ENGINE_STATUS_POLL_MS
import app.siphondsp.compose.state.EngineCompare
import app.siphondsp.compose.state.EngineStatusFeed
import app.siphondsp.compose.state.EngineStatusReading
import app.siphondsp.compose.state.rememberSelfTestState
import androidx.compose.runtime.produceState
import app.siphondsp.model.DspStage
import app.siphondsp.model.MeasurementNeutral
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ThreeWayCrossover
import app.siphondsp.model.TuneSlots
import app.siphondsp.utils.extensions.ContextExtensions.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.siphondsp.model.debug.EngineStatus
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import app.siphondsp.service.AudioHealthLog
import app.siphondsp.service.DspHealthBadge
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.view.BmwDashboardSkin
import app.siphondsp.view.DspDestination
import kotlin.math.roundToInt

// Active stages read in the app's "lit" green (the ON/OFF switch's neon); inactive a dim grey.
private val OnColor = Color(BmwDashboardSkin.TOGGLE_ON_GREEN)
private val OffColor = Color(0xFF78808A)
private val WarnColor = Color(0xFFF2B33D)
private val SeparatorColor = Color(0xFF5A6068)

private const val LOG_LINES_SHOWN = 12

/** As large as fits, never above MAX (the page tabs' height) or below MIN. */
private const val MAX_TEXT_SP = 18f
private const val MIN_TEXT_SP = 14f

/** The widest each cell gets: the longest of each cell's labels. The neutral and A/B cells share
 *  a slot (the A/B bypass is held off while measuring), so the wider of the two stands for both. */
private val WorstCaseCells = listOf(
    "Xover 3-way", "Tilt off", "MBC off", "Limiter -12.5 dB", "Bypass -17.5 dB", "Tune B", "● DSP recovering",
)

/**
 * The bypass-state readout on the DSP workspace toolbar line, after the back arrow: the state of
 * the global stages otherwise only visible on their own screen -- the crossover (2-way, 3-way or
 * "Xover off" for the full-range bypass), Tilt, MBC and the master limiter (with its threshold) --
 * each tappable to open the workspace that owns it. While measurement neutral is on, a Neutral
 * cell shows the self-test's verdict (✓ verified, ✗ something still alters the signal, … testing)
 * and opens Native DSP Truth. Otherwise an A/B cell switches the level-matched bypass
 * ([NativeDsp.setCompareBypass]): the untuned input at the tuned chain's loudness, for comparing the
 * two by ear. While on it reads "Bypass <match> dB" in amber; leaving the workspace switches it off,
 * so the car is never left playing untuned. Next to it, a Tune cell swaps between two complete
 * tunes ([TuneSlots]) to compare two ideas; a long press copies the playing tune over the other.
 * Both are hidden while measurement neutral is on.
 *
 * Every one of those is what the native engine reports it is running ([rememberEngineStatus]):
 * with no engine running they read "—". The exception is an edit the engine hasn't installed yet
 * (it installs edits at the start of an audio buffer, so with nothing playing, or only an excluded
 * app, it waits): while one is pending, the stage cells read the saved settings it will install.
 *
 * A last cell shows the audio path's health (DSP ok / idle / starting / recovering / NO AUDIO /
 * DSP off), polled once a second; tapping it opens the details -- reason, underruns, recoveries,
 * the saved event log -- with a Restart button. The log outlives a head-unit reset.
 */
@Composable
fun DspStatusStrip(onOpen: (DspDestination) -> Unit, onOpenTruth: () -> Unit, modifier: Modifier = Modifier, top: androidx.compose.ui.unit.Dp = 25.dp) {
    val context = LocalContext.current
    // The engine's status, the pending edit, the A/B state and the health badge: one shared poll
    // (EngineStatusFeed), running only while the page can be seen.
    val reading by EngineStatusFeed.readings.collectAsStateWithLifecycle()
    val status = reading.status
    val pending = reading.configPending
    val badge = reading.health
    val selfTest by rememberSelfTestState()
    // What a pending edit will install. A preset, profile, revert or backup restore replaces the
    // stored config without a NativeBmwDspUpdated, so those reload it from disk (as HomeRoute does).
    val saved by produceState(remember(context) { NativeBmwDspValues.load(context) }) {
        AppEvents.flow.collect { event ->
            when (event) {
                is AppEvent.NativeBmwDspUpdated ->
                    if (event.values.size == NativeBmwDspValues.SIZE) value = event.values.copyOf()
                AppEvent.PresetLoaded, AppEvent.BackupRestored -> value = NativeBmwDspValues.load(context)
                else -> Unit
            }
        }
    }
    EndComparisonWithPage()

    // Worked out once from the worst case rather than the live text, so the size never jumps as
    // the health cell's label changes.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val maxWidth = dimensionResource(R.dimen.dsp_status_strip_max_width)
    val fontSize = remember(density, maxWidth) {
        val style = TextStyle(fontSize = MAX_TEXT_SP.sp)
        val textPx = WorstCaseCells.sumOf { measurer.measure(it, style).size.width.toDouble() }.toFloat() +
            (WorstCaseCells.size - 1) * measurer.measure("·", style).size.width
        val paddingPx = with(density) { (12.dp * WorstCaseCells.size + 4.dp * (WorstCaseCells.size - 1)).toPx() }
        val roomPx = with(density) { maxWidth.toPx() } - paddingPx
        (MAX_TEXT_SP * (roomPx / textPx).coerceAtMost(1f)).coerceAtLeast(MIN_TEXT_SP).sp
    }

    // Level with the back arrow, which sits [top] down the toolbar line.
    Row(modifier.padding(top = top), verticalAlignment = Alignment.CenterVertically) {
        // An edit still waiting to be installed: show what it will install, not the stale status.
        val engine = status?.let { if (pending) it.withPending(saved) else it }
        val sp = fontSize.value
        val xover = when (val ways = engine?.crossoverWays) {
            null -> "Xover —"
            0 -> "Xover off"
            else -> "Xover $ways-way"
        }
        // Off is the notable state here (a measurement setup), so it is the one lit.
        Cell(xover, if (engine?.crossoverWays == 0) WarnColor else if (engine != null) OnColor else OffColor, sp) {
            onOpen(DspDestination.CROSSOVER_TILT)
        }
        Separator(sp)
        StageCell("Tilt", engine?.let { it.isActive(DspStage.TILT) }, null, sp) { onOpen(DspDestination.CROSSOVER_TILT) }
        Separator(sp)
        StageCell("MBC", engine?.let { it.isActive(DspStage.MBC) }, null, sp) { onOpen(DspDestination.DYNAMICS) }
        Separator(sp)
        // The master limiter lives on the Output workspace.
        StageCell(
            "Limiter", engine?.let { it.isActive(DspStage.MASTER_LIMITER) },
            engine?.limiterThresholdDb?.let { "${formatDb(it)} dB" }, sp,
        ) { onOpen(DspDestination.OUTPUT) }
        if (engine?.measurementNeutral == true) {
            Separator(sp)
            val (mark, color) = when (val t = selfTest) {
                SelfTestState.Running -> "…" to OffColor
                is SelfTestState.Done -> if (t.report.verified) "✓" to OnColor else "✗" to WarnColor
                else -> "?" to WarnColor
            }
            Cell("Neutral $mark", color, sp, onOpenTruth)
        } else if (reading.compare != null) {
            Separator(sp)
            BypassCell(reading, sp)
        }
        if (engine?.measurementNeutral != true) {
            Separator(sp)
            TuneCell(sp)
        }
        Separator(sp)
        val healthColor = when (badge.level) {
            DspHealthBadge.Level.OK -> OnColor
            DspHealthBadge.Level.IDLE -> OffColor
            DspHealthBadge.Level.WARN -> WarnColor
            DspHealthBadge.Level.BAD -> Color(BmwDashboardSkin.M_RED)
        }
        Cell("● ${badge.label}", healthColor, sp) { showHealthDialog(context) }
    }
}

/** "<label> on/off", or "<label> <value>" while on with a [value]; "<label> —" while the engine is unknown ([on] null). */
@Composable
private fun StageCell(label: String, on: Boolean?, value: String?, sp: Float, onClick: () -> Unit) {
    val text = when (on) {
        null -> "$label —"
        true -> if (value != null) "$label $value" else "$label on"
        false -> "$label off"
    }
    Cell(text, if (on == true) OnColor else OffColor, sp, onClick)
}

/** A tap on the A/B cell: what it shows, and the engine's A/B reading when it was tapped. */
private data class CompareTap(val engineAtTap: EngineCompare?, val shown: EngineCompare)

/**
 * A comparison ends when the DSP pages are left, so the car is never left playing the untuned
 * input. Moving from one DSP sub-menu to another keeps it: each page holds the guard, and the
 * bypass only goes off when none has held it for [COMPARE_GRACE_MS] (the next page arrives well
 * within that, whichever order the two pages enter and leave in).
 */
@Composable
private fun EndComparisonWithPage() {
    DisposableEffect(Unit) {
        ComparisonGuard.enter()
        onDispose { ComparisonGuard.leave() }
    }
}

private const val COMPARE_GRACE_MS = 1500L

/** Counts the pages showing a bypass control; main thread only (composition). */
private object ComparisonGuard {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pages = 0
    private val endIfLeft = Runnable { if (pages == 0) RootlessAudioProcessorService.setCompareBypass(false) }

    fun enter() {
        pages++
        handler.removeCallbacks(endIfLeft)
    }

    fun leave() {
        pages = (pages - 1).coerceAtLeast(0)
        if (pages == 0) {
            handler.removeCallbacks(endIfLeft)
            handler.postDelayed(endIfLeft, COMPARE_GRACE_MS)
        }
    }
}

/**
 * The A/B bypass cell, while the engine reports the bypass (nothing otherwise). A tap shows its
 * answer at once and holds it until the engine's A/B reading moves from what it was at the tap
 * (other parts of [reading], such as the health badge, changing don't count), or for two polls if
 * it never does.
 */
@Composable
private fun BypassCell(reading: EngineStatusReading, sp: Float, compact: Boolean = false) {
    var tapped by remember { mutableStateOf<CompareTap?>(null) }
    LaunchedEffect(tapped) {
        if (tapped != null) {
            delay(2 * ENGINE_STATUS_POLL_MS)
            tapped = null
        }
    }
    val compare = tapped?.takeIf { it.engineAtTap == reading.compare }?.shown ?: reading.compare ?: return
    AbCell(compare, sp, compact) {
        val on = !compare.on
        RootlessAudioProcessorService.setCompareBypass(on)
        tapped = CompareTap(engineAtTap = reading.compare, shown = compare.copy(on = on, engaged = false))
    }
}

/**
 * The bypass and Tune A/B cells on their own, for a toolbar that has no room for the whole strip
 * (the PEQ on a phone): so a tune can be compared, by ear or on the graph, without leaving the
 * page. Like the strip, it switches the bypass off when it leaves, and shows nothing of either
 * while measuring.
 */
@Composable
internal fun CompareCells(modifier: Modifier = Modifier, sp: Float = 14f) {
    val reading by EngineStatusFeed.readings.collectAsStateWithLifecycle()
    EndComparisonWithPage()
    if (reading.status?.measurementNeutral == true) return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        BypassCell(reading, sp, compact = true)
        TuneCell(sp)
    }
}

/** "Bypass" in grey while off; "Bypass <match> dB" in amber, outlined, while the untuned input
 *  plays; "Bypass …" in amber, unoutlined, while it's switched on but still waiting for a match
 *  (the tuned chain is still playing). A full 44 dp tall target: it's tapped back and forth while listening, in a car. */
@Composable
private fun AbCell(state: EngineCompare, sp: Float, compact: Boolean, onClick: () -> Unit) {
    val db = state.matchDb
    // Compact (a phone toolbar): the word alone; the colour and the outline still tell the states apart.
    val text = if (!state.on || compact) "Bypass"
        else if (!state.engaged || db == null) "Bypass …"
        else "Bypass ${if (db > 0f) "+" else ""}${formatDb((db * 10f).roundToInt() / 10f)} dB"
    // Lit only while the bypass is on (amber, the untuned input), grey while the tune plays.
    val color = if (state.on) WarnColor else OffColor
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clickable(onClick = onClick)
            .then(if (state.engaged) Modifier.border(1.5.dp, color, RoundedCornerShape(6.dp)) else Modifier)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = color, fontSize = sp.sp, maxLines = 1)
    }
}

/**
 * Tune A/B swapping and copying, with the toasts that report them: one at a time (a second asks
 * while [busy] are ignored). Shared by [TuneCell] and [CompareMenu].
 */
@Stable
private class TuneControl(
    private val context: Context,
    private val scope: CoroutineScope,
    private val activeState: androidx.compose.runtime.State<Int>,
) {
    /** The tune playing, shared by every page ([TuneSlots.activeFlow]), so a new page never shows a stale one. */
    val active: Int get() = activeState.value
    var busy by mutableStateOf(false)
        private set

    /** Play the other tune. */
    fun swap() = start { TuneSlots.switchTo(context.applicationContext, TuneSlots.other(active)) }

    /** Asks first, then replaces the other tune with the one playing now. */
    fun confirmCopyToOther() {
        val from = TuneSlots.name(active)
        val to = TuneSlots.name(TuneSlots.other(active))
        AppDialogs.show(
            AppDialog.Message(
                title = "Copy Tune $from to Tune $to?",
                message = "Tune $to is replaced by the tune playing now (Tune $from), " +
                    "to start a new comparison from it.",
                confirm = "Copy",
                onConfirm = { start { TuneSlots.copyActiveToOther(context.applicationContext) } },
                dismiss = "Cancel",
            ),
        )
    }

    private fun start(action: () -> TuneSlots.Result) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { action() }
            busy = false
            report(result)
        }
    }

    private fun report(result: TuneSlots.Result) {
        when (result) {
            is TuneSlots.Result.Switched -> {
                val name = TuneSlots.name(result.slot)
                context.toast(
                    if (result.copied) "Tune $name created as a copy of Tune ${TuneSlots.name(TuneSlots.other(result.slot))}"
                    else "Playing Tune $name",
                )
            }
            is TuneSlots.Result.Copied ->
                context.toast("Tune ${TuneSlots.name(result.to)} is now a copy of Tune ${TuneSlots.name(result.from)}")
            is TuneSlots.Result.Failed -> context.toast(result.message)
        }
    }
}

@Composable
private fun rememberTuneControl(): TuneControl {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active = TuneSlots.activeFlow(context).collectAsStateWithLifecycle()
    return remember(context, scope, active) { TuneControl(context, scope, active) }
}

/**
 * "Tune A" / "Tune B": tap to swap to the other complete tune, long press to copy the playing tune
 * over the other one. A full 44 dp tall target, like the bypass cell.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TuneCell(sp: Float) {
    val tune = rememberTuneControl()
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .combinedClickable(onClick = tune::swap, onLongClick = tune::confirmCopyToOther)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("Tune ${TuneSlots.name(tune.active)}", color = if (tune.busy) OffColor else OnColor, fontSize = sp.sp, maxLines = 1)
    }
}

/**
 * The bypass and Tune A/B as menu lines, for a phone too narrow for [CompareCells] in its PEQ
 * toolbar. Like the cells, it switches the bypass off when its page goes, and offers neither while
 * measuring.
 */
@Composable
internal fun CompareMenu(expanded: Boolean, onDismiss: () -> Unit) {
    val reading by EngineStatusFeed.readings.collectAsStateWithLifecycle()
    val tune = rememberTuneControl()
    EndComparisonWithPage()
    val measuring = reading.status?.measurementNeutral == true
    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        val compare = reading.compare
        GlassItem("Bypass (A/B)", enabled = compare != null && !measuring, checked = compare?.on == true) {
            RootlessAudioProcessorService.setCompareBypass(compare?.on != true)
            onDismiss()
        }
        val other = TuneSlots.name(TuneSlots.other(tune.active))
        GlassItem("Play Tune $other", enabled = !tune.busy && !measuring) {
            onDismiss()
            tune.swap()
        }
        GlassItem("Copy Tune ${TuneSlots.name(tune.active)} to Tune $other…", enabled = !tune.busy && !measuring) {
            onDismiss()
            tune.confirmCopyToOther()
        }
    }
}

@Composable
private fun Cell(text: String, color: Color, sp: Float, onClick: () -> Unit) {
    Text(
        text,
        color = color,
        fontSize = sp.sp,
        maxLines = 1,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

@Composable
private fun Separator(sp: Float) {
    Text("·", color = SeparatorColor, fontSize = sp.sp, modifier = Modifier.padding(horizontal = 2.dp))
}

/**
 * [this] with the toolbar's stages (crossover, Tilt, MBC, master limiter) as [values] will set
 * them. Measurement neutral overrides stages in the engine; while it is on, the engine's own
 * report is kept.
 */
private fun EngineStatus.withPending(values: FloatArray): EngineStatus {
    if (values.size != NativeBmwDspValues.SIZE || measurementNeutral || MeasurementNeutral.isOn(values)) return this
    fun on(index: Int) = values[index] >= .5f
    val stages = activeStages.toMutableSet()
    fun mark(stage: DspStage, active: Boolean) { if (active) stages += stage else stages -= stage }
    mark(DspStage.TILT, on(NativeBmwDspValues.INDEX_TILT_ENABLED))
    mark(DspStage.MBC, on(NativeBmwDspValues.INDEX_MBC_ENABLED))
    mark(DspStage.MASTER_LIMITER, on(NativeBmwDspValues.INDEX_MASTER_LIMITER_ENABLED))
    return copy(
        activeStages = stages,
        crossoverWays = when {
            on(NativeBmwDspValues.INDEX_CROSSOVER_BYPASS) -> 0
            ThreeWayCrossover.isEnabled(values) -> 3
            else -> 2
        },
        // As the engine will run it: clamped to its -12..0 dB range; a non-finite value (which the
        // engine would refuse) keeps its own report.
        limiterThresholdDb = values[NativeBmwDspValues.INDEX_MASTER_LIMITER_THRESHOLD]
            .takeIf { it.isFinite() }?.coerceIn(-12f, 0f) ?: limiterThresholdDb,
    )
}

private fun formatDb(value: Float): String =
    if (value == value.roundToInt().toFloat()) value.roundToInt().toString() else "%.1f".format(value)

private fun showHealthDialog(context: Context) {
    val snapshot = RootlessAudioProcessorService.pipelineRuntimeSnapshot()
    val badge = DspHealthBadge.evaluate(snapshot)
    val message = buildString {
        appendLine("${badge.label}: ${badge.detail}")
        if (snapshot != null) {
            appendLine()
            appendLine("State: ${snapshot.pipelineHealthState ?: "-"}")
            appendLine(
                "Last audio out: " +
                    if (snapshot.lastFlowAgeMs < 0) "none yet" else "${snapshot.lastFlowAgeMs / 1000} s ago",
            )
            appendLine("Playback sessions processed: ${snapshot.playbackSessions}")
            appendLine("Excluded apps: " + snapshot.excludedApps.ifEmpty { listOf("none") }.joinToString())
            if (snapshot.autoExcludedApps.isNotEmpty()) {
                appendLine("Auto-excluded (block capture): ${snapshot.autoExcludedApps.joinToString()}")
            }
            if (snapshot.excludedPlaying.isNotEmpty()) {
                appendLine("Excluded and playing now: ${snapshot.excludedPlaying.joinToString()}")
            }
            appendLine("Underruns: ${snapshot.underrunCount}")
            appendLine("Recoveries this session: ${snapshot.recoveriesThisSession}")
            appendLine(
                "Recorder: ${if (snapshot.recorderRecording) "recording" else "not recording"}  " +
                    "Track: ${if (snapshot.trackPlaying) "playing" else "not playing"}",
            )
        }
        val log = AudioHealthLog.read(context)
        appendLine()
        if (log.isEmpty()) {
            append("No events recorded yet.")
        } else {
            appendLine("Recent events (newest last):")
            log.takeLast(LOG_LINES_SHOWN).forEach { appendLine(it) }
        }
    }
    AppDialogs.show(
        AppDialog.Message(
            title = "DSP audio health",
            message = message.trimEnd(),
            confirm = if (snapshot == null) "Start audio" else "Restart audio",
            onConfirm = {
                if (snapshot == null || !RootlessAudioProcessorService.requestPipelineRestart()) {
                    // Not running (or gone since the dialog opened): the engine needs a fresh
                    // capture permission, which the launcher activity requests.
                    context.startActivity(
                        Intent(context, EngineLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            },
            dismiss = "Close",
        ),
    )
}

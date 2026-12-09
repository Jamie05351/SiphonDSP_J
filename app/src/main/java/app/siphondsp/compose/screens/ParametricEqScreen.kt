package app.siphondsp.compose.screens

import app.siphondsp.R
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.siphondsp.compose.nav.CompareMenu
import app.siphondsp.compose.controls.GlassButton
import app.siphondsp.compose.controls.GlassButtonKind
import app.siphondsp.compose.controls.GlassDialog
import app.siphondsp.compose.controls.GlassDialogText
import app.siphondsp.compose.controls.GlassDivider
import app.siphondsp.compose.controls.GlassItem
import app.siphondsp.compose.controls.GlassMenu
import app.siphondsp.compose.controls.GlassNote
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.fragment.CarBaselineStore
import app.siphondsp.fragment.PeqApoImport
import app.siphondsp.fragment.PeqBandEditor
import app.siphondsp.fragment.PeqBandEditResult
import app.siphondsp.fragment.PeqGraphPreferences
import app.siphondsp.fragment.PeqScope
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.PeqDiagnosticReport
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import app.siphondsp.utils.extensions.ContextExtensions.toast
import app.siphondsp.view.isHeadUnitDisplay
import kotlinx.coroutines.launch
import timber.log.Timber

/** Graph and full-size filters pages share one holder and retain their swipe/rotary navigation. */
@Composable
fun ParametricEqScreen(holder: PeqStateHolder, modifier: Modifier = Modifier, showSpectrum: Boolean = true) {
    val context = LocalContext.current
    val graphPrefs = remember(context) { PeqGraphPreferences(context) }
    var systemValues by remember { mutableStateOf(NativeBmwDspValues.load(context)) }
    var graphMode by remember { mutableStateOf(graphPrefs.responseMode) }
    var channelDisplay by remember { mutableStateOf(graphPrefs.channelDisplay) }
    var showOverlays by remember { mutableStateOf(graphPrefs.showIndividualFilters) }
    val showConvolver = rememberShowConvolverInGraphs()
    // Capture the edited value, not only the holder identity, in the subcomposed graph lambda.
    val responsePeqState = holder.peqState
    val responseSelection = holder.selectedUuid
    // A saved filter selection is not an instruction to open the inspector on entry.
    var editorId by rememberSaveable(holder.selectedScope) { mutableStateOf<String?>(null) }
    val editorIndex = holder.visibleBands.indexOfFirst { it.uuid.toString() == editorId }

    fun reloadEverything() {
        holder.refreshFromDisk()
        systemValues = NativeBmwDspValues.load(context)
        graphMode = graphPrefs.responseMode
        channelDisplay = graphPrefs.channelDisplay
        showOverlays = graphPrefs.showIndividualFilters
    }
    LaunchedEffect(holder) { holder.loadCarBaseline(); holder.loadHouseCurve() }
    LifecycleResumeEffect(Unit) {
        reloadEverything()
        onPauseOrDispose { }
    }
    LaunchedEffect(holder) {
        AppEvents.flow.collect { event ->
            when (event) {
                is AppEvent.NativeBmwDspUpdated -> event.values.takeIf { it.size == NativeBmwDspValues.SIZE }
                    ?.let { systemValues = it.copyOf() }
                AppEvent.ParametricEqChanged -> holder.refreshFromDisk()
                AppEvent.PresetLoaded, AppEvent.BackupRestored -> { reloadEverything(); editorId = null }
                else -> Unit
            }
        }
    }
    val gutter = if (context.isHeadUnitDisplay()) PeqEdgeGutter else 8.dp
    val pager = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun select(band: app.siphondsp.model.ParametricEqBand) {
        holder.selectedUuid = band.uuid
        editorId = band.uuid.toString()
    }
    Column(
        modifier.fillMaxSize().padding(bottom = PeqBottomClearance)
            .focusRequester(focus).focusGroup()
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val direction = when (event.key) {
                    Key.DirectionLeft -> FocusDirection.Left
                    Key.DirectionRight -> FocusDirection.Right
                    else -> return@onKeyEvent false
                }
                if (focusManager.moveFocus(direction)) return@onKeyEvent true
                val target = if (direction == FocusDirection.Right) 1 else 0
                if (pager.currentPage == target) return@onKeyEvent false
                scope.launch { pager.animateScrollToPage(target) }
                true
            },
    ) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("peq-pages")) { page ->
            if (page == 0) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val wide = maxWidth >= 720.dp || (maxHeight < 360.dp && maxWidth >= 520.dp)
                        // A fixed width plus the gutter that keeps it off the right edge: the head
                        // unit's recessed screen only; a phone's edge is reachable.
                        val editorWidth = PeqInspectorWidth + gutter
                        val editorHeight = (maxHeight * 0.45f).coerceAtMost(260.dp)
                        val graph: @Composable (Modifier) -> Unit = { graphModifier ->
                            PeqGraph(
                                systemValues = systemValues,
                                peqState = responsePeqState,
                                activeBank = holder.selectedScope.bank,
                                selectedBandId = responseSelection,
                                emphasisBandId = holder.visibleBands.getOrNull(editorIndex)?.uuid,
                                // The workspaces' panel: rounded, edged in the workspace's colour.
                                modifier = graphModifier.testTag("peq-response-graph")
                                    .clip(RoundedCornerShape(14.dp))
                                    .border(1.5.dp, PeqControlBlue, RoundedCornerShape(14.dp))
                                    // Inside the edge, so the legend along the top clears the border.
                                    .padding(top = 6.dp, start = 3.dp, end = 3.dp, bottom = 3.dp),
                                mode = graphMode,
                                channelDisplay = channelDisplay,
                                showIndividualFilters = showOverlays,
                                showConvolver = showConvolver,
                                showTiltHandles = true,
                                showGainMeters = false,
                                showSpectrum = showSpectrum,
                                showNodeCallout = false,
                                compactPlotPadding = true,
                                onSelectionCleared = { editorId = null },
                                sampleRate = (RootlessAudioProcessorService.nativeBmwPeqSampleRate() ?: 48_000f).toDouble(),
                                onNodeTapped = ::select,
                                graphOptions = PeqGraphOptions(
                                    onModeChange = { graphMode = it; graphPrefs.responseMode = it; editorId = null },
                                    onChannelDisplayChange = {
                                        channelDisplay = it; graphPrefs.channelDisplay = it; editorId = null
                                    },
                                    onShowIndividualFiltersChange = { showOverlays = it; graphPrefs.showIndividualFilters = it },
                                    onShowConvolverChange = { graphPrefs.showConvolverInGraphs = it },
                                ),
                                carBaseline = holder.graphBaseline,
                                houseCurve = holder.houseCurve,
                                showHouseCurve = holder.showHouseCurve,
                                onShowHouseCurveChange = holder::setHouseCurveShown,
                            )
                        }
                        if (wide) {
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                graph(Modifier.weight(1f).fillMaxHeight())
                                if (editorIndex >= 0) PeqSelectedFilter(holder, editorIndex, { editorId = null }, ::select,
                                    Modifier.width(editorWidth).fillMaxHeight().padding(end = gutter))
                            }
                        } else {
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                graph(Modifier.weight(1f).fillMaxWidth())
                                if (editorIndex >= 0) PeqSelectedFilter(holder, editorIndex, { editorId = null }, ::select,
                                    Modifier.heightIn(max = editorHeight).fillMaxWidth())
                            }
                        }
                    }
                    // 64dp: the filter bar took over the old 24dp bottom clearance for bigger chips.
                    Row(
                        Modifier.fillMaxWidth().height(64.dp).padding(end = gutter).testTag("peq-filter-bar"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column {
                            Text("FILTERS", color = PeqMutedText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text("${holder.visibleBands.size}/${BmwPeqState.MAX_BANDS}", color = PeqControlText,
                                fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                        }
                        Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            holder.visibleBands.forEachIndexed { index, band ->
                                PeqFilterChip(holder.filterNumberOffset + index + 1, band,
                                    selected = band.uuid.toString() == editorId, onClick = { select(band) })
                            }
                            if (holder.visibleBands.size < BmwPeqState.MAX_BANDS) {
                                PeqAddTile {
                                    val previousSelection = holder.selectedUuid
                                    holder.addBand()
                                    if (holder.selectedUuid != previousSelection) {
                                        editorId = holder.selectedUuid?.toString()
                                    }
                                }
                            }
                        }
                        if (holder.selectedScope == PeqScope.FULL) {
                            PeqPreampControl(holder, systemValues,
                                (RootlessAudioProcessorService.nativeBmwPeqSampleRate() ?: 48_000f).toDouble())
                        }
                    }
                }
            } else {
                // Read only: a row opens its filter on the graph page.
                PeqBandList(holder, onOpen = { band ->
                    select(band)
                    scope.launch { pager.animateScrollToPage(0) }
                }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

/** Compact bank selector and the existing backup/file/filter/overlay menus. */
@Composable
fun PeqToolbarActions(holder: PeqStateHolder, modifier: Modifier = Modifier, compareInMenu: Boolean = false) {
    val context = LocalContext.current

    val apoImport = remember(context, holder) {
        val hostContext = context
        PeqApoImport(object : PeqApoImport.Host {
            override val context = hostContext
            override val activeScope get() = holder.selectedScope
            override val state get() = holder.peqState
            override fun applyCandidate(candidate: BmwPeqState, source: String) =
                holder.applyCandidate(candidate, source)
        })
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> if (uris.isNotEmpty()) apoImport.handleApoImport(uris) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri -> uri?.let(apoImport::exportTo) }

    // The complete DSP backup (the restore's confirm dialog comes with it).
    val backup = rememberDspBackup({ holder })

    var pendingDiagnostic by remember { mutableStateOf<String?>(null) }
    val diagnosticExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val report = pendingDiagnostic
        pendingDiagnostic = null
        if (uri != null && report != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(report) }
            }.onSuccess { context.toast("Sanitised PEQ diagnostic report exported") }
                .onFailure {
                    Timber.e(it, "Failed to export PEQ diagnostic report")
                    context.toast("Diagnostic report export failed")
                }
        }
    }

    var showResetConfirm by remember { mutableStateOf(false) }
    var diagnosticReport by remember { mutableStateOf<String?>(null) }
    var copyWholeScopeTarget by remember { mutableStateOf<PeqScope?>(null) }

    // Undo, redo, and one ⋯ menu for what were four chips: the whole-DSP backup, this bank's
    // files, the filter tools and the graph's overlays, each opening its own menu in the same place
    // (one long list would scroll on the 480 dp screen).
    var more by remember { mutableStateOf(false) }
    var backupMenu by remember { mutableStateOf(false) }
    var fileMenu by remember { mutableStateOf(false) }
    var toolsMenu by remember { mutableStateOf(false) }
    var graphMenu by remember { mutableStateOf(false) }
    var compareMenu by remember { mutableStateOf(false) }
    Row(
        modifier = modifier.focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PeqIconButton("↶", "Undo", holder::undo, Modifier.weight(1f), enabled = holder.canUndo)
        PeqIconButton("↷", "Redo", holder::redo, Modifier.weight(1f), enabled = holder.canRedo)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            PeqIconButton("⋯", "More: backup, file, tools, graph", { more = true }, Modifier.fillMaxSize())
            GlassMenu(expanded = more, onDismissRequest = { more = false }) {
                GlassItem("Backup ›", colour = BackupAccent) { more = false; backupMenu = true }
                GlassItem("File ›") { more = false; fileMenu = true }
                GlassItem("Tools ›") { more = false; toolsMenu = true }
                GlassItem("Graph ›") { more = false; graphMenu = true }
                // A phone too narrow for the bypass and Tune A/B in its toolbar has them here.
                if (compareInMenu) GlassItem("Compare ›") { more = false; compareMenu = true }
            }
            if (compareInMenu) CompareMenu(compareMenu) { compareMenu = false }
            BackupMenu(backup, backupMenu) { backupMenu = false }
            FileMenu(
                expanded = fileMenu,
                onDismiss = { fileMenu = false },
                scope = holder.selectedScope.label,
                onImport = { importLauncher.launch(arrayOf("text/plain", "text/*")) },
                onExport = { exportLauncher.launch(holder.selectedScope.fileName) },
                onClear = { showResetConfirm = true },
            )
            FilterToolsMenu(
                toolsMenu, { toolsMenu = false },
                holder, { copyWholeScopeTarget = it }, { message -> context.toast(message) },
                onDiagnostics = {
                    val sampleRate = RootlessAudioProcessorService.nativeBmwPeqSampleRate()
                    val graphPrefs = PeqGraphPreferences(context)
                    diagnosticReport = PeqDiagnosticReport.create(
                        context = context,
                        state = holder.peqState,
                        systemValues = NativeBmwDspValues.load(context),
                        sampleRate = sampleRate,
                        serviceActive = sampleRate != null,
                        nativeHandleReady = RootlessAudioProcessorService.nativeBmwPeqHandleReady(),
                        channelDisplay = graphPrefs.channelDisplay.name,
                        showIndividualFilters = graphPrefs.showIndividualFilters,
                    )
                },
            )
            GraphMenu(holder, graphMenu) { graphMenu = false }
        }
    }

    // --- dialogs -----------------------------------------------------------------------------

    if (showResetConfirm) {
        val full = holder.selectedScope == PeqScope.FULL
        ConfirmDialog(
            title = "Clear ${holder.selectedScope.label}?",
            message = if (full) {
                "Clear every filter from Full Range and reset its preamp to 0 dB?"
            } else {
                "Clear every filter from ${holder.selectedScope.label}?"
            },
            confirmLabel = "Clear",
            onConfirm = { showResetConfirm = false; holder.resetScope() },
            onDismiss = { showResetConfirm = false },
        )
    }

    copyWholeScopeTarget?.let { target ->
        val from = holder.selectedScope
        // Replace throws the target's filters away, so it's the red one; Append is the go-ahead.
        GlassDialog(
            title = "Copy ${from.label} to ${target.label}",
            icon = R.drawable.ic_twotone_add_24dp,
            onDismissRequest = { copyWholeScopeTarget = null },
            buttons = listOf(
                GlassButton("Cancel", GlassButtonKind.Cancel) { copyWholeScopeTarget = null },
                GlassButton("Replace", GlassButtonKind.Danger) {
                    copyWholeScopeTarget = null
                    holder.apply(PeqBandEditor.copyWholeScope(holder.peqState, from, target, append = false))
                },
                GlassButton("Append", GlassButtonKind.Primary) {
                    copyWholeScopeTarget = null
                    holder.apply(PeqBandEditor.copyWholeScope(holder.peqState, from, target, append = true))
                },
            ),
        ) { GlassDialogText("Append keeps ${target.label}'s existing filters. Replace removes them first.") }
    }

    diagnosticReport?.let { report ->
        GlassDialog(
            title = "DSP diagnostic report",
            icon = R.drawable.ic_twotone_troubleshoot_24dp,
            onDismissRequest = { diagnosticReport = null },
            buttons = listOf(
                GlassButton("Close", GlassButtonKind.Cancel) { diagnosticReport = null },
                GlassButton("Export", GlassButtonKind.Primary, icon = R.drawable.ic_twotone_download_24) {
                    pendingDiagnostic = report
                    diagnosticReport = null
                    diagnosticExportLauncher.launch("siphondsp-peq-diagnostic.txt")
                },
            ),
        ) {
            // The report in a sunken well, monospace so its columns line up, scrolling inside it. Up
            // to 260 dp tall, less on a short screen: the dialog gives it only what its buttons leave.
            Text(
                report,
                color = Color(0xFFD1D5DB),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF111216))
                    .border(1.dp, Color(0xFF353840), RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
            )
        }
    }

}

// --- action chips + filter-tools menu ------------------------------------------------------

@Composable
private fun FilterToolsMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    holder: PeqStateHolder,
    onCopyWholeScope: (PeqScope) -> Unit,
    toast: (String) -> Unit,
    onDiagnostics: () -> Unit,
) {
    val scope = holder.selectedScope
    fun run(result: PeqBandEditResult) {
        onDismiss()
        when (holder.apply(result)) {
            PeqBandEditResult.NoMatchingChannel -> toast("No filters on that channel to copy")
            else -> Unit
        }
    }

    Box {
        GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
            // The selected filter first (as before the inspector existed, and on it too): move or
            // copy it to another bank, duplicate it, or reorder it. Then the whole-bank tools.
            val bands = holder.visibleBands
            val selectedIndex = bands.indexOfFirst { it.uuid == holder.selectedUuid }
            if (selectedIndex >= 0) {
                PeqScope.entries.filter { it != scope }.forEach { target ->
                    GlassItem(
                        text = "Move selected to ${target.label}",
                        colour = Color(scopeColour(target)),
                        onClick = {
                            val result = PeqBandEditor.moveFilterToScope(holder.peqState, scope, selectedIndex, target)
                            run(result)
                            // Only once it's really there (apply() keeps the old state if refused).
                            if (result is PeqBandEditResult.Changed && holder.hasBand(target, result.select)) {
                                holder.selectedScope = target
                                holder.selectedUuid = result.select
                            }
                        },
                    )
                }
                PeqScope.entries.filter { it != scope }.forEach { target ->
                    GlassItem(
                        text = "Copy selected to ${target.label}",
                        onClick = { run(PeqBandEditor.copyFilter(holder.peqState, scope, selectedIndex, target)) },
                    )
                }
                GlassItem("Duplicate selected filter", onClick = { run(PeqBandEditor.duplicateFilter(holder.peqState, scope, selectedIndex)) })
                GlassItem("Move selected up", enabled = selectedIndex > 0,
                    onClick = { run(PeqBandEditor.moveFilter(holder.peqState, scope, selectedIndex, selectedIndex - 1)) })
                GlassItem("Move selected down", enabled = selectedIndex < bands.lastIndex,
                    onClick = { run(PeqBandEditor.moveFilter(holder.peqState, scope, selectedIndex, selectedIndex + 1)) })
                GlassDivider()
            } else {
                GlassNote("Select a filter to move, copy or duplicate it")
                GlassDivider()
            }
            PeqScope.entries.filter { it != scope }.forEach { target ->
                GlassItem(
                    text = "Copy all ${scope.label} to ${target.label}…",
                    onClick = { onDismiss(); onCopyWholeScope(target) },
                )
            }
            GlassDivider()
            GlassItem(
                text = "Copy all Left filters to Right",
                onClick = {
                    run(PeqBandEditor.copyChannelFilters(holder.peqState, scope, ParametricEqChannel.LEFT, ParametricEqChannel.RIGHT, replaceBoth = false))
                },
            )
            GlassItem(
                text = "Copy all Right filters to Left",
                onClick = {
                    run(PeqBandEditor.copyChannelFilters(holder.peqState, scope, ParametricEqChannel.RIGHT, ParametricEqChannel.LEFT, replaceBoth = false))
                },
            )
            GlassItem(
                text = "Split Both filters into Left + Right",
                onClick = {
                    run(PeqBandEditor.copyChannelFilters(holder.peqState, scope, ParametricEqChannel.LEFT_RIGHT, ParametricEqChannel.LEFT, replaceBoth = true))
                },
            )
            GlassDivider()
            GlassItem("Diagnostics", icon = R.drawable.ic_twotone_troubleshoot_24dp, onClick = { onDismiss(); onDiagnostics() })
        }
    }
}

/**
 * Load / show / clear the car baseline (see [app.siphondsp.dsp.CarBaseline]): a REW text export of
 * the car measured with this DSP flat or off, per channel or one file for both, which the graph
 * then adds to every curve so it shows the response you'll actually hear.
 */
@Composable
private fun CarBaselineMenu(holder: PeqStateHolder, expanded: Boolean, onDismiss: () -> Unit) {
    // Saveable: the activity can be recreated (memory, day/night) while the picker is open, and
    // a lost side would turn a Left or Right import into one over both channels.
    var pendingSide by rememberSaveable { mutableStateOf(CarBaselineStore.Side.BOTH) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { holder.importCarBaseline(it, pendingSide) }
    }
    fun load(side: CarBaselineStore.Side) {
        onDismiss()
        pendingSide = side
        launcher.launch(arrayOf("text/plain", "text/*", "application/octet-stream"))
    }

    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        val leftName = holder.carBaselineSource(CarBaselineStore.Side.LEFT)
        val rightName = holder.carBaselineSource(CarBaselineStore.Side.RIGHT)
        GlassNote("Left: ${leftName ?: "none"}")
        GlassNote("Right: ${rightName ?: "none"}")
        GlassDivider()
        GlassItem("Load for Left + Right…", onClick = { load(CarBaselineStore.Side.BOTH) })
        GlassItem("Load for Left…", onClick = { load(CarBaselineStore.Side.LEFT) })
        GlassItem("Load for Right…", onClick = { load(CarBaselineStore.Side.RIGHT) })
        GlassDivider()
        GlassItem(
            text = "Show on graph",
            checked = holder.showCarBaseline,
            enabled = holder.carBaseline != null,
            onClick = { onDismiss(); holder.showCarBaselineOnGraph(!holder.showCarBaseline) },
        )
        GlassItem(
            text = "Clear baseline…",
            enabled = holder.carBaseline != null,
            onClick = { onDismiss(); showClearConfirm = true },
        )
    }

    if (showClearConfirm) {
        ConfirmDialog(
            title = "Clear car baseline?",
            message = "Remove the stored Left and Right measurements? The graph goes back to assuming a flat car.",
            confirmLabel = "Clear",
            onConfirm = { showClearConfirm = false; holder.clearCarBaseline() },
            onDismiss = { showClearConfirm = false },
        )
    }
}

/**
 * Load / clear the house curve: a REW-style target (frequency, dB per line) drawn over the graph
 * as a dashed line, lined up with the full curve over 200 Hz - 5 kHz. Display only. Whether it
 * shows is the graph legend's toggle, mirrored here as "Show on graph".
 */
@Composable
private fun HouseCurveMenu(holder: PeqStateHolder, expanded: Boolean, onDismiss: () -> Unit) {
    var showClearConfirm by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { holder.importHouseCurve(it) }
    }

    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        GlassNote("Current: ${holder.houseCurveSource ?: "none"}")
        GlassDivider()
        GlassItem(
            text = "Load house curve…",
            onClick = {
                onDismiss()
                launcher.launch(arrayOf("text/plain", "text/*", "application/octet-stream"))
            },
        )
        // The same toggle as the graph legend's item, here too so rotary / D-pad navigation
        // (which can't reach a tap on the graph) can hide or show it without clearing it.
        GlassItem(
            text = "Show on graph",
            checked = holder.showHouseCurve,
            enabled = holder.houseCurve != null,
            onClick = { onDismiss(); holder.setHouseCurveShown(!holder.showHouseCurve) },
        )
        GlassItem(
            text = "Clear",
            enabled = holder.houseCurve != null,
            onClick = { onDismiss(); showClearConfirm = true },
        )
    }

    if (showClearConfirm) {
        ConfirmDialog(
            title = "Clear house curve?",
            message = "Remove the stored house curve from the graph?",
            confirmLabel = "Clear",
            onConfirm = { showClearConfirm = false; holder.clearHouseCurve() },
            onDismiss = { showClearConfirm = false },
        )
    }
}

/** The whole-DSP backup, lit green as the most important menu: back up, restore, and when it was last saved. */
@Composable
private fun BackupMenu(backup: DspBackupActions, expanded: Boolean, onDismiss: () -> Unit) {
    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        GlassItem("Back up all DSP settings…", icon = R.drawable.ic_twotone_save_24dp, colour = BackupAccent) { onDismiss(); backup.backUp() }
        GlassItem("Restore all DSP settings…", icon = R.drawable.ic_twotone_settings_backup_restore_24dp) { onDismiss(); backup.restore() }
        GlassDivider()
        GlassNote(lastBackupText(backup.lastBackupMs))
    }
}

/** This scope's filters as a file: import, export, and Clear apart in red. */
@Composable
private fun FileMenu(expanded: Boolean, onDismiss: () -> Unit, scope: String, onImport: () -> Unit, onExport: () -> Unit, onClear: () -> Unit) {
    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        GlassItem("Import $scope filters…", icon = R.drawable.ic_twotone_download_24) { onDismiss(); onImport() }
        GlassItem("Export $scope filters…", icon = R.drawable.ic_twotone_save_24dp) { onDismiss(); onExport() }
        GlassDivider()
        GlassItem("Clear $scope…", icon = R.drawable.ic_twotone_delete_24dp, danger = true) { onDismiss(); onClear() }
    }
}

/**
 * The graph's overlays: Car baseline and House curve, each opening its own menu in the same place
 * (one long menu would scroll on the 480 dp screen). A tick shows which are on the graph.
 */
@Composable
private fun GraphMenu(holder: PeqStateHolder, expanded: Boolean, onDismiss: () -> Unit) {
    var baseline by remember { mutableStateOf(false) }
    var house by remember { mutableStateOf(false) }
    GlassMenu(expanded = expanded, onDismissRequest = onDismiss) {
        GlassItem("Car baseline ›", checked = holder.graphBaseline != null) { onDismiss(); baseline = true }
        GlassItem("House curve ›", checked = holder.houseCurve != null && holder.showHouseCurve) { onDismiss(); house = true }
    }
    CarBaselineMenu(holder, baseline) { baseline = false }
    HouseCurveMenu(holder, house) { house = false }
}

private val BackupAccent = Color(0xFF5DCAA5)

@Composable
private fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Red: each one clears something stored (a baseline, a house curve).
    GlassDialog(
        title = title,
        icon = R.drawable.ic_twotone_delete_24dp,
        danger = true,
        onDismissRequest = onDismiss,
        buttons = listOf(
            GlassButton("Cancel", GlassButtonKind.Cancel, onClick = onDismiss),
            GlassButton(confirmLabel, GlassButtonKind.Danger, onClick = onConfirm),
        ),
    ) { GlassDialogText(message) }
}

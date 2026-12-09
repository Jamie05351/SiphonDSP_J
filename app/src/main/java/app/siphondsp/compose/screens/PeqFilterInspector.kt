package app.siphondsp.compose.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.compose.controls.GlassDivider
import app.siphondsp.compose.controls.GlassItem
import app.siphondsp.compose.controls.GlassMenu
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.dsp.AutoHeadroomCalculator
import app.siphondsp.fragment.PeqBandEditResult
import app.siphondsp.fragment.PeqBandEditor
import app.siphondsp.fragment.PeqDialogs
import app.siphondsp.fragment.PeqScope
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.ParametricEqFilterType
import app.siphondsp.utils.extensions.ContextExtensions.toast
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.asinh
import kotlin.math.ln
import kotlin.math.log10

/** Kept clear between the content and the screen's right edge, which the recessed screen's
 *  bezel overhangs: nothing to press there. */
internal val PeqEdgeGutter = 24.dp
private val StripTarget = 44.dp
private val StepperWidth = 184.dp

/**
 * The selected filter's controls, along the bottom of the graph page in place of the filter
 * chips, so the graph keeps its full width: close, the filter's number in its colour, type and
 * channel (tap to choose), on / bypassed, frequency / gain / Q steppers (drag a value to scrub),
 * previous / next, and a ⋯ menu for move / copy to another bank, duplicate, reorder and delete.
 * Scrolls sideways where the page is too narrow for all of it (a phone in landscape).
 */
@Composable
internal fun PeqFilterStrip(
    holder: PeqStateHolder,
    index: Int,
    onClose: () -> Unit,
    onSelect: (ParametricEqBand) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bands = holder.visibleBands
    val band = bands.getOrNull(index) ?: return
    val actions = rememberPeqFilterActions(holder, index)
    val number = holder.filterNumberOffset + index + 1
    val colour = Color(peqFilterColor(number - 1))
    Row(
        modifier.fillMaxHeight().horizontalScroll(rememberScrollState()).testTag("peq-filter-editor"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StripButton("‹ All", "Close filter", true, onClose, Modifier.width(64.dp))
        // Identity: the filter's colour bar and number, its bank and place, bypassed or not.
        Row(Modifier.width(104.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.width(4.dp).height(36.dp).clip(RoundedCornerShape(2.dp)).background(colour))
            Column {
                Text("FILTER $number", color = colour, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("${holder.selectedScope.label.uppercase(Locale.ROOT)} · ${index + 1}/${bands.size}" +
                    if (band.enabled) "" else " · OFF",
                    color = PeqMutedText, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        StripButton(band.filterType.displayLabel, "Filter type ${band.filterType.displayName}", true,
            actions::type, Modifier.width(52.dp))
        ChannelButton(band.channel, actions::channel)
        app.siphondsp.compose.controls.BmwSwitch(
            checked = band.enabled,
            onCheckedChange = { holder.setBandEnabled(index, it) },
            contentDescription = if (band.enabled) "Filter on, tap to bypass" else "Filter bypassed, tap to enable",
        )
        PeqNumericControl("Frequency", formatFrequency(band.frequency), actions::frequency,
            actions::stepFrequency, actions::commit, Modifier.width(StepperWidth), stepWidth = 38.dp,
            valueFontSize = 17.sp, height = 48.dp,
            rangeFraction = (log10(band.frequency / 20.0) / 3.0).toFloat(), rangeColor = colour, scrubbable = true, pill = true)
        PeqNumericControl("Gain", "${signed(band.gain)} dB", actions::gain, actions::stepGain, actions::commit,
            Modifier.width(StepperWidth), stepWidth = 38.dp, valueFontSize = 17.sp, height = 48.dp,
            rangeFraction = ((band.gain + 30.0) / 60.0).toFloat(), rangeCentred = true, rangeColor = colour,
            scrubbable = true, pill = true)
        PeqNumericControl("Q", "Q ${formatPeqValue(band.q)}", actions::q, actions::stepQ, actions::commit,
            Modifier.width(StepperWidth), stepWidth = 38.dp, valueFontSize = 17.sp, height = 48.dp,
            rangeFraction = (ln(band.q / 0.1) / ln(300.0)).toFloat(), rangeColor = colour,
            scrubbable = true, pill = true)
        StripButton("‹", "Previous filter", index > 0, { bands.getOrNull(index - 1)?.let(onSelect) }, Modifier.width(StripTarget))
        StripButton("›", "Next filter", index < bands.lastIndex, { bands.getOrNull(index + 1)?.let(onSelect) }, Modifier.width(StripTarget))
        FilterMenu(holder, index, onClose)
    }
}

/** The channel as its letter, edged in the channel's colour; tap to choose L / L+R / R. */
@Composable
private fun ChannelButton(channel: ParametricEqChannel, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.width(56.dp).height(StripTarget).clip(shape).background(PeqControlFill)
            .border(2.dp, channelBrush(channel), shape)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .bmwFocusRing(source)
            .semantics { contentDescription = "Channel ${channel.displayLabel}, tap to change" },
        contentAlignment = Alignment.Center,
    ) { Text(channel.displayLabel, color = PeqControlText, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
}

/** ⋯: move / copy to another bank, duplicate, move up / down, delete. */
@Composable
private fun FilterMenu(holder: PeqStateHolder, index: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = holder.selectedScope
    var open by remember { mutableStateOf(false) }
    fun run(result: PeqBandEditResult) {
        open = false
        holder.apply(result)
    }
    Box {
        StripButton("⋯", "Filter actions", true, { open = true }, Modifier.width(StripTarget))
        GlassMenu(expanded = open, onDismissRequest = { open = false }) {
            val targets = PeqScope.entries.filter { it != scope }
            // Move: out of this bank and into that one (one undo); the bank tabs follow it.
            targets.forEach { target ->
                GlassItem(
                    text = "Move to ${target.label}",
                    colour = Color(scopeColour(target)),
                    onClick = {
                        val result = PeqBandEditor.moveFilterToScope(holder.peqState, scope, index, target)
                        run(result)
                        // Follow it only once it's really there: apply() keeps the old state when
                        // the engine or the save refuses it (and reports a full bank itself).
                        if (result is PeqBandEditResult.Changed && holder.hasBand(target, result.select)) {
                            onClose()
                            holder.selectedScope = target
                            holder.selectedUuid = result.select
                        }
                    },
                )
            }
            GlassDivider()
            // Copy: a copy there, this one stays.
            targets.forEach { target ->
                GlassItem(
                    text = "Copy to ${target.label}",
                    colour = Color(scopeColour(target)),
                    onClick = { run(PeqBandEditor.copyFilter(holder.peqState, scope, index, target)) },
                )
            }
            GlassDivider()
            GlassItem("Duplicate", onClick = { run(PeqBandEditor.duplicateFilter(holder.peqState, scope, index)) })
            GlassItem("Move up", enabled = index > 0,
                onClick = { run(PeqBandEditor.moveFilter(holder.peqState, scope, index, index - 1)) })
            GlassItem("Move down", enabled = index < holder.visibleBands.lastIndex,
                onClick = { run(PeqBandEditor.moveFilter(holder.peqState, scope, index, index + 1)) })
            GlassDivider()
            GlassItem("Delete filter", danger = true, onClick = {
                open = false
                holder.deleteBand(index)
                onClose()
                context.toast("Filter deleted (Undo restores it)")
            })
        }
    }
}

/** A 44dp button in the strip (close, type, previous, next, ⋯). */
@Composable
private fun StripButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.height(StripTarget).alpha(if (enabled) 1f else .4f).clip(RoundedCornerShape(8.dp)).background(PeqControlFill)
            .clickable(interactionSource = source, indication = null, role = Role.Button, enabled = enabled, onClick = onClick)
            .bmwFocusRing(source)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { Text(label, color = PeqControlText, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
}

internal val ParametricEqFilterType.displayName: String
    get() = when (this) {
        ParametricEqFilterType.PEAKING -> "Peak"
        ParametricEqFilterType.LOW_SHELF -> "Low shelf"
        ParametricEqFilterType.HIGH_SHELF -> "High shelf"
        ParametricEqFilterType.NOTCH -> "Notch"
    }

/** L and R in the graph's L / R curve colours; L+R neutral. */
internal fun channelColour(channel: ParametricEqChannel): Color = when (channel) {
    ParametricEqChannel.LEFT -> Color(LeftChannelColor)
    ParametricEqChannel.RIGHT -> Color(RightChannelColor)
    ParametricEqChannel.LEFT_RIGHT -> PeqControlText
}

/** A bank's colour, as the graph legend and crossover tint use it. */
internal fun scopeColour(scope: PeqScope): Int = when (scope) {
    PeqScope.FULL -> android.graphics.Color.WHITE
    PeqScope.LOW -> app.siphondsp.view.BmwDashboardSkin.LIGHT_BLUE
    PeqScope.MID -> app.siphondsp.view.BmwDashboardSkin.MID_BAND_YELLOW
    PeqScope.HIGH -> app.siphondsp.view.BmwDashboardSkin.HIGH_BAND_PINK
}

/** Bandwidth in octaves for a bell or notch (a shelf's Q isn't a bandwidth). */
internal fun bandwidthOctaves(q: Double): Double = 2.0 / ln(2.0) * asinh(1.0 / (2.0 * q))

internal fun formatFrequency(hz: Double): String =
    if (hz >= 1000.0) "${formatPeqValue(hz / 1000.0)} kHz" else "${formatPeqValue(hz)} Hz"

private fun signed(value: Double): String = (if (value > 0) "+" else "") + formatPeqValue(value)

// --- filter bar -----------------------------------------------------------------------------------

/**
 * 64dp filter bar chip, as wide as its contents: a bar in the filter's colour, its number, type
 * and channel, then its frequency and gain (boosts red, cuts lime). Edged in a thin neon line of
 * its channel's colour (L purple, R green, L+R purple into green); thicker while selected.
 */
@Composable
internal fun PeqFilterChip(
    number: Int,
    band: ParametricEqBand,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val colour = Color(peqFilterColor(number - 1))
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier.fillMaxHeight()
            .alpha(if (band.enabled) 1f else .5f)
            .clip(shape)
            .background(Color(0xFF111216))
            .border(if (selected) 2.5.dp else 1.dp, channelBrush(band.channel), shape)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .bmwFocusRing(source)
            .testTag("peq-filter-chip-$number")
            .semantics(mergeDescendants = true) {
                this.selected = selected
                contentDescription = "Filter $number ${band.filterType.displayName} ${band.channel.displayLabel}" +
                    if (band.enabled) "" else " bypassed"
            }
            .padding(start = 5.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight(.62f).clip(RoundedCornerShape(2.dp)).background(colour))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("%02d".format(Locale.ROOT, number), color = PeqControlText, fontSize = 18.sp,
                    fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                Text(if (band.enabled) band.filterType.displayLabel else "${band.filterType.displayLabel}·off",
                    color = PeqMutedText, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(if (band.channel == ParametricEqChannel.LEFT_RIGHT) "LR" else band.channel.displayLabel,
                    color = if (band.channel == ParametricEqChannel.LEFT_RIGHT) PeqControlText else channelColour(band.channel),
                    fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            val hz = if (band.frequency >= 1000.0) "${formatPeqValue(band.frequency / 1000.0)}k" else formatPeqValue(band.frequency)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(hz, color = PeqControlText, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, maxLines = 1)
                Text(signed(band.gain), color = peqGainColour(band.gain), fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, maxLines = 1)
            }
        }
    }
}

/** "+ Add": a dashed tile beside the filter tiles. */
@Composable
internal fun PeqAddTile(onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier.width(80.dp).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(Color(0xFF111216))
            .drawBehind {
                drawRoundRect(
                    PeqControlBlue.copy(alpha = .7f), style = Stroke(1.5.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx()),
                )
            }
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .bmwFocusRing(source),
        contentAlignment = Alignment.Center,
    ) { Text("+ Add", color = PeqControlText, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
}

/**
 * Pre EQ preamp (the same value the Output page sets) with the loudest point of the response it
 * leads to after the engine's headroom: green while it stays at or below 0 dBFS, red when it clips.
 */
@Composable
internal fun PeqPreampControl(holder: PeqStateHolder, systemValues: FloatArray, sampleRate: Double, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val dialogs = remember(context) { PeqDialogs(context) }
    val state = holder.peqState
    // Off the main thread and debounced: every scrub / hold-step preview replaces peqState, and the
    // peak search runs full response passes. A restart cancels the pending run; the last value
    // stays shown meanwhile. One calculator per run, since AutoHeadroomCalculator isn't thread-safe
    // and a cancelled run may still be finishing on the background thread.
    val peakState = produceState<Double?>(null, state, systemValues, sampleRate) {
        if (systemValues.size != NativeBmwDspValues.SIZE) { value = null; return@produceState }
        delay(PEAK_DEBOUNCE_MS)
        value = withContext(Dispatchers.Default) {
            runCatching {
                val calculator = AutoHeadroomCalculator()
                val effective = calculator.effectiveValues(systemValues, state, sampleRate)
                calculator.peakDb(systemValues, state, sampleRate) + effective[NativeBmwDspValues.INDEX_HEADROOM]
            }.getOrNull()
        }
    }
    Row(modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PeqNumericControl(
            "Preamp", "${signed(state.preampDb.toDouble())} dB",
            onValueClick = {
                dialogs.showValueInput("Preamp", state.preampDb.toDouble(), PREAMP_MIN_DB, PREAMP_MAX_DB, "dB") { value ->
                    holder.setPreamp(value.toFloat())
                }
            },
            onStep = { direction, times ->
                val next = (holder.peqState.preampDb + direction * times * 0.5f)
                    .coerceIn(PREAMP_MIN_DB.toFloat(), PREAMP_MAX_DB.toFloat())
                holder.previewPreamp(next)
            },
            onCommit = { holder.commitPreview("preamp_step") },
            modifier = Modifier.width(240.dp), stepWidth = 40.dp, valueFontSize = 16.sp, height = 48.dp,
            accent = PreampAccent, pill = true,
            // The label inside the value box, at its left: no separate label beside it.
            trailing = "Preamp",
        )
        Column(
            Modifier.fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(PeqControlFill).padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            val outputPeakDb = peakState.value
            Text("PEAK", color = PeqMutedText, fontSize = 10.sp, fontWeight = FontWeight.Medium)
            val clipping = outputPeakDb != null && outputPeakDb > 0.05
            Text(
                outputPeakDb?.let { "${signed(String.format(Locale.ROOT, "%.1f", it).toDouble())} dBFS" } ?: "—",
                color = when {
                    outputPeakDb == null -> PeqMutedText
                    clipping -> Color(0xFFFF4D4D)
                    else -> Color(RightChannelColor)
                },
                fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace,
            )
        }
    }
}

private const val PREAMP_MIN_DB = -30.0
private val PreampAccent = Color(app.siphondsp.view.BmwDashboardSkin.LIGHT_BLUE_BRIGHT)
private const val PEAK_DEBOUNCE_MS = 150L
private const val PREAMP_MAX_DB = 12.0

/** How many filters each bank holds, for the bank tabs. */
internal fun BmwPeqState.bandCount(scope: PeqScope): Int = PeqBandEditor.bandsFor(this, scope).size

package app.siphondsp.compose.screens

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.model.BmwPeqState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqChannel

/**
 * One aligned line per filter, within the viewport; only additional lines scroll. The values are
 * plain boxes (tap one for exact entry) and the channel letters are in their colours. When the
 * page is wide enough, two filters share a line (1|2, 3|4, ...), each half with its own header.
 */
@Composable
fun PeqBandList(
    holder: PeqStateHolder,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val bands = holder.visibleBands
    BoxWithConstraints(modifier.fillMaxWidth().testTag("peq-filter-table")) {
        val columns = if (maxWidth >= TwoColumnMinWidth) 2 else 1
        val columnWidth = (maxWidth - ColumnGap * (columns - 1)) / columns
        val compact = columnWidth < 480.dp
        val spec = BandRowSpec(
            compact = compact,
            numberWidth = if (compact) 20.dp else 24.dp,
            buttonWidth = if (compact) 32.dp else 44.dp,
            parameterGap = if (columnWidth >= 900.dp) 20.dp else 8.dp,
            fontSize = if (compact) 14.sp else if (columnWidth < 900.dp) 16.sp else 20.sp,
            parameterWeights = if (compact) listOf(1f, 1f, 1f) else listOf(1.15f, 1f, .85f),
        )
        val lines = bands.indices.chunked(columns)
        LaunchedEffect(holder.selectedScope, holder.selectedUuid, columns) {
            val selected = bands.indexOfFirst { it.uuid == holder.selectedUuid }
            if (selected < 0) return@LaunchedEffect
            val line = selected / columns
            val key = lineKey(bands, lines[line])
            val layout = listState.layoutInfo
            val row = layout.visibleItemsInfo.firstOrNull { it.key == key }
            if (row == null) {
                listState.animateScrollToItem(line)
            } else if (row.offset < layout.viewportStartOffset) {
                listState.animateScrollBy((row.offset - layout.viewportStartOffset).toFloat())
            } else if (row.offset + row.size > layout.viewportEndOffset) {
                listState.animateScrollBy((row.offset + row.size - layout.viewportEndOffset).toFloat())
            }
        }
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            Row(Modifier.fillMaxWidth().height(32.dp), horizontalArrangement = Arrangement.spacedBy(ColumnGap)) {
                repeat(columns) { BandHeader(spec, Modifier.weight(1f)) }
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(lines, key = { line -> lineKey(bands, line) }) { line ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ColumnGap)) {
                        line.forEach { index -> BandRow(holder, index, bands[index], spec, Modifier.weight(1f)) }
                        // An odd last filter keeps its half width.
                        repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                if (bands.size < BmwPeqState.MAX_BANDS) {
                    item(key = "add-filter") {
                        PeqActionButton("+ Add filter", holder::addBand, Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

/** Two filters share a line from this width: each half still has room for its values. */
private val TwoColumnMinWidth = 1000.dp
private val ColumnGap = 24.dp

private fun lineKey(bands: List<ParametricEqBand>, line: List<Int>) =
    line.joinToString("|") { bands[it].uuid.toString() }

private class BandRowSpec(
    val compact: Boolean,
    val numberWidth: Dp,
    val buttonWidth: Dp,
    val parameterGap: Dp,
    val fontSize: TextUnit,
    val parameterWeights: List<Float>,
)

@Composable
private fun BandHeader(spec: BandRowSpec, modifier: Modifier) {
    Row(modifier.fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        TableHeading("#", Modifier.width(spec.numberWidth))
        TableHeading("CH", Modifier.width(spec.buttonWidth))
        TableHeading("TYPE", Modifier.width(spec.buttonWidth))
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(spec.parameterGap)) {
            listOf(if (spec.compact) "Hz" else "FREQUENCY", if (spec.compact) "dB" else "GAIN", "Q").forEachIndexed { i, label ->
                TableHeading(label, Modifier.weight(spec.parameterWeights[i]))
            }
        }
        TableHeading("", Modifier.width(spec.buttonWidth))
    }
}

@Composable
private fun BandRow(holder: PeqStateHolder, index: Int, band: ParametricEqBand, spec: BandRowSpec, modifier: Modifier) {
    val actions = rememberPeqFilterActions(holder, index)
    val number = holder.filterNumberOffset + index + 1
    // A bypassed filter's row is dimmed, as its chip and graph node are. The selected row is
    // edged and tinted in the app's selection blue (as a selected button), clear at a glance.
    val selected = band.uuid == holder.selectedUuid
    val shape = RoundedCornerShape(10.dp)
    Row(modifier.alpha(if (band.enabled) 1f else .5f)
        .then(if (selected) Modifier.clip(shape).background(PeqControlBlue.copy(alpha = .18f))
            .border(1.5.dp, PeqControlBlue, shape) else Modifier)
        .padding(vertical = 6.dp).testTag("peq-filter-row-$number"),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$number", color = Color(peqFilterColor(number - 1)),
            textAlign = TextAlign.Center, modifier = Modifier.width(spec.numberWidth))
        ChannelTile(band.channel, actions::channel, Modifier.width(spec.buttonWidth))
        PeqActionButton(band.filterType.displayLabel, actions::type, Modifier.width(spec.buttonWidth), contentPadding = 2.dp)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(spec.parameterGap)) {
            val frequency = if (spec.compact && band.frequency >= 1000.0) "${formatPeqValue(band.frequency / 1000.0)}k"
                else formatPeqValue(band.frequency)
            PeqNumericControl("Filter $number frequency", if (spec.compact) frequency else "$frequency Hz",
                actions::frequency, actions::stepFrequency, actions::commit, Modifier.weight(spec.parameterWeights[0]),
                showSteppers = false, valueFontSize = spec.fontSize)
            PeqNumericControl("Filter $number gain", formatPeqValue(band.gain) + if (spec.compact) "" else " dB",
                actions::gain, actions::stepGain, actions::commit, Modifier.weight(spec.parameterWeights[1]),
                showSteppers = false, valueFontSize = spec.fontSize)
            PeqNumericControl("Filter $number Q", formatPeqValue(band.q),
                actions::q, actions::stepQ, actions::commit, Modifier.weight(spec.parameterWeights[2]),
                showSteppers = false, valueFontSize = spec.fontSize)
        }
        PeqActionButton("×", { holder.deleteBand(index) }, Modifier.width(spec.buttonWidth), contentPadding = 2.dp)
    }
}

/**
 * The channel button: the same dark button as TYPE beside it, its letters in the channel colours
 * (L purple, R green; "L+R" has both, the "+" in the button's own text colour). Tapping cycles the
 * channel.
 */
@Composable
private fun ChannelTile(channel: ParametricEqChannel, onClick: () -> Unit, modifier: Modifier) {
    val left = Color(LeftChannelColor)
    val right = Color(RightChannelColor)
    val label = buildAnnotatedString {
        when (channel) {
            ParametricEqChannel.LEFT -> withStyle(SpanStyle(color = left)) { append("L") }
            ParametricEqChannel.RIGHT -> withStyle(SpanStyle(color = right)) { append("R") }
            ParametricEqChannel.LEFT_RIGHT -> {
                withStyle(SpanStyle(color = left)) { append("L") }
                withStyle(SpanStyle(color = PeqControlText)) { append("+") }
                withStyle(SpanStyle(color = right)) { append("R") }
            }
        }
    }
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier.height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(PeqControlFill)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .bmwFocusRing(interaction),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun TableHeading(label: String, modifier: Modifier) {
    Text(label, color = PeqMutedText, fontSize = 12.sp, maxLines = 1,
        textAlign = TextAlign.Center, modifier = modifier)
}

package app.siphondsp.compose.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.compose.controls.bmwFocusRing
import app.siphondsp.compose.state.PeqStateHolder
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqChannel

/**
 * The filters page: every filter in the selected bank at a glance, read only, in frequency order
 * (left to right on the graph). Each row is the filter's badge (number, colour, channel ring),
 * then its type, frequency, gain (boosts red, cuts lime), Q and channel. Tuning is on
 * the graph page: tapping a row opens that filter there ([onOpen]). Two columns where the page is
 * wide enough, so a full bank fits without scrolling.
 */
@Composable
fun PeqBandList(
    holder: PeqStateHolder,
    onOpen: (ParametricEqBand) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bands = holder.visibleBands
    val offset = holder.filterNumberOffset
    // Numbers stay the graph's (bank order); only the listing is by frequency.
    val rows = bands.mapIndexed { index, band -> offset + index + 1 to band }
        .sortedWith(compareBy({ it.second.frequency }, { it.first }))
    BoxWithConstraints(modifier.fillMaxSize().testTag("peq-filter-table")) {
        // Two columns on the head unit (a full bank of 16 fits); one on a phone in landscape.
        val columns = if (maxWidth >= 1000.dp) 2 else 1
        // Below this a row shows its type short (PK, LS, HS, NO) instead of in full.
        val compact = (maxWidth - 10.dp * (columns - 1)) / columns < 480.dp
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ListHeader(bands.size, compact)
            if (rows.isEmpty()) {
                Text("No filters in this bank. Add one with + Add on the graph page.",
                    color = PeqMutedText, fontSize = 15.sp, modifier = Modifier.padding(top = 12.dp))
            }
            Row(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Column by column (down the first, then the second), so frequency reads in order.
                val perColumn = (rows.size + columns - 1) / columns
                repeat(columns) { column ->
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        rows.drop(column * perColumn).take(perColumn).forEach { (number, band) ->
                            FilterRow(number, band, band.uuid == holder.selectedUuid, compact) { onOpen(band) }
                        }
                    }
                }
            }
        }
    }
}

/** The count and a key to the colours: ring = channel, centre = filter, boost / cut. */
@Composable
private fun ListHeader(count: Int, compact: Boolean) {
    Row(Modifier.fillMaxWidth().height(28.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("$count/${BmwPeqState.MAX_BANDS} FILTERS", color = PeqControlText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        if (!compact) Text("by frequency · tap one to open it on the graph", color = PeqMutedText, fontSize = 13.sp, maxLines = 1)
        Spacer(Modifier.weight(1f))
        KeyRing(ParametricEqChannel.LEFT, "L")
        KeyRing(ParametricEqChannel.RIGHT, "R")
        KeyRing(ParametricEqChannel.LEFT_RIGHT, "L+R")
        Text("boost", color = PeqBoostColour, fontSize = 13.sp)
        Text("cut", color = PeqCutColour, fontSize = 13.sp)
    }
}

@Composable
private fun KeyRing(channel: ParametricEqChannel, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
            val stroke = androidx.compose.ui.graphics.drawscope.Stroke(2.5.dp.toPx())
            val r = size.minDimension / 2f - stroke.width / 2f
            val topLeft = androidx.compose.ui.geometry.Offset(center.x - r, center.y - r)
            val arc = androidx.compose.ui.geometry.Size(r * 2f, r * 2f)
            when (channel) {
                ParametricEqChannel.LEFT -> drawCircle(Color(LeftChannelColor), r, style = stroke)
                ParametricEqChannel.RIGHT -> drawCircle(Color(RightChannelColor), r, style = stroke)
                ParametricEqChannel.LEFT_RIGHT -> {
                    drawArc(Color(LeftChannelColor), 90f, 180f, false, topLeft, arc, style = stroke)
                    drawArc(Color(RightChannelColor), 270f, 180f, false, topLeft, arc, style = stroke)
                }
            }
        }
        Text(label, color = PeqControlText, fontSize = 13.sp)
    }
}

@Composable
private fun FilterRow(number: Int, band: ParametricEqBand, selected: Boolean, compact: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().height(40.dp)
            // A bypassed filter's row is dimmed, as its chip and graph node are.
            .alpha(if (band.enabled) 1f else .5f)
            .clip(shape)
            .background(PeqPanelFill)
            .then(if (selected) Modifier.border(BorderStroke(1.5.dp, Color(peqFilterColor(number - 1))), shape) else Modifier)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .bmwFocusRing(source)
            .testTag("peq-filter-row-$number")
            .semantics(mergeDescendants = true) {
                contentDescription = "Filter $number, ${band.filterType.displayName}, ${band.channel.displayLabel}, " +
                    "${formatPeqValue(band.frequency)} hertz, ${formatPeqValue(band.gain)} dB, Q ${formatPeqValue(band.q)}" +
                    if (band.enabled) "" else ", bypassed"
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        PeqFilterBadge(number, band.channel, size = 30.dp)
        // The type in words (short where the row is narrow): no shape icons. A bypassed filter
        // says so on its own line underneath, so "off" is never the part that gets cut short.
        Column(Modifier.width(if (compact) 44.dp else 92.dp)) {
            Text(if (compact) band.filterType.displayLabel else band.filterType.displayName,
                color = PeqMutedText, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (!band.enabled) {
                Text("OFF", color = PeqMutedText, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    lineHeight = 11.sp, maxLines = 1)
            }
        }
        Text("${formatPeqValue(band.frequency)} Hz", color = PeqControlText, fontSize = 17.sp,
            fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1.15f))
        Text("${signedGain(band.gain)} dB", color = peqGainColour(band.gain), fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
        Text("Q ${formatPeqValue(band.q)}", color = PeqControlText, fontSize = 15.sp, maxLines = 1,
            modifier = Modifier.weight(.8f))
        Text(band.channel.displayLabel, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            color = channelColour(band.channel), modifier = Modifier.width(34.dp))
    }
}

private fun signedGain(value: Double): String = (if (value > 0) "+" else "") + formatPeqValue(value)

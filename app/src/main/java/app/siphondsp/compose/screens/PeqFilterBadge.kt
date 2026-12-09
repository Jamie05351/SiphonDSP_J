package app.siphondsp.compose.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.ParametricEqFilterType

/** A boost's gain, in the chips and the filter list. */
internal val PeqBoostColour = Color(0xFFFF6B6B)

/** A cut's gain. (Green is a cut, which is why the R channel is cyan, not green.) */
internal val PeqCutColour = Color(0xFF5BE37A)

/** Boosts red, cuts green, 0 dB neutral. */
internal fun peqGainColour(gain: Double): Color = when {
    gain > 0.0 -> PeqBoostColour
    gain < 0.0 -> PeqCutColour
    else -> PeqControlText
}

/**
 * A filter's badge, as its graph node draws it: a ring in its channel's colour (L purple, R cyan,
 * L+R half and half), a dark gap, and a centre in the filter's own colour holding its number.
 * [selected] adds a white ring outside.
 */
@Composable
internal fun PeqFilterBadge(
    number: Int,
    channel: ParametricEqChannel,
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
    selected: Boolean = false,
) {
    val centre = Color(peqFilterColor(number - 1))
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            // Inside the DrawScope, `size` is the canvas's pixel size.
            val outer = this.size.minDimension / 2f
            val ring = outer * 0.22f
            val ringRadius = outer - ring / 2f
            val topLeft = Offset(center.x - ringRadius, center.y - ringRadius)
            val arcSize = Size(ringRadius * 2f, ringRadius * 2f)
            // Outside the badge's own bounds (a Canvas doesn't clip), so the badge keeps its size.
            if (selected) drawCircle(Color.White, radius = outer + 2.5.dp.toPx(), style = Stroke(2.dp.toPx()))
            drawCircle(PeqBadgeGap, radius = outer)
            val left = Color(LeftChannelColor)
            val right = Color(RightChannelColor)
            when (channel) {
                ParametricEqChannel.LEFT -> drawCircle(left, ringRadius, style = Stroke(ring))
                ParametricEqChannel.RIGHT -> drawCircle(right, ringRadius, style = Stroke(ring))
                ParametricEqChannel.LEFT_RIGHT -> {
                    drawArc(left, 90f, 180f, false, topLeft, arcSize, style = Stroke(ring))
                    drawArc(right, 270f, 180f, false, topLeft, arcSize, style = Stroke(ring))
                }
            }
            drawCircle(centre, radius = outer - ring * 1.9f)
        }
        Text(
            "$number",
            color = if (centre.luminance() > 0.5f) Color.Black else Color.White,
            fontSize = (size.value * 0.42f).sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

private val PeqBadgeGap = Color(0xFF0B0C0F)

/**
 * The filter's response shape as a small line icon. With [cut] a bell or shelf is drawn the way a
 * cut bends (a dip, or a shelf stepping down); a notch is always a dip.
 */
@Composable
internal fun FilterTypeIcon(type: ParametricEqFilterType, colour: Color, modifier: Modifier = Modifier, cut: Boolean = false) {
    Canvas(modifier.width(22.dp).height(14.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            when (type) {
                ParametricEqFilterType.PEAKING -> {
                    moveTo(0f, h); cubicTo(w * .3f, h, w * .35f, 0f, w * .5f, 0f); cubicTo(w * .65f, 0f, w * .7f, h, w, h)
                }
                ParametricEqFilterType.LOW_SHELF -> {
                    moveTo(0f, 0f); lineTo(w * .3f, 0f); cubicTo(w * .5f, 0f, w * .5f, h, w * .7f, h); lineTo(w, h)
                }
                ParametricEqFilterType.HIGH_SHELF -> {
                    moveTo(0f, h); lineTo(w * .3f, h); cubicTo(w * .5f, h, w * .5f, 0f, w * .7f, 0f); lineTo(w, 0f)
                }
                ParametricEqFilterType.NOTCH -> {
                    moveTo(0f, h * .2f); lineTo(w * .4f, h * .2f); lineTo(w * .5f, h); lineTo(w * .6f, h * .2f); lineTo(w, h * .2f)
                }
            }
        }
        val flip = cut && type != ParametricEqFilterType.NOTCH
        scale(scaleX = 1f, scaleY = if (flip) -1f else 1f) {
            drawPath(path, colour, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

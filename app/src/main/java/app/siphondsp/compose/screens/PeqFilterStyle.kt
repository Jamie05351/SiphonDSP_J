package app.siphondsp.compose.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.siphondsp.model.ParametricEqChannel

/** A boost's gain, in the chips, the filter strip and the filter list. */
internal val PeqBoostColour = Color(0xFFFF6B6B)

/** A cut's gain: lime, yellower than the R channel's neon green. */
internal val PeqCutColour = Color(0xFFC8F542)

/** Boosts red, cuts lime, 0 dB neutral. */
internal fun peqGainColour(gain: Double): Color = when {
    gain > 0.0 -> PeqBoostColour
    gain < 0.0 -> PeqCutColour
    else -> PeqControlText
}

/** A channel's colour as a brush: L purple, R green, L+R purple into green. */
internal fun channelBrush(channel: ParametricEqChannel): Brush = when (channel) {
    ParametricEqChannel.LEFT -> SolidColor(Color(LeftChannelColor))
    ParametricEqChannel.RIGHT -> SolidColor(Color(RightChannelColor))
    ParametricEqChannel.LEFT_RIGHT -> Brush.horizontalGradient(listOf(Color(LeftChannelColor), Color(RightChannelColor)))
}

/**
 * A channel as its letter in a small square edged in the channel's colour (L purple, R green,
 * L+R purple into green), as the filter chips are edged.
 */
@Composable
internal fun ChannelSquare(channel: ParametricEqChannel, modifier: Modifier = Modifier, size: Dp = 30.dp) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.size(width = size * if (channel == ParametricEqChannel.LEFT_RIGHT) 1.4f else 1f, height = size)
            .clip(shape).background(PeqValueFill).border(1.5.dp, channelBrush(channel), shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(channel.displayLabel, color = PeqControlText, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

package app.siphondsp.compose.screens

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.siphondsp.compose.state.WhileVisibleEffect
import app.siphondsp.dsp.BmwResponseCalculator
import app.siphondsp.dsp.ConvolverResponse
import app.siphondsp.fragment.PeqGraphPreferences
import app.siphondsp.service.RootlessAudioProcessorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The [pointCount]-point grid a [BmwResponseCalculator] evaluates on for this axis. */
fun responseGrid(pointCount: Int, sampleRate: Double, minFrequency: Double, maxFrequency: Double): DoubleArray =
    DoubleArray(pointCount) { BmwResponseCalculator.axisFrequency(it, pointCount, sampleRate, minFrequency, maxFrequency) }

/** [PeqGraphPreferences.showConvolverInGraphs], kept current while composed. */
@Composable
fun rememberShowConvolverInGraphs(): Boolean {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { PeqGraphPreferences(context) }
    var show by remember { mutableStateOf(prefs.showConvolverInGraphs) }
    DisposableEffect(context) {
        val shared = context.getSharedPreferences(PeqGraphPreferences.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == PeqGraphPreferences.KEY_SHOW_CONVOLVER) show = prefs.showConvolverInGraphs
        }
        show = prefs.showConvolverInGraphs
        shared.registerOnSharedPreferenceChangeListener(listener)
        onDispose { shared.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return show
}

/**
 * The running engine's convolver response on [grid] while [show] is on, else null. Polls the
 * engine's convolver generation (a cheap read) and refetches the response -- a DTFT of the whole
 * IR, on the IO dispatcher -- only when it moves (a load, a sample-rate rebuild or a clear) or the
 * grid changes. Null with no service or no IR running.
 */
@Composable
fun rememberConvolverResponse(show: Boolean, grid: DoubleArray): ConvolverResponse? {
    var response by remember { mutableStateOf<ConvolverResponse?>(null) }
    val gridKey = grid.contentHashCode()
    WhileVisibleEffect(show, gridKey) {
        if (!show) {
            response = null
            return@WhileVisibleEffect
        }
        // The active mode is part of the key: the audio side changes it (crossover bypass, the
        // end of a mode dip) without a new generation, and it picks which curve to draw.
        var fetched: Pair<Long?, Int?> = Long.MIN_VALUE to null
        while (true) {
            val (generation, activeMode) = withContext(Dispatchers.IO) {
                RootlessAudioProcessorService.convolverGeneration() to RootlessAudioProcessorService.activeConvolverMode()
            }
            if ((generation to activeMode) != fetched) {
                val next = if (generation == null) {
                    null
                } else {
                    withContext(Dispatchers.IO) {
                        if (activeMode == 1) {
                            // A 2-way set has no High IR; a missing High response is only a failed
                            // fetch when High has one.
                            val highLoaded = RootlessAudioProcessorService.convolverStatus(2)
                                ?.let { it.loaded && it.streamFrames > 0 } == true
                            val slots = (0..(if (highLoaded) 2 else 1)).map { RootlessAudioProcessorService.convolverResponse(grid, it) }
                            val complete = slots.filterNotNull()
                            val after = RootlessAudioProcessorService.convolverGeneration()
                            if (complete.size == slots.size && after == generation &&
                                complete.all { it.generation == generation && it.sampleRate == complete.first().sampleRate }
                            ) ConvolverResponse.bandSet(complete) else null
                        } else RootlessAudioProcessorService.convolverResponse(grid)
                    }
                }
                // A null response is final only when there's nothing to fetch (no service, or no
                // IR running); otherwise it failed (handle swap, allocation) and the next poll
                // retries (keeping the last curve meanwhile) rather than leaving the graph without the
                // IR until the generation moves.
                val settled = next != null || generation == null ||
                    withContext(Dispatchers.IO) { RootlessAudioProcessorService.convolverStatus() }
                        ?.let { it.streamFrames == 0 } ?: true
                if (settled) {
                    response = next
                    fetched = (next?.generation ?: generation) to activeMode
                }
            }
            delay(CONVOLVER_POLL_MS)
        }
    }
    return response
}

private const val CONVOLVER_POLL_MS = 1000L

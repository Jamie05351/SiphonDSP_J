package app.siphondsp.compose.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import app.siphondsp.dsp.CarBaseline
import app.siphondsp.dsp.CarBaselineMeasurement
import app.siphondsp.dsp.ConvolverResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/** The Convolver page's group delay plot, from a modelled car and IR: saved for a visual check. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h480dp-land-mdpi")
class GroupDelayRenderTest {

    private data class C(val re: Double, val im: Double) {
        operator fun times(o: C) = C(re * o.re - im * o.im, re * o.im + im * o.re)
        operator fun div(o: C): C { val d = o.re * o.re + o.im * o.im; return C((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d) }
    }

    /** A 2nd-order highpass at [fc] and a peak at [fp] of [db], at [f]: the car's bass roll-off and a cabin mode. */
    private fun car(f: Double, fc: Double, fp: Double, db: Double, delayMs: Double): C {
        val s = C(0.0, f)
        fun sq(x: C) = x * x
        val hp = sq(s) / C(sq(s).re + fc * fc, sq(s).im + f * fc / 0.7)
        val a = 10.0.pow(db / 40)
        val q = 4.0
        val peak = C(sq(s).re + fp * fp, sq(s).im + f * fp * a / q) / C(sq(s).re + fp * fp, sq(s).im + f * fp / (a * q))
        val delay = C(cos(-2 * PI * f * delayMs / 1000), sin(-2 * PI * f * delayMs / 1000))
        return hp * peak * delay
    }

    @Test
    fun rendersCarIrAndResult() {
        val phaseGrid = DoubleArray(481) { 20.0 * 1000.0.pow(it / 480.0) }
        val ir = phaseGrid.map { f -> car(f, 1.0, 120.0, -6.0, 0.0) } // a cut at the cabin mode
        val response = ConvolverResponse(
            1, phaseGrid, Array(2) { DoubleArray(ir.size) { i -> ir[i].re } }, Array(2) { DoubleArray(ir.size) { i -> ir[i].im } },
            0.0, 4096, 48_000.0,
        )
        // A REW-style export: 1/48 octave with the mic's time of flight (4 ms) in the phase.
        val mf = DoubleArray(481) { 20.0 * 1000.0.pow(it / 480.0) }
        val h = mf.map { car(it, 45.0, 120.0, 6.0, 4.0) }
        val m = CarBaselineMeasurement(mf, DoubleArray(mf.size) { 20 * log10(hypot(h[it].re, h[it].im)) + 80 },
            DoubleArray(mf.size) { Math.toDegrees(atan2(h[it].im, h[it].re)) })
        val curves = delayCurves(response, CarBaseline(m, null), 0)
        // The 4 ms of flight is gone: the car reads 0 ms through the mids.
        val k = DelayGrid.indexOfFirst { it > 2_000 }
        assertEquals(0.0, curves.car!![k], 0.05)
        assertTrue(curves.result!!.count { it.isFinite() } > 200)

        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        c.get().setContent {
            GroupDelayPlot(curves, enabled = true, Modifier.size(780.dp, 300.dp).background(Color(0xFF0B0C0F)).padding(12.dp))
        }
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }
        val bitmap = c.get().window.decorView.drawToBitmap()
        val directory = File("build/reports/tests/output-renders").apply { mkdirs() }
        File(directory, "group-delay.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}

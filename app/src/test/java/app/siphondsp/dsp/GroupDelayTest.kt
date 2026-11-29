package app.siphondsp.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow

class GroupDelayTest {

    private val grid = DoubleArray(240) { 20.0 * 1000.0.pow(it / 239.0) }

    /** A wrapped phase for a pure delay of [ms], at [n] log-spaced points. */
    private fun delay(ms: Double, n: Int): Pair<DoubleArray, DoubleArray> {
        val f = DoubleArray(n) { 20.0 * 1000.0.pow(it / (n - 1.0)) }
        val phase = DoubleArray(n) {
            val p = -2 * PI * f[it] * ms / 1000.0
            p - 2 * PI * kotlin.math.round(p / (2 * PI))
        }
        return f to phase
    }

    @Test
    fun aPureDelayReadsAsThatDelayEvenOnSparsePoints() {
        // 1/48 octave: at 20 kHz neighbours are ~290 Hz apart, so 6 ms of delay is ~11 rad between
        // them. Plain wrapping would alias; the bulk estimate over 1-5 kHz has to take it out.
        val (f, phase) = delay(6.0, 481)
        val smoothed = GroupDelay.smooth(GroupDelay.fromPhase(f, phase), grid)
        for (i in grid.indices) if (smoothed[i].isFinite()) assertEquals(6.0, smoothed[i], 1e-6)
        assertTrue(smoothed.count { it.isFinite() } > 200)
    }

    @Test
    fun normalisingPutsThe1To5kMedianAtZero() {
        val ms = DoubleArray(grid.size) { if (grid[it] < 200) 10.0 else 3.0 }
        val n = GroupDelay.normalise(grid, ms)
        assertEquals(0.0, n[grid.indexOfFirst { it > 2_000 }], 1e-12)
        assertEquals(7.0, n[0], 1e-12)
    }

    @Test
    fun smoothingWeightsByPowerSoANullDoesntSpike() {
        val f = DoubleArray(400) { 900.0 + it }
        val raw = GroupDelay.Raw(f, DoubleArray(400) { if (it == 200) 500.0 else 1.0 }, DoubleArray(400) { if (it == 200) 1e-8 else 1.0 })
        val out = GroupDelay.smooth(raw, doubleArrayOf(1_100.0))
        assertEquals(1.0, out[0], 1e-3)
    }

    @Test
    fun aStopbandIsLeftEmpty() {
        val f = DoubleArray(2000) { 20.0 + it * 10.0 }
        val raw = GroupDelay.Raw(f, DoubleArray(f.size) { 1.0 }, DoubleArray(f.size) { if (f[it] < 5_000) 1.0 else 1e-6 })
        val out = GroupDelay.smooth(raw, doubleArrayOf(1_000.0, 15_000.0))
        assertEquals(1.0, out[0], 1e-9)
        assertTrue(out[1].isNaN())
    }
}

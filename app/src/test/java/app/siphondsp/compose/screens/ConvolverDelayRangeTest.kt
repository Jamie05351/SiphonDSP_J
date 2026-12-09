package app.siphondsp.compose.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConvolverDelayRangeTest {

    @Test
    fun carBassDelayAboveTenMsIsShownNotClipped() {
        // The car's bass at +22 ms over a quarter of the band, the IR taking 15 ms out.
        val car = DoubleArray(240) { if (it < 60) 22.0 else 0.0 }
        val ir = DoubleArray(240) { if (it < 40) -15.0 else 0.0 }
        val (lo, hi) = delayRange(listOf(car, ir))
        assertTrue("top $hi must clear the car's +22 ms", hi >= 22.0)
        assertTrue("floor $lo must reach the IR's -15 ms", lo <= -15.0)
    }

    @Test
    fun aNarrowSpikeDoesNotSetTheScale() {
        // 5 points (2%) spiking to +80 ms at a dip in the car's response.
        val car = DoubleArray(240) { if (it in 100 until 105) 80.0 else (it % 7) * 0.5 }
        val (lo, hi) = delayRange(listOf(car))
        assertTrue("spike must run off the top, not set it: $hi", hi < 10.0)
        assertTrue(lo <= 0.0)
    }

    @Test
    fun limitedToMinus30AndPlus40() {
        val (lo, hi) = delayRange(listOf(DoubleArray(240) { if (it < 120) -90.0 else 90.0 }))
        assertEquals(-30.0, lo, 1e-9)
        assertEquals(40.0, hi, 1e-9)
    }

    @Test
    fun flatCurvesKeepAMinimumSpan() {
        val (lo, hi) = delayRange(listOf(DoubleArray(240)))
        assertTrue(hi - lo >= 4.0 - 1e-9)
        assertTrue(lo <= 0.0 && hi >= 0.0)
    }

    @Test
    fun noDataFallsBackToADefaultRange() {
        assertEquals(-1.0 to 3.0, delayRange(listOf(DoubleArray(10) { Double.NaN })))
    }
}

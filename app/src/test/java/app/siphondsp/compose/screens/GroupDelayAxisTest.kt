package app.siphondsp.compose.screens

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupDelayAxisTest {

    @Test
    fun irPullingBassDelayNegativeIsShownNotCutOff() {
        // A correction IR that takes ~12 ms out of the bass: the old fixed -2 ms floor hid it.
        val axis = groupDelayAxis(listOf(doubleArrayOf(-12.3, -6.0, -1.0, 0.0, 0.4)))
        assertTrue("floor ${axis.min} must reach -12.3", axis.min <= -12.3f)
        assertEquals(-14f, axis.min) // a 13.7 ms span: 2 ms steps
        assertEquals(2f, axis.max)
        assertArrayEquals(floatArrayOf(2f, 0f, -2f, -4f, -6f, -8f, -10f, -12f, -14f), axis.gridLines, 0f)
    }

    @Test
    fun clampedToMinus20AndPlus10() {
        val axis = groupDelayAxis(listOf(doubleArrayOf(-80.0, 3.0, 45.0)))
        assertEquals(-20f, axis.min)
        assertEquals(10f, axis.max)
    }

    @Test
    fun flatCurveKeepsAMinimumSpanWithZeroOnTheAxis() {
        val axis = groupDelayAxis(listOf(DoubleArray(8) { 0.1 }))
        assertTrue(axis.max - axis.min >= 4f)
        assertTrue(axis.min <= 0f && axis.max >= 0f)
        assertTrue(0f in axis.gridLines.toList())
    }

    @Test
    fun ignoresNanAndCoversEveryCurve() {
        val axis = groupDelayAxis(listOf(doubleArrayOf(Double.NaN, 1.0), doubleArrayOf(7.2, Double.NEGATIVE_INFINITY)))
        assertEquals(-2f, axis.min)
        assertEquals(8f, axis.max)
    }

    @Test
    fun noCurvesFallsBackToASmallRangeAroundZero() {
        val axis = groupDelayAxis(emptyList())
        assertTrue(axis.min <= 0f && axis.max >= 0f && axis.max - axis.min >= 4f)
    }
}

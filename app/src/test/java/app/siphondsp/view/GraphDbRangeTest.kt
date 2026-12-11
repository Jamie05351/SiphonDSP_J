package app.siphondsp.view

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class GraphDbRangeTest {

    @Test
    fun defaultIsPlus12Minus24() {
        assertEquals(12.0, GraphDbRange.DEFAULT.topDb, 0.0)
        assertEquals(-24.0, GraphDbRange.DEFAULT.bottomDb, 0.0)
    }

    @Test
    fun gridlinesEverySixDbIncludingBothEnds() {
        assertArrayEquals(doubleArrayOf(12.0, 6.0, 0.0, -6.0, -12.0, -18.0, -24.0), GraphDbRange.PLUS_12_MINUS_24.gridLines, 0.0)
        assertArrayEquals(doubleArrayOf(18.0, 12.0, 6.0, 0.0, -6.0, -12.0, -18.0), GraphDbRange.PLUS_18_MINUS_18.gridLines, 0.0)
        assertEquals(9, GraphDbRange.PLUS_24_MINUS_24.gridLines.size)
        for (range in GraphDbRange.entries) {
            assertEquals(range.topDb, range.gridLines.first(), 0.0)
            assertEquals(range.bottomDb, range.gridLines.last(), 0.0)
        }
    }

    @Test
    fun storedNameRoundTripsAndAnythingElseFallsBackToTheDefault() {
        for (range in GraphDbRange.entries) assertEquals(range, GraphDbRange.fromName(range.name))
        assertEquals(GraphDbRange.DEFAULT, GraphDbRange.fromName(null))
        assertEquals(GraphDbRange.DEFAULT, GraphDbRange.fromName("PLUS_6_MINUS_30"))
    }

    @Test
    fun labels() {
        assertEquals("+12 / −24 dB", GraphDbRange.PLUS_12_MINUS_24.label)
        assertEquals("+18 / −18 dB", GraphDbRange.PLUS_18_MINUS_18.label)
        assertEquals("+24 / −24 dB", GraphDbRange.PLUS_24_MINUS_24.label)
    }

    @Test
    fun centringOnAHouseCurveSlidesTheWindowInWholeSixDbSteps() {
        val range = GraphDbRange.PLUS_12_MINUS_24
        // A house curve from 0 to -22.8 dB: centred, the 36 dB window becomes +6 / -30.
        assertEquals(6.0, range.centredTop(-22.8, 0.0, null), 0.0)
        // Already centred on the fixed window: it stays put.
        assertEquals(12.0, range.centredTop(-18.0, 6.0, null), 0.0)
        assertEquals(18.0, GraphDbRange.PLUS_18_MINUS_18.centredTop(-4.0, 4.0, null), 0.0)
    }

    @Test
    fun theWindowHoldsUntilTheCurveIsClearlyPastHalfwayToTheNextStep() {
        val range = GraphDbRange.PLUS_12_MINUS_24
        // Ideal top 8 (4 dB below 12): rounds to 6 from nothing, but an on-screen 12 holds...
        assertEquals(6.0, range.centredTop(-20.0, 0.0, null), 0.0)
        assertEquals(12.0, range.centredTop(-20.0, 0.0, 12.0), 0.0)
        // ...until the curve is more than 1.5 dB past halfway (ideal 7.4, 4.6 below 12).
        assertEquals(6.0, range.centredTop(-21.2, 0.0, 12.0), 0.0)
    }
}

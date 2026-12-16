package app.siphondsp.compose.screens

import app.siphondsp.model.NativeBmwDspValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ValuesKeyTest {
    private fun base() = NativeBmwDspValues.DEFAULTS.copyOf()

    /** Two neighbouring slots set so the array hash (31 * h + bits) comes out the same. */
    private fun withPair(first: Int, second: Int) = base().also {
        it[INDEX] = Float.fromBits(first)
        it[INDEX + 1] = Float.fromBits(second)
    }

    @Test
    fun anEditThatTheHashMissesIsANewKey() {
        val a = withPair(0x3f800000, 0x40000000)
        val b = withPair(0x3f800001, 0x40000000 - 31)
        // The bug: the graphs keyed their recompute on this, and it doesn't change.
        assertEquals(a.contentHashCode(), b.contentHashCode())
        assertNotEquals(ValuesKey(a), ValuesKey(b))
    }

    @Test
    fun sameContentsAreTheSameKeyAndInPlaceEditsAreSeen() {
        val values = base()
        val before = ValuesKey(values)
        assertEquals(before, ValuesKey(values.copyOf()))
        values[NativeBmwDspValues.INDEX_TILT_FREQ] = 123f  // mutated in place
        assertNotEquals(before, ValuesKey(values))
    }

    private companion object {
        val INDEX = NativeBmwDspValues.INDEX_TILT_AMOUNT
    }
}

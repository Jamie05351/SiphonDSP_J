package app.siphondsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RefusedBufferGuardTest {

    private val samples = 64
    private val silence = ByteBuffer.allocateDirect(samples * 4).order(ByteOrder.nativeOrder())

    private fun floatBuffer(value: Float): ByteBuffer =
        ByteBuffer.allocateDirect(samples * 4).order(ByteOrder.nativeOrder()).also { b ->
            val f = b.asFloatBuffer()
            for (i in 0 until samples) f.put(i, value)
        }

    private fun shortBuffer(value: Short): ByteBuffer =
        ByteBuffer.allocateDirect(samples * 2).order(ByteOrder.nativeOrder()).also { b ->
            val s = b.asShortBuffer()
            for (i in 0 until samples) s.put(i, value)
        }

    @Test
    fun refusedFloatBufferIsSilenced() {
        val guard = RefusedBufferGuard()
        val audio = floatBuffer(1f)
        val floats = audio.asFloatBuffer()
        guard.onRefused(audio, silence, samples * 4)
        for (i in 0 until samples) assertEquals(0f, floats.get(i), 0f)
        assertEquals(0, audio.position())
        assertEquals(audio.capacity(), audio.limit())
        assertEquals(0, silence.position())
        assertEquals(silence.capacity(), silence.limit())
    }

    @Test
    fun refusedShortBufferIsSilencedOnlyOverProcessCount() {
        val guard = RefusedBufferGuard()
        val audio = shortBuffer(Short.MAX_VALUE)
        val shorts = audio.asShortBuffer()
        val processCount = samples - 2
        guard.onRefused(audio, silence, processCount * 2)
        for (i in 0 until processCount) assertEquals(0.toShort(), shorts.get(i))
        // Past the processed samples nothing is written (nor played).
        assertEquals(Short.MAX_VALUE, shorts.get(samples - 1))
    }

    @Test
    fun oversizedByteCountIsClamped() {
        val guard = RefusedBufferGuard()
        val audio = shortBuffer(1000)
        guard.onRefused(audio, silence, Int.MAX_VALUE)
        val shorts = audio.asShortBuffer()
        for (i in 0 until samples) assertEquals(0.toShort(), shorts.get(i))
    }

    @Test
    fun firstOfRunIsReportedOnceAndResumeAsksForStreamStart() {
        val guard = RefusedBufferGuard()
        assertFalse(guard.restartPending)
        assertEquals(0L, guard.onProcessed())

        assertTrue(guard.onRefused(floatBuffer(.5f), silence, samples * 4))
        assertFalse(guard.onRefused(floatBuffer(.5f), silence, samples * 4))
        assertFalse(guard.onRefused(floatBuffer(.5f), silence, samples * 4))
        assertTrue(guard.restartPending)
        assertEquals(3L, guard.runLength)

        // The engine takes a buffer again: the run ends and no further restart is asked for.
        assertEquals(3L, guard.onProcessed())
        assertFalse(guard.restartPending)
        assertEquals(0L, guard.onProcessed())

        // A new run is logged again and counts on top of the total.
        assertTrue(guard.onRefused(floatBuffer(.5f), silence, samples * 4))
        assertTrue(guard.restartPending)
        assertEquals(4L, guard.refusedTotal)
    }

    @Test
    fun silenceSourceStaysZero() {
        val guard = RefusedBufferGuard()
        repeat(3) { guard.onRefused(floatBuffer(1f), silence, samples * 4) }
        val f = silence.asFloatBuffer()
        for (i in 0 until samples) assertEquals(0f, f.get(i), 0f)
    }
}

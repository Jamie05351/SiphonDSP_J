package app.siphondsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineHealthMonitorTest {
    private var now = 1_000L
    private val monitor = PipelineHealthMonitor { now }

    @Test
    fun successesStampTheClockAndClearFailures() {
        monitor.readFailed()
        monitor.writeFailed()
        now = 2_000L
        monitor.readSucceeded()
        monitor.processed()
        monitor.writeSucceeded()
        assertEquals(2_000L, monitor.lastRead)
        assertEquals(2_000L, monitor.lastProcess)
        assertEquals(2_000L, monitor.lastWrite)
        assertEquals(0, monitor.consecutiveReadFailures)
        assertEquals(0, monitor.consecutiveWriteFailures)
    }

    @Test
    fun failuresCountUpToTheCap() {
        val counts = List(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES + 2) { monitor.writeFailed() }
        assertEquals(1, counts.first())
        assertEquals(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES, counts.last())
        assertEquals(1, monitor.readFailed())
    }

    @Test
    fun resetForgetsTheOldPipeline() {
        monitor.readSucceeded(); monitor.processed(); monitor.writeSucceeded(); monitor.readFailed()
        monitor.resetFlow()
        assertEquals(-1L, monitor.lastRead)
        assertEquals(-1L, monitor.lastProcess)
        assertEquals(-1L, monitor.lastWrite)
        assertEquals(0, monitor.consecutiveReadFailures)
    }

    @Test
    fun recoveryBudgetRefillsAfterTheWindow() {
        repeat(AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW) { assertTrue(monitor.claimRecovery(now + it)) }
        assertNull(monitor.lastHealth)
        assertFalse(monitor.claimRecovery(now + 10))
        assertEquals(AudioPipelineHealth.State.FAILED, monitor.lastHealth!!.state)
        assertEquals(AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW, monitor.totalRecoveries)
        assertTrue(monitor.claimRecovery(now + AudioPipelineHealth.RECOVERY_WINDOW_MS))
        assertEquals(AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW + 1, monitor.totalRecoveries)
    }
}

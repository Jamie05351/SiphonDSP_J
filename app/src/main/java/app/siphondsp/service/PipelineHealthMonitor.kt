package app.siphondsp.service

import android.os.SystemClock

/**
 * The audio pipeline's health bookkeeping: when the worker last read, processed and wrote a block,
 * how many reads and writes failed in a row, the last health result, and the recovery budget.
 * [AudioPipelineHealth.evaluate] judges a snapshot of it; the service acts on the verdict.
 *
 * The worker thread writes the flow fields (hence volatile); the health watchdog reads them, and
 * owns [lastHealth] and the budget under the service's lifecycle lock.
 */
internal class PipelineHealthMonitor(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    @Volatile var lastRead = -1L
        private set
    @Volatile var lastProcess = -1L
        private set
    @Volatile var lastWrite = -1L
        private set
    @Volatile var consecutiveReadFailures = 0
    @Volatile var consecutiveWriteFailures = 0

    /** The last verdict, or null before the first since the pipeline started. */
    var lastHealth: AudioPipelineHealth.Result? = null

    /** Recoveries claimed since the service started. */
    @Volatile var totalRecoveries = 0
        private set

    private val recoveryTimes = ArrayDeque<Long>()

    /** A new pipeline: old buffers can't certify it as healthy. */
    fun resetFlow() {
        lastRead = -1
        lastProcess = -1
        lastWrite = -1
        consecutiveReadFailures = 0
        consecutiveWriteFailures = 0
    }

    fun readSucceeded() {
        lastRead = clock()
        consecutiveReadFailures = 0
    }

    /** Counts a failed read; returns how many in a row (capped), so the first can be logged. */
    fun readFailed(): Int {
        consecutiveReadFailures = (consecutiveReadFailures + 1).coerceAtMost(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES)
        return consecutiveReadFailures
    }

    fun processed() {
        lastProcess = clock()
    }

    fun writeSucceeded() {
        lastWrite = clock()
        consecutiveWriteFailures = 0
    }

    /** Counts a write that made no progress; returns how many in a row (capped). */
    fun writeFailed(): Int {
        consecutiveWriteFailures = (consecutiveWriteFailures + 1).coerceAtMost(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES)
        return consecutiveWriteFailures
    }

    /**
     * Takes one recovery from the budget ([AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW] per
     * [AudioPipelineHealth.RECOVERY_WINDOW_MS]). False when it's spent: [lastHealth] becomes FAILED.
     */
    fun claimRecovery(now: Long): Boolean {
        while (recoveryTimes.isNotEmpty() && now - recoveryTimes.first() >= AudioPipelineHealth.RECOVERY_WINDOW_MS)
            recoveryTimes.removeFirst()
        if (recoveryTimes.size >= AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW) {
            lastHealth = AudioPipelineHealth.Result(AudioPipelineHealth.State.FAILED, "recovery budget exhausted")
            return false
        }
        recoveryTimes.addLast(now)
        totalRecoveries++
        return true
    }
}

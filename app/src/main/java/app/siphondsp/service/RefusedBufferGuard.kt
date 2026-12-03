package app.siphondsp.service

import java.nio.ByteBuffer

/**
 * What the audio loop does with a buffer the native engine didn't process.
 *
 * Master volume, headroom and the master limiter all live inside the engine, and the car's own
 * volume is fixed at max, so a buffer the engine refused must never go to the AudioTrack as it
 * was captured: it would play at full scale. [onRefused] zeros it in place (from the loop's
 * all-zero `silence` block; no allocation), and when the engine takes buffers again
 * [restartPending] tells the loop to start a stream with that buffer (`DspEngine.processDirect`'s
 * `startStream`, which notifies under the same handle hold as the process), so the engine
 * clears its state and fades in over its usual 50 ms rather than stepping back to full level.
 *
 * A deliberate bypass (`DspEngine.enabled == false`) isn't a refusal: the loop passes those
 * buffers through as it always has and never calls this.
 *
 * Audio thread only; no locking.
 */
internal class RefusedBufferGuard {

    enum class Reason(val label: String) {
        NO_HANDLE("native handle unavailable"),
        REJECTED("native engine rejected the buffer"),
    }

    /** Refused buffers since this guard was made. */
    var refusedTotal = 0L
        private set

    /** Refused buffers in the current run (0 while the engine is processing). */
    var runLength = 0L
        private set

    /** A run of refusals happened: the next buffer offered to the engine must start a new stream. */
    val restartPending: Boolean get() = runLength > 0

    /**
     * Silences the first [bytes] bytes of [audio] (copied from [silence], which must be all
     * zeros and at least [bytes] long) and counts the refusal. True for the first buffer of a
     * run, the one worth logging. Both buffers' positions and limits are left cleared.
     */
    fun onRefused(audio: ByteBuffer, silence: ByteBuffer, bytes: Int): Boolean {
        val n = bytes.coerceIn(0, minOf(audio.capacity(), silence.capacity()))
        audio.clear()
        silence.clear().limit(n)
        audio.put(silence)
        audio.clear()
        silence.clear()
        refusedTotal++
        runLength++
        return runLength == 1L
    }

    /** The engine processed a buffer: the run (if any) is over. Returns how long it was. */
    fun onProcessed(): Long {
        val ended = runLength
        runLength = 0
        return ended
    }
}

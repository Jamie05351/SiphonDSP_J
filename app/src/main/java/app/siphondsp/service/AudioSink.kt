package app.siphondsp.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import app.siphondsp.utils.sdkAbove
import java.nio.ByteBuffer

/**
 * Where the processed audio goes: everything the audio worker does with its output, so the output
 * can be something other than Android's mixer. [AudioTrackSink] is the only one today; a USB audio
 * driver that drives a DAC directly would be another.
 *
 * [state] and [playState] use [AudioTrack]'s constants (STATE_INITIALIZED, PLAYSTATE_PLAYING, ...),
 * which the health check and the start-up diagnostics read; another sink reports the same values.
 * [stop] and [release] never throw, as the worker calls them while tearing a pipeline down.
 */
internal interface AudioSink {
    val state: Int
    val playState: Int
    val sampleRate: Int

    /** Underruns since this sink was created, or null when it can't say. */
    val underrunCount: Int?

    /**
     * Writes up to [sizeBytes] from [buffer]'s position, blocking until there's room. Returns the
     * bytes written (advancing the position by as many), 0 for no progress, or a negative error.
     */
    fun write(buffer: ByteBuffer, sizeBytes: Int): Int

    fun play()

    /** Stops playback if it's playing (or paused); unblocks a blocked [write]. */
    fun stop()

    fun flush()

    fun release()

    val isInitialized: Boolean get() = state == AudioTrack.STATE_INITIALIZED
    val isPlaying: Boolean get() = playState == AudioTrack.PLAYSTATE_PLAYING
}

/** Android's own output: an [AudioTrack] streamed into the system mixer. */
internal class AudioTrackSink(private val track: AudioTrack) : AudioSink {
    override val state: Int get() = track.state
    override val playState: Int get() = track.playState
    override val sampleRate: Int get() = track.sampleRate
    override val underrunCount: Int? get() = try { track.underrunCount } catch (_: Exception) { null }

    override fun write(buffer: ByteBuffer, sizeBytes: Int): Int =
        track.write(buffer, sizeBytes, AudioTrack.WRITE_BLOCKING)

    override fun play() = track.play()

    override fun stop() {
        try {
            if (track.state == AudioTrack.STATE_INITIALIZED && track.playState != AudioTrack.PLAYSTATE_STOPPED)
                track.stop()
        } catch (_: IllegalStateException) {
        }
    }

    override fun flush() = track.flush()

    override fun release() {
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        /**
         * A stereo stream track for the worker's output, kept out of playback capture so the app
         * never records its own output.
         */
        fun create(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioTrackSink {
            val attributesBuilder = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_UNKNOWN)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .setFlags(0)

            sdkAbove(Build.VERSION_CODES.Q) {
                attributesBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }

            val format = AudioFormat.Builder()
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(encoding)
                .setSampleRate(sampleRate)
                .build()

            val track = AudioTrack.Builder()
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setAudioAttributes(attributesBuilder.build())
                .setBufferSizeInBytes(bufferSizeBytes)
                .build()
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack failed to initialize" }
            check(track.sampleRate == sampleRate) {
                "AudioTrack sample rate ${track.sampleRate} does not match requested $sampleRate"
            }
            return AudioTrackSink(track)
        }
    }
}

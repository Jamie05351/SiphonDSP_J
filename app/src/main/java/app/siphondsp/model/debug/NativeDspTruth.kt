package app.siphondsp.model.debug

/**
 * Kotlin mirror of the flat array [app.siphondsp.interop.NativeDsp.getNativeTruthSnapshot]
 * returns. Every field here is copied verbatim (or trivially relabeled -- e.g. an ordinal to its
 * enum) from that array; nothing is reconstructed from SharedPreferences, cached Kotlin state, UI
 * state, or broadcasts. See [parseNativeTruthSnapshot] and
 * NativeBmwDspProcessor::captureTruthSnapshot()'s comment for the exact wire layout.
 */

data class NativePeqBand(
    val frequencyHz: Double,
    val gainDb: Double,
    val q: Double,
    val type: Int,
    val channel: Int,
    val active: Boolean,
)

data class NativePeqBank(
    val rawBandCount: Int,
    val leftActiveCount: Int,
    val rightActiveCount: Int,
    val bands: List<NativePeqBand>,
)

data class NativePeqSnapshot(
    val enabled: Boolean,
    val preampDb: Double,
    val full: NativePeqBank,
)

data class NativeDspTruthSnapshot(
    val sampleRate: Double,
    val peq: NativePeqSnapshot,
    /** The engine status at the same instant (the snapshot's last block); null from an engine without it. */
    val status: EngineStatus? = null,
)

/**
 * Live rootless-pipeline runtime state for the native-truth debug screen's PIPELINE section --
 * read directly off the running RootlessAudioProcessorService/AudioRecord/AudioTrack objects
 * (see RootlessAudioProcessorService.Companion.pipelineRuntimeSnapshot()), never from a cached
 * flag mirrored for UI/broadcast purposes. Null when the service isn't running at all --
 * distinguished in the UI from every individual field being "inactive".
 */
data class RootlessPipelineRuntimeSnapshot(
    val recorderStateInitialized: Boolean,
    val recorderRecording: Boolean,
    val trackStateInitialized: Boolean,
    val trackPlaying: Boolean,
    val recreateRequested: Boolean,
    val recreationInProgress: Boolean,
    val measurementGeneratorActive: Boolean,
    val processorDisposing: Boolean,
    val serviceDisposing: Boolean,
    val pipelineHealthState: String?,
    val pipelineHealthReason: String?,
    /** AudioTrack underruns since the current track was created (0 when unavailable). */
    val underrunCount: Int = 0,
    /** Watchdog-triggered pipeline recreations since this service instance started. */
    val recoveriesThisSession: Int = 0,
    /** Recorder/track rebuilds actually performed since this service instance started, any cause. */
    val pipelineRecreations: Int = 0,
    /** Why the latest rebuild happened; null if none yet. */
    val lastRecreationReason: String? = null,
    /** The app(s) whose capture-policy change caused the latest rebuild, if one did. */
    val lastRecreationPackages: List<String> = emptyList(),
    /** Milliseconds since the latest rebuild; -1 if none yet. */
    val lastRecreationAgeMs: Long = -1,
    /** Exclusion re-checks (app sessions, Excluded-apps edits) that kept the pipeline as it was. */
    val exclusionRechecksSkipped: Int = 0,
    /** Milliseconds since audio was last written out; -1 if none yet. */
    val lastFlowAgeMs: Long = -1,
    /** Whether the running pipeline uses 32-bit float samples (false = 16-bit PCM); null before it starts. */
    val pcmFloat: Boolean? = null,
    /** Buffer the running pipeline actually uses, in samples (the setting raised to Android's minimum); 0 before it starts. */
    val bufferSamples: Int = 0,
    /** Playback sessions currently being processed. */
    val playbackSessions: Int = 0,
    /** Packages on the Excluded apps list. */
    val excludedApps: List<String> = emptyList(),
    /** Packages excluded automatically because they block audio capture ("Exclude unsupported apps"). */
    val autoExcludedApps: List<String> = emptyList(),
    /** Packages playing right now that are excluded either way, so not processed (see BaseSessionDatabase). */
    val excludedPlaying: List<String> = emptyList(),
    /** Audio-thread timing, read sizes and native audio-path counters; null before the worker runs. */
    val realtime: RealtimeDiagnostics? = null,
)

/**
 * What the audio thread has been doing since the recorder worker started (see AudioThreadStats
 * and the native RealtimeCounters), for finding where dropouts come from.
 */
data class RealtimeDiagnostics(
    /** Buffers processed. */
    val processCalls: Long,
    /** Mean, recent (last 10-20 s) maximum and session maximum time in engine.process*(), in µs. */
    val processMeanMicros: Double,
    val processRecentMaxMicros: Double,
    val processMaxMicros: Double,
    /** Real-time budget of the last buffer: its own duration, in µs. */
    val budgetMicros: Double,
    /** Buffers by process time as a share of their budget: <25%, 25-50%, 50-75%, 75-100%, over. */
    val budgetBuckets: List<Long>,
    /** Successful AudioRecord reads (generated measurement input excluded). */
    val readCalls: Long,
    /** Samples per read: requested, mean, standard deviation, min, max. */
    val readRequested: Int,
    val readMean: Double,
    val readStdDev: Double,
    val readMin: Int,
    val readMax: Int,
    /** Reads that returned fewer samples than requested. */
    val shortReads: Long,
    /** AudioTrack underruns since the worker started (across recreated tracks), and in the last minute. */
    val underrunsTotal: Long,
    val underrunsLastMinute: Long,
    /** Native counters, indexed by NativeDsp.REALTIME_*; null when the handle is gone. */
    val nativeCounters: List<Long>?,
) {
    val overruns: Long get() = budgetBuckets.lastOrNull() ?: 0L
}

private const val HEADER_WIDTH = 3
/**
 * Parses the flat array [app.siphondsp.interop.NativeDsp.getNativeTruthSnapshot] returns.
 * Returns null on a malformed/short array (should not happen against a matching native build --
 * treated as "unavailable" rather than crashing the debug screen on a schema mismatch).
 */
fun parseNativeTruthSnapshot(raw: DoubleArray?): NativeDspTruthSnapshot? {
    if (raw == null || raw.size < HEADER_WIDTH) return null
    var cursor = 0
    fun next(): Double = raw[cursor++]

    val sampleRate = next()
    val peqEnabled = next() != 0.0
    val peqPreampDb = next()

    fun readBank(): NativePeqBank? {
        if (cursor + 3 > raw.size) return null
        val rawBandCount = next().toInt()
        val leftActiveCount = next().toInt()
        val rightActiveCount = next().toInt()
        if (rawBandCount < 0 || cursor + rawBandCount * 6 > raw.size) return null
        val bands = (0 until rawBandCount).map {
            NativePeqBand(
                frequencyHz = next(),
                gainDb = next(),
                q = next(),
                type = next().toInt(),
                channel = next().toInt(),
                active = next() != 0.0,
            )
        }
        return NativePeqBank(rawBandCount, leftActiveCount, rightActiveCount, bands)
    }

    val full = readBank() ?: return null
    // The engine status block (NativeBmwDspProcessor::readEngineStatus()).
    val status = if (raw.size - cursor >= EngineStatus.SIZE) {
        EngineStatus.parse(FloatArray(EngineStatus.SIZE) { raw[cursor + it].toFloat() }).also {
            cursor += EngineStatus.SIZE
        }
    } else {
        null
    }

    return NativeDspTruthSnapshot(
        sampleRate = sampleRate,
        peq = NativePeqSnapshot(peqEnabled, peqPreampDb, full),
        status = status,
    )
}

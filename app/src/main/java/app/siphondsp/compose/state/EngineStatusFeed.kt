package app.siphondsp.compose.state

import app.siphondsp.interop.NativeDsp
import app.siphondsp.model.debug.EngineStatus
import app.siphondsp.service.DspHealthBadge
import app.siphondsp.service.RootlessAudioProcessorService
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The A/B bypass as the engine reports it (a new engine starts with it off). [on]: the switch (the
 * engine drops it while measuring). [engaged]: the untuned input is playing (on, with a loudness
 * match to play it at). [matchDb]: that level, null until measured.
 */
internal data class EngineCompare(val on: Boolean, val engaged: Boolean, val matchDb: Float?)

/** One read of the running engine, for every screen that shows its state. */
internal data class EngineStatusReading(
    /** What the engine is running; null while no engine is running (shown as unknown). */
    val status: EngineStatus?,
    /** An edit has been sent and the engine hasn't installed it yet. */
    val configPending: Boolean,
    /** Null while no engine is running. */
    val compare: EngineCompare?,
    /** The pipeline's health, refreshed about once a second. */
    val health: DspHealthBadge.Badge,
)

/**
 * The app's one poll of the running engine's state: what it runs ([EngineStatus]), whether an edit
 * is still pending, the A/B bypass and the pipeline health badge. Read every [ENGINE_STATUS_POLL_MS]
 * (the health every [HEALTH_EVERY_TICKS] reads), and after every DSP edit a few quick reads
 * [FAST_READ_MS] apart, so a switch shows the engine's answer within a frame or two of landing.
 *
 * It polls only while something collects [readings], and screens collect it only while they can be
 * seen (with `collectAsStateWithLifecycle`, see [rememberEngineStatus]): the home screen and a DSP
 * page's status strip share this one loop instead of each running their own, and nothing runs while
 * the app sits behind another one.
 */
internal object EngineStatusFeed {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val readings: StateFlow<EngineStatusReading> = channelFlow {
        // An edit cuts the wait short; a burst of edits is one wake-up.
        val edited = Channel<Unit>(Channel.CONFLATED)
        launch { AppEvents.of<AppEvent.NativeBmwDspUpdated>().collect { edited.trySend(Unit) } }
        val meter = FloatArray(NativeDsp.COMPARE_METER_SIZE)
        var health = readHealth()
        var tick = 0
        while (true) {
            if (tick++ % HEALTH_EVERY_TICKS == 0) health = readHealth()
            send(read(meter, health))
            val wasEdited = withTimeoutOrNull(ENGINE_STATUS_POLL_MS) { edited.receive() } != null
            if (wasEdited) {
                repeat(FAST_READS) {
                    delay(FAST_READ_MS)
                    send(read(meter, health))
                }
            }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(), read(FloatArray(NativeDsp.COMPARE_METER_SIZE), readHealth()))

    private fun readHealth() = DspHealthBadge.evaluate(RootlessAudioProcessorService.pipelineRuntimeSnapshot())

    private fun read(meter: FloatArray, health: DspHealthBadge.Badge) = EngineStatusReading(
        status = RootlessAudioProcessorService.engineStatus(),
        configPending = RootlessAudioProcessorService.engineConfigPending(),
        compare = if (RootlessAudioProcessorService.readNativeBmwMeter(NativeDsp.METER_COMPARE, meter)) {
            EngineCompare(
                on = meter[NativeDsp.COMPARE_REQUESTED] >= .5f,
                engaged = meter[NativeDsp.COMPARE_ENGAGED] >= .5f,
                matchDb = meter[NativeDsp.COMPARE_MATCH_DB].takeIf { meter[NativeDsp.COMPARE_MATCH_VALID] >= .5f },
            )
        } else null,
        health = health,
    )
}

// The health badge is read every this many polls: about once a second.
private const val HEALTH_EVERY_TICKS = 2 // x ENGINE_STATUS_POLL_MS (500 ms)
private const val FAST_READS = 4
private const val FAST_READ_MS = 60L

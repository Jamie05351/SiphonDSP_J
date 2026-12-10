package app.siphondsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.math.MathUtils.clamp
import app.siphondsp.BuildConfig
import app.siphondsp.MainApplication
import app.siphondsp.R
import app.siphondsp.audio.SpectrumEngine
import app.siphondsp.dsp.AutoHeadroom
import app.siphondsp.dsp.AutoHeadroomCalculator
import app.siphondsp.interop.ConvolverStatus
import app.siphondsp.interop.DspEngine
import app.siphondsp.interop.NativeDsp
import app.siphondsp.interop.NativeConfigRevisionStatus
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.ConvolverIrStore
import app.siphondsp.model.IEffectSession
import app.siphondsp.model.NativeBmwDspValues
import app.siphondsp.model.debug.NativeDspTruthSnapshot
import app.siphondsp.model.debug.RealtimeDiagnostics
import app.siphondsp.model.debug.RootlessPipelineRuntimeSnapshot
import app.siphondsp.model.preference.AudioEncoding
import app.siphondsp.model.room.AppBlocklistDatabase
import app.siphondsp.model.room.AppBlocklistRepository
import app.siphondsp.model.room.BlockedApp
import app.siphondsp.model.rootless.SessionRecordingPolicyEntry
import app.siphondsp.session.rootless.OnRootlessSessionChangeListener
import app.siphondsp.session.rootless.RootlessSessionDatabase
import app.siphondsp.session.rootless.RootlessSessionManager
import app.siphondsp.session.rootless.SessionRecordingPolicyManager
import app.siphondsp.utils.AppEvent
import app.siphondsp.utils.AppEvents
import app.siphondsp.utils.extensions.CompatExtensions.getParcelableAs
import app.siphondsp.utils.extensions.ContextExtensions.toast
import app.siphondsp.utils.extensions.PermissionExtensions.hasRecordPermission
import app.siphondsp.utils.notifications.Notifications
import app.siphondsp.utils.notifications.ServiceNotificationHelper
import app.siphondsp.utils.preferences.Preferences
import app.siphondsp.utils.sdkAbove
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RequiresApi(Build.VERSION_CODES.Q)
class RootlessAudioProcessorService : BaseAudioProcessorService() {
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    @Volatile private var mediaProjection: MediaProjection? = null
    private var mediaProjectionStartIntent: Intent? = null

    private val recorderLifecycleLock = Any()

    @Volatile
    private var recreateRecorderRequested = false

    // Set only when recovery/generator switching deliberately stops a blocking read.
    // Cleared when the worker consumes that interruption or retires that recorder.
    @Volatile
    private var expectingReadInterruption = false

    @Volatile
    private var recorderThread: Thread? = null

    @Volatile
    private var activeRecorder: AudioRecord? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private lateinit var engine: DspEngine
    private val workerAlive: Boolean
        get() = recorderThread?.isAlive == true

    private val healthHandler = Handler(Looper.getMainLooper())

    // Native DSP config pushes run here, coalesced to the latest array at ~30 Hz (see
    // CoalescingPusher): a slider drag broadcasts the whole config on every touch event, and
    // applying each one on the main thread meant a JNI call, a full native re-parse and a wait
    // on the engine lock the audio thread holds for a whole buffer.
    private val dspConfigThread = HandlerThread("NativeDspConfig").apply { start() }
    private val dspConfigHandler = Handler(dspConfigThread.looper)
    private val dspConfigPusher = CoalescingPusher<FloatArray>(
        minIntervalMs = CoalescingPusher.DSP_CONFIG_INTERVAL_MS,
        now = SystemClock::uptimeMillis,
        schedule = { delayMs, task -> dspConfigHandler.postDelayed(task, delayMs) },
        apply = ::applyNativeBmwDspValues,
    )
    // The last DSP values handed to the pusher -- not the last applied, so re-submitting them
    // (to recompute the automatic headroom after a PEQ change) can't replace a newer one still
    // queued with an older one.
    @Volatile private var latestDspValues: FloatArray? = null
    // Automatic headroom, computed on dspConfigThread only (see applyNativeBmwDspValues).
    private val autoHeadroom = AutoHeadroomCalculator()
    // The automatic headroom last sent to the engine, for the Output page; null in manual mode.
    @Volatile private var appliedAutoHeadroomDb: Float? = null
    // Lifecycle metadata is protected by recorderLifecycleLock. Per-buffer telemetry has one
    // writer (the recorder worker) and volatile readers; no lock or allocation on the hot path.
    private var pipelineStartedAt = 0L
    private var flowExpectedSince = 0L
    private var recreationSince = -1L
    private var recreationInProgress = false
    private var recreationReason = ""
    private var closeEngineOnWorkerExit = false
    private var lastHealth: AudioPipelineHealth.Result? = null
    private val recoveryTimes = ArrayDeque<Long>()
    @Volatile private var lastSuccessfulRead = -1L
    @Volatile private var lastSuccessfulProcess = -1L
    @Volatile private var lastSuccessfulWrite = -1L
    @Volatile private var consecutiveReadFailures = 0
    @Volatile private var consecutiveWriteFailures = 0
    @Volatile private var recorderSuspended = false
    @Volatile private var startupDiagnostics: StartupAudioDiagnostics? = null
    @Volatile private var totalRecoveries = 0
    // Pipeline rebuilds actually performed (every cause), for the Native DSP Truth screen.
    @Volatile private var pipelineRecreations = 0
    @Volatile private var lastRecreationReason: String? = null
    @Volatile private var lastRecreationPackages: Set<String> = emptySet()
    @Volatile private var lastRecreationAt = -1L
    // Exclusion re-checks that found nothing that had to change, so rebuilt nothing.
    @Volatile private var exclusionRechecksSkipped = 0
    // The packages behind the pending recreation, when an app change asked for it.
    private var recreationPackages: Set<String> = emptySet()
    // What the current pipeline really runs at, for the home screen's Settings cell.
    @Volatile private var activePcmFloat: Boolean? = null
    @Volatile private var activeBufferSamples = 0
    // Per-buffer timing and read sizes from the worker, for the Native truth screen.
    private val audioStats = AudioThreadStats()

    private val startupDiagnosticsFinisher = Runnable {
        startupDiagnostics?.finishIfDue()
    }

    // Debounced cancellation of idleSinceMillis -- see onSessionChanged()'s comment. Scheduled
    // (not run immediately) when the session list becomes non-empty, and cancelled via
    // removeCallbacks() if it flaps back to idle before firing, so a brief flap never touches
    // idleSinceMillis at all -- only a return to activity that genuinely persists for
    // IDLE_SUSPEND_DEBOUNCE_MS clears it.
    private val idleTimerResetRunnable = Runnable {
        synchronized(recorderLifecycleLock) {
            if (!isProcessorIdle) idleSinceMillis = 0L
        }
    }

    private val healthWatchdog = object : Runnable {
        override fun run() {
            synchronized(recorderLifecycleLock) {
                if (isServiceDisposing || isProcessorDisposing) return
                checkPipelineHealthLocked()
                if (!isServiceDisposing && !isProcessorDisposing)
                    healthHandler.postDelayed(this, AudioPipelineHealth.WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private lateinit var sessionManager: RootlessSessionManager
    // For the diagnostics snapshot, which can run before onCreate() has set sessionManager up.
    private fun sessionDatabaseOrNull() =
        if (::sessionManager.isInitialized) sessionManager.sessionDatabase else null

    // Apps excluded for blocking capture, by package, when that setting is on.
    private fun autoExcludedPackages(): List<String> {
        if (!excludeRestrictedSessions || !::sessionManager.isInitialized) return emptyList()
        // getPackagesForUid, not getNameForUid: a shared uid names its group
        // ("android.uid.system:1000"), not the packages that would match excludedPlaying.
        return sessionManager.sessionPolicyDatabase.getRestrictedUids()
            .flatMap { packageManager.getPackagesForUid(it)?.toList().orEmpty() }
            .distinct()
    }
    private var sessionLossRetryCount = 0

    @Volatile
    private var isProcessorIdle = false

    // Mirrors NativeBmwDspValues[INDEX_MEAS_GEN_TYPE] != 0, kept in step with every config push
    // (initial load, live broadcast, preset restore) below. Read from runRecorderLoop so it can
    // bypass the real AudioPlaybackCaptureConfiguration capture entirely while the generator is
    // active -- see the comment at its read site for why that's necessary, not just an
    // optimisation.
    @Volatile
    private var measGenActive = false

    @Volatile
    private var idleSinceMillis = 0L

    @Volatile
    private var suspendOnIdle = false

    @Volatile
    private var excludeRestrictedSessions = false

    @Volatile
    private var isProcessorDisposing = false

    @Volatile
    private var isServiceDisposing = false

    private val preferences: Preferences.App by inject()
    private val preferencesVar: Preferences.Var by inject()

    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    // Main-thread work: the excluded-apps list and the app's events. Not Main.immediate, so an
    // event sent from the main thread is handled after the sender returns (as the local
    // broadcasts it replaces were).
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // The excluded apps, as last read from the database (null until the first read).
    @Volatile
    private var blockedApps: List<BlockedApp>? = null

    // The exclusions the live AudioRecord was built with (null before the first build). Written
    // by buildAudioRecord() on the worker, read by recheckExclusions() on the main thread.
    @Volatile
    private var builtExclusions: ExclusionSet? = null

    // App-session churn, Excluded-apps edits and the "exclude restricted" setting come here
    // rather than straight to requestAudioRecordRecreation(): a burst is checked once, and the
    // pipeline is only rebuilt when what it excludes really has to change.
    private val exclusionRecheckGate by lazy {
        ExclusionRecheckGate(
            debounceMs = EXCLUSION_RECHECK_DEBOUNCE_MS,
            maxWaitMs = EXCLUSION_RECHECK_MAX_WAIT_MS,
            now = SystemClock::elapsedRealtime,
            schedule = { delay, task -> healthHandler.postDelayed(task, delay) },
            check = ::recheckExclusions,
        )
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this

        audioManager = getSystemService<AudioManager>()!!
        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!

        // Called as early as onCreate() can manage -- right after the trivial getSystemService()
        // lookups above, before any of the slower setup below (session-manager/database wiring,
        // and especially DspEngine's construction, which does synchronous disk I/O to
        // load the persisted PEQ/DSP config). Android budgets a limited window for a foreground
        // service to actually call startForeground() after starting; on slow/contended storage,
        // that disk I/O finishing first could push this call past the window
        // (ForegroundServiceDidNotStartInTimeException on Android 12+) or just stall startup
        // visibly. This doesn't change this call's relationship to mediaProjection (still set up
        // later, in onStartCommand(), same as before this reorder) -- only its position relative
        // to the slower unrelated setup steps within this same onCreate().
        startForeground(
            Notifications.ID_SERVICE_STATUS,
            ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        sessionManager = RootlessSessionManager(this)
        sessionManager.sessionDatabase.setOnSessionLossListener(onSessionLossListener)
        sessionManager.sessionDatabase.setOnAppProblemListener(onAppProblemListener)
        sessionManager.sessionDatabase.registerOnSessionChangeListener(onSessionChangeListener)
        sessionManager.sessionPolicyDatabase.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)

        engine = DspEngine(this)
        val savedDspValues = NativeBmwDspValues.load(this)
        measGenActive = isMeasGenActive(savedDspValues)
        latestDspValues = savedDspValues
        // A PEQ change (an edit, the preamp, an import, a sample-rate rebuild) moves the response
        // the automatic headroom follows: queue a recompute on the config thread.
        engine.onPeqApplied = {
            latestDspValues?.takeIf(AutoHeadroom::isAuto)?.let(dspConfigPusher::submit)
        }
        // The engine pushed its saved config itself, with the manual headroom; in auto mode,
        // replace it with the computed one.
        if (AutoHeadroom.isAuto(savedDspValues)) submitNativeBmwDspValues(savedDspValues)
        // The convolver's stored IR: read, resampled and transformed off the main thread.
        dspConfigHandler.post { loadStoredConvolverIr() }

        mainScope.launch {
            AppEvents.flow.collect { event ->
                when (event) {
                    AppEvent.RestartCapture -> restartRecording()
                    is AppEvent.NativeBmwDspUpdated -> submitNativeBmwDspValues(event.values)
                    AppEvent.PresetLoaded -> resyncNativeBmwStateFromDisk()
                    else -> Unit
                }
            }
        }

        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        loadFromPreferences(getString(R.string.key_powersave_suspend))
        loadFromPreferences(getString(R.string.key_session_exclude_restricted))

        mainScope.launch {
            blockedAppRepository.blocklist.collect {
                blockedApps = it
                Timber.d("Excluded apps changed; ignored=${!workerAlive}")
                if (workerAlive) exclusionRecheckGate.request("Excluded apps list changed")
            }
        }
        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)
        recreateRecorderRequested = false
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        Timber.d("onStartCommand")

        when (intent.action) {
            null -> Timber.wtf("onStartCommand: intent.action is null")
            ACTION_START -> Timber.d("Starting service")
            ACTION_STOP -> {
                Timber.d("Stopping service")
                stopServiceSafely("stop requested (ACTION_STOP)")
                return START_NOT_STICKY
            }
        }

        synchronized(recorderLifecycleLock) {
            if (isServiceDisposing || isProcessorDisposing) return START_NOT_STICKY
            if (workerAlive) {
                checkPipelineHealthLocked()
                return START_NOT_STICKY
            }
        }

        notificationManager.cancel(Notifications.ID_SERVICE_SESSION_LOSS)
        notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)

        // Reuse a live projection after worker exit; Android projection authorization is not
        // a reusable token. A revoked projection still follows the existing stop/auth flow.
        if (mediaProjection == null) {
            mediaProjectionStartIntent = intent.extras?.getParcelableAs(EXTRA_MEDIA_PROJECTION_DATA)
            mediaProjection = try {
                mediaProjectionManager.getMediaProjection(Activity.RESULT_OK, mediaProjectionStartIntent!!)
            }
            catch (ex: Exception) {
                Timber.e("Failed to acquire media projection")
                discardAuthorization()
                Timber.e(ex)
                null
            }
            mediaProjection?.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        }

        if (mediaProjection != null) {
            startRecording()
            AppEvents.send(AppEvent.ServiceStarted)
        }
        else {
            StartupAudioDiagnostics.logImmediateFailure(
                "service start",
                StartupAudioDiagnostics.Result.MEDIA_PROJECTION,
                "MediaProjection unavailable",
            )
            Timber.w("Failed to capture audio")
            stopServiceSafely("MediaProjection unavailable, failed to capture audio")
        }

        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        AudioHealthLog.record(this, "SERVICE DESTROYED")
        if (activeInstance === this) activeInstance = null
        synchronized(recorderLifecycleLock) { isServiceDisposing = true }
        healthHandler.removeCallbacks(healthWatchdog)
        healthHandler.removeCallbacks(startupDiagnosticsFinisher)
        healthHandler.removeCallbacks(idleTimerResetRunnable)
        exclusionRecheckGate.cancel()
        startupDiagnostics?.finishIfDue(force = true)
        stopRecording()
        // No new config pushes into an engine that is about to close. One already running is
        // safe: engine.close() frees the handle under nativeLock, which configureNativeBmwDsp()
        // holds for its whole call and re-checks the handle under.
        dspConfigThread.quit()
        val closeEngineNow = synchronized(recorderLifecycleLock) {
            // A stuck native process holds the engine's handle lock. Do not block the main thread
            // indefinitely or dispose its engine while it still owns the audio pipeline.
            if (workerAlive) {
                closeEngineOnWorkerExit = true
                false
            } else true
        }
        if (closeEngineNow) engine.close()

        stopForeground(STOP_FOREGROUND_REMOVE)
        AppEvents.send(AppEvent.ServiceStopped)

        mainScope.cancel()
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null

        sessionManager.sessionPolicyDatabase.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager.sessionDatabase.unregisterOnSessionChangeListener(onSessionChangeListener)
        sessionManager.destroy()

        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

        applicationScope.cancel()

        super.onDestroy()
    }

    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        loadFromPreferences(key)
    }

    private val projectionCallback = object: MediaProjection.Callback() {
        override fun onStop() {
            if(isServiceDisposing)
                return

            Timber.w("Capture permission revoked. Stopping service.")
            discardAuthorization()

            if(!preferencesVar.get<Boolean>(R.string.key_is_activity_active))
                this@RootlessAudioProcessorService.toast(getString(R.string.capture_permission_revoked_toast))

            notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
            stopServiceSafely("capture permission revoked")
        }
    }

    /** The saved capture permission is no good any more: the next start asks again. */
    private fun discardAuthorization() {
        Timber.i("mediaProjectionStartIntent discarded")
        (application as MainApplication).mediaProjectionStartIntent = null
    }

    private fun isMeasGenActive(values: FloatArray) =
        values.getOrElse(NativeBmwDspValues.INDEX_MEAS_GEN_TYPE) { 0f } != 0f

    // Backup restores send AppEvent.PresetLoaded, which otherwise doesn't reach the BMW
    // DSP/PEQ engine state. Re-read both stores from disk and push them to the running engine so
    // a restored backup actually takes effect.
    private fun resyncNativeBmwStateFromDisk() {
        // Through the same pusher as the broadcasts, so a drag preview still queued there can't
        // land after (and overwrite) the restored config.
        submitNativeBmwDspValues(NativeBmwDspValues.load(this))
        // Only when the stored IRs or mode changed: rebuilding four kernels (and crossfading every
        // band) on each preset switch is wasted work.
        dspConfigHandler.post { loadStoredConvolverIrIfChanged() }
        if (!engine.configureNativeBmwPeq(BmwPeqState.loadPersisted(this), persistOnSuccess = false, source = "preset-restore")) {
            Timber.e("Failed to apply native BMW PEQ configuration after preset/profile load")
        }
    }

    private val convolverControlLock = Any()
    // Why each slot (-1 stereo, 0..2 bands) and the mode last failed; null entries are fine.
    // Kept per slot so reloading one slot can't erase another's error.
    private val convolverSlotErrors = arrayOfNulls<String>(4)
    @Volatile private var convolverModeError: String? = null
    @Volatile private var convolverLoadError: String? = null
    // ConvolverIrStore.fingerprint() as of the last full load; null forces the next one.
    @Volatile private var loadedConvolverFingerprint: String? = null

    private fun publishConvolverErrors() {
        val all = convolverSlotErrors.filterNotNull() + listOfNotNull(convolverModeError)
        convolverLoadError = all.takeIf { it.isNotEmpty() }?.joinToString("; ")
        convolverLoadError?.also { Timber.e("Convolver configuration: $it") }
    }

    /**
     * All slots load before the persisted mode is applied; native rejects an incomplete band
     * set. With the crossovers bypassed, per-band stays selected and native runs the stereo slot
     * until the split is back.
     */
    private fun loadStoredConvolverIr(): String? = synchronized(convolverControlLock) {
        val fingerprint = ConvolverIrStore.fingerprint(this)
        for (band in -1..2) convolverSlotErrors[band + 1] = loadStoredConvolverSlot(band)
        convolverModeError = engine.setConvolverMode(ConvolverIrStore.mode(this))
        if (convolverModeError != null) engine.setConvolverMode(ConvolverIrStore.MODE_STEREO)
        // Recorded even when a file was rejected: the same bad file is not retried on every
        // preset switch (its error stays shown); changing the files or mode retries it.
        loadedConvolverFingerprint = fingerprint
        publishConvolverErrors()
        convolverLoadError
    }

    /**
     * A preset or restore load: reloads the IRs only when the stored files or mode changed, or
     * the engine lost a slot that had loaded fine (a failed sample-rate rebuild, say), so a
     * preset switch still recovers what a full reload would. A file that was rejected isn't
     * retried until it changes, and a slot whose state can't be read counts as fine.
     */
    private fun loadStoredConvolverIrIfChanged() {
        val lostSlot = (-1..2).any { band ->
            ConvolverIrStore.hasIr(this, band) && convolverSlotErrors[band + 1] == null &&
                (if (band == -1) engine.convolverStatus() else engine.bandConvolverStatus(band))
                    ?.let { !it.loaded || it.streamFrames == 0 } == true
        }
        if (lostSlot || ConvolverIrStore.fingerprint(this) != loadedConvolverFingerprint) loadStoredConvolverIr()
    }

    // The store's file lock covers the existence check and the read, so an import swapping the
    // band folder can't make a slot look missing (and clear it) mid-swap. Lock order: this
    // service's convolverControlLock, then the store's.
    private fun loadStoredConvolverSlot(band: Int): String? = synchronized(convolverControlLock) {
        require(band in -1..2)
        ConvolverIrStore.withFilesLocked {
            val file = ConvolverIrStore.irFile(this, band)
            if (!file.isFile) {
                if (band == -1) engine.clearConvolverIr() else engine.clearBandConvolverIr(band)
                null
            } else if (band == -1) engine.loadConvolverIr(file.absolutePath)
            else engine.loadBandConvolverIr(band, file.absolutePath)
        }
    }

    private fun reloadConvolverSlot(band: Int): String? = synchronized(convolverControlLock) {
        loadedConvolverFingerprint = null
        val error = loadStoredConvolverSlot(band)
        convolverSlotErrors[band + 1] = error
        // A slot loading can make the stored mode applicable again (per-band waiting on its last
        // IR); a cleared band slot drops native to stereo. Reapply it so the mode error reflects now.
        val stored = ConvolverIrStore.mode(this)
        convolverModeError = if (engine.convolverMode() != stored) engine.setConvolverMode(stored) else null
        publishConvolverErrors()
        error
    }

    private fun reloadBandConvolverSet(): String? = synchronized(convolverControlLock) {
        loadedConvolverFingerprint = null
        // Back to the stored mode afterwards (the source of truth), not the engine's: an earlier
        // failure can have left the engine on stereo while per-band is what's selected.
        val stored = ConvolverIrStore.mode(this)
        engine.setConvolverMode(ConvolverIrStore.MODE_STEREO)?.let { return@synchronized it }
        var error: String? = null
        for (band in 0..2) {
            val slotError = loadStoredConvolverSlot(band)
            convolverSlotErrors[band + 1] = slotError
            if (error == null) error = slotError
        }
        // Either the mode applies again, or the set fell back to stereo: no older mode error stands.
        convolverModeError = null
        if (error == null) {
            error = engine.setConvolverMode(stored)
            convolverModeError = error
        }
        if (error != null) ConvolverIrStore.setMode(this, ConvolverIrStore.MODE_STEREO)
        publishConvolverErrors()
        error
    }

    private fun applyConvolverMode(mode: Int): String? = synchronized(convolverControlLock) {
        val old = engine.convolverMode() ?: ConvolverIrStore.mode(this)
        engine.setConvolverMode(mode)?.let { return@synchronized it }
        if (!ConvolverIrStore.setMode(this, mode)) {
            engine.setConvolverMode(old)
            return@synchronized "Could not save the convolution mode"
        }
        loadedConvolverFingerprint = null
        convolverModeError = null
        publishConvolverErrors()
        null
    }

    private fun submitNativeBmwDspValues(values: FloatArray) {
        latestDspValues = values
        dspConfigPusher.submit(values)
    }

    /** Runs on [dspConfigThread]. */
    private fun applyNativeBmwDspValues(values: FloatArray) {
        // With automatic headroom on, the engine gets the computed headroom in place of the
        // manual one -- worked out here, never on the audio thread, from these values and the PEQ
        // the engine is running. The saved values keep the manual headroom.
        // 0 until the recorder first opens; the native processor itself starts at 48 kHz.
        val sampleRate = engine.sampleRate.takeIf { it >= 8000f } ?: 48_000f
        val pushed = autoHeadroom.effectiveValues(values, engine.appliedPeqState, sampleRate.toDouble())
        val autoDb = if (pushed !== values) pushed[NativeBmwDspValues.INDEX_HEADROOM] else null
        // measGenActive must only reflect state the native engine actually adopted -- flipping
        // it from the raw array regardless of whether configureNativeBmwDsp() accepted it would
        // desync the Kotlin mirror from native's real config (e.g. on a size/validation
        // rejection), sending the recorder loop down the wrong branch (zero-fill vs real
        // capture) for whatever native is actually doing.
        if (!engine.configureNativeBmwDsp(pushed)) {
            Timber.e("Failed to apply native BMW DSP configuration")
            return
        }
        appliedAutoHeadroomDb = autoDb
        // Applied right here, not posted to the main thread: a posted transition would leave a
        // window where native already runs the new generator state while the recorder loop
        // still reads the old mirror, and could run after onDestroy. Everything it touches is
        // guarded by recorderLifecycleLock, and recreation requests are ignored once the service
        // is disposing.
        applyMeasGenTransition(isMeasGenActive(values))
    }

    /**
     * Applies a freshly-confirmed measGenActive value, handling both transition directions.
     * Rising (off -> on): the worker won't notice measGenActive until it next reaches the top of
     * runRecorderLoop, and with nothing else playing it's likely already parked in a blocking
     * AudioRecord.read() that may never return on its own -- force it out via
     * unblockRecorderForMeasurementGenerator(). Falling (on -> off): the AudioRecord sat unread
     * (see runRecorderLoop's zero-fill branch) for however long the generator was active, so
     * resuming real recorder.read() calls on it risks a stale/discontinuous first read -- request
     * a clean recreate instead of just letting reads resume on whatever was left sitting there.
     */
    private fun applyMeasGenTransition(newActive: Boolean) {
        val wasActive = synchronized(recorderLifecycleLock) {
            val previous = measGenActive
            measGenActive = newActive
            if (previous != newActive) flowExpectedSince = SystemClock.elapsedRealtime()
            previous
        }
        if (newActive && !wasActive) {
            unblockRecorderForMeasurementGenerator()
        } else if (!newActive && wasActive) {
            requestAudioRecordRecreation()
        }
    }

    // Enabling the generator only flips measGenActive; the worker won't notice until it next
    // reaches the top of runRecorderLoop. If no other app is playing, the worker is likely
    // already parked in a blocking AudioRecord.read() that may never return on its own (see the
    // comment at that read site), so the flag would go unobserved indefinitely and the generator
    // would stay silent. Force the worker out of that read the same way stopRecording() does --
    // stop() the live AudioRecord under the lifecycle lock -- and flag a recreate so it rebuilds
    // a fresh recorder next iteration instead of trying to keep using the now-stopped one.
    private fun unblockRecorderForMeasurementGenerator() {
        synchronized(recorderLifecycleLock) {
            requestRecreationLocked("measurement generator enabled", unblock = true)
        }
    }

    private val onSessionLossListener = object: RootlessSessionDatabase.OnSessionLossListener {
        override fun onSessionLost(sid: Int) {
            if(!preferences.get<Boolean>(R.string.key_session_loss_ignore)) {
                if(sessionLossRetryCount < SESSION_LOSS_MAX_RETRIES) {
                    sessionLossRetryCount++
                    Timber.d("Session lost. Retry count: $sessionLossRetryCount/$SESSION_LOSS_MAX_RETRIES")
                    sessionManager.pollOnce(false)
                    restartRecording()
                    return
                }
                else {
                    sessionLossRetryCount = 0
                    Timber.d("Giving up on saving session. User interaction required.")
                }

                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
                ServiceNotificationHelper.pushSessionLossNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent)
                this@RootlessAudioProcessorService.toast(getString(R.string.session_control_loss_toast), false)
                Timber.w("Terminating service due to session loss")
                stopServiceSafely("session control lost to another app")
            }
        }
    }

    private val onSessionChangeListener = object : OnRootlessSessionChangeListener {
        override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
            synchronized(recorderLifecycleLock) {
                val idle = sessionList.isEmpty()
                if (isProcessorIdle && !idle) flowExpectedSince = SystemClock.elapsedRealtime()
                isProcessorIdle = idle
                if (idle) startupDiagnostics?.markExpectedIdle()
            }
            if(!isProcessorIdle) {
                sessionLossRetryCount = 0
                // Don't clear idleSinceMillis synchronously here -- some apps (observed with
                // Spotify loaded-but-paused) intermittently register/unregister their audio
                // session while producing no real audio, flapping sessionList empty<->non-empty
                // faster than IDLE_SUSPEND_DEBOUNCE_MS. Clearing immediately on every such blip
                // means idleSinceMillis never accumulates the continuous idle time suspend-on-idle
                // requires, so the recorder/track never suspend and the pipeline (and its
                // MEDIA_PROJECTION foreground-service wake lock) stays live indefinitely even
                // though nothing is actually playing. Only clear it once "not idle" has genuinely
                // persisted for that same window -- idleTimerResetRunnable, cancelled below if it
                // flaps back to idle first. Remove-then-post so a repeated not-idle event (no
                // idle transition in between) restarts one fresh window rather than stacking
                // redundant pending callbacks.
                healthHandler.removeCallbacks(idleTimerResetRunnable)
                healthHandler.postDelayed(idleTimerResetRunnable, IDLE_SUSPEND_DEBOUNCE_MS)
            }
            else {
                healthHandler.removeCallbacks(idleTimerResetRunnable)
                if(idleSinceMillis == 0L) {
                    idleSinceMillis = SystemClock.elapsedRealtime()
                }
            }

            Timber.d("onSessionChanged: isProcessorIdle=$isProcessorIdle")
            ServiceNotificationHelper.pushServiceNotification(
                this@RootlessAudioProcessorService,
                sessionList.map { it.value }.toTypedArray()
            )
        }
    }

    private val onAppProblemListener = object : RootlessSessionDatabase.OnAppProblemListener {
        override fun onAppProblemDetected(uid: Int) {
            if(!preferences.get<Boolean>(R.string.key_session_app_problem_ignore)) {
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

                // The app is open (MainActivity hosts the compatibility screen too): show it now.
                if(preferencesVar.get<Boolean>(R.string.key_is_activity_active)) {
                    startActivity(
                        ServiceNotificationHelper.createAppTroubleshootIntent(
                            this@RootlessAudioProcessorService,
                            mediaProjectionStartIntent,
                            uid,
                            directLaunch = true
                        )
                    )
                    notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
                }
                else {
                    ServiceNotificationHelper.pushAppIssueNotification(
                        this@RootlessAudioProcessorService,
                        mediaProjectionStartIntent,
                        uid
                    )
                }

                this@RootlessAudioProcessorService.toast(getString(R.string.session_app_compat_toast), false)
                Timber.w("Terminating service due to app incompatibility; redirect user to troubleshooting options")
                stopServiceSafely("app incompatible with capture")
            }
        }
    }

    private val onSessionPolicyChangeListener = object : SessionRecordingPolicyManager.OnSessionRecordingPolicyChangeListener {
        override fun onSessionRecordingPolicyChanged(
            sessionList: HashMap<String, SessionRecordingPolicyEntry>,
            isMinorUpdate: Boolean,
            changedPackages: Set<String>,
        ) {
            if(!excludeRestrictedSessions) {
                Timber.d("onRestrictedSessionChanged: blocked; excludeRestrictedSessions disabled")
                return
            }

            if(!isMinorUpdate) {
                Timber.d("onRestrictedSessionChanged: major update (%s); re-checking exclusions",
                    changedPackages.joinToString())
                // Called on the session-polling thread; the gate lives on the main thread.
                healthHandler.post {
                    if (workerAlive) exclusionRecheckGate.request("app capture policy changed", changedPackages)
                }
            }
            else {
                Timber.d("onRestrictedSessionChanged: minor update detected")
                // An app the live AudioRecord still excludes for blocking capture (kept after it
                // stopped) is back, now allowing it: a minor update to the log, but it must be
                // released or its audio stays unprocessed.
                val allowed = sessionList.values.filter { !it.isRestricted && it.uid > 0 }
                val returned = allowed.filter { builtExclusions?.excludesAnyOf(listOf(it.uid)) == true }
                if (returned.isNotEmpty()) {
                    val packages = returned.map { it.packageName }
                    healthHandler.post {
                        if (workerAlive) exclusionRecheckGate.request("excluded app now allows capture", packages)
                    }
                }
            }
        }
    }

    private fun loadFromPreferences(key: String?) {
        when (key) {
            getString(R.string.key_powersave_suspend) -> {
                suspendOnIdle = preferences.get<Boolean>(R.string.key_powersave_suspend)
                Timber.d("Suspend on idle set to $suspendOnIdle")
            }
            getString(R.string.key_session_exclude_restricted) -> {
                excludeRestrictedSessions = preferences.get<Boolean>(R.string.key_session_exclude_restricted)
                Timber.d("Exclude restricted set to $excludeRestrictedSessions")
                if (workerAlive) exclusionRecheckGate.request("exclude-restricted setting changed")
            }
        }
    }

    // What the next AudioRecord should exclude, from the current settings and capture-policy log.
    private fun computeExclusions(): ExclusionSet = ExclusionSet(
        restricted = if (excludeRestrictedSessions) sessionManager.sessionPolicyDatabase.getRestrictedUids().toSet() else emptySet(),
        blocked = blockedApps?.map { it.uid }?.toSet().orEmpty(),
        self = Process.myUid(),
        excludeRestricted = excludeRestrictedSessions,
    )

    // Main thread, from exclusionRecheckGate: rebuilds only if the exclusions must change.
    private fun recheckExclusions(reasons: Set<String>, packages: Set<String>) {
        if (!workerAlive || isProcessorDisposing || isServiceDisposing) return
        val why = reasons.joinToString(", ") + if (packages.isEmpty()) "" else " (${packages.joinToString()})"
        // Not read yet: the first build hasn't reached its read, and will see this change.
        val built = builtExclusions ?: return
        val now = computeExclusions()
        val comparison = ExclusionSet.compare(built, now, sessionManager.sessionPolicyDatabase.getPolicyUids())
        if (!comparison.needsRebuild) {
            exclusionRechecksSkipped++
            Timber.i("Exclusions unchanged (%d UIDs%s), keeping the pipeline: %s", built.all.size,
                if (comparison.stopped.isEmpty()) "" else "; ${comparison.stopped.size} stopped, still excluded", why)
            return
        }
        Timber.i("Exclusions changed (added %s, released %s): %s", comparison.added, comparison.released, why)
        requestAudioRecordRecreation("exclusions changed: ${reasons.joinToString(", ")}", packages)
    }

    fun requestAudioRecordRecreation(reason: String = "configuration/session policy changed") {
        requestAudioRecordRecreation(reason, emptySet())
    }

    // As above, naming the app(s) whose change asked for it (for the diagnostics).
    private fun requestAudioRecordRecreation(reason: String, packages: Set<String>) {
        // Even configuration changes must unblock an idle read; otherwise the pending request
        // can never reach the worker's recreation branch while no media is being captured.
        synchronized(recorderLifecycleLock) { requestRecreationLocked(reason, unblock = true, packages) }
    }

    private fun requestRecreationLocked(reason: String, unblock: Boolean, packages: Set<String> = emptySet()) {
        if (isProcessorDisposing || isServiceDisposing || !workerAlive) return
        if (!recreateRecorderRequested && !recreationInProgress) {
            recreationSince = SystemClock.elapsedRealtime()
            recreationReason = reason
            recreationPackages = packages
            Timber.i("Audio pipeline recreation requested: %s", reason)
        } else {
            recreationPackages = recreationPackages + packages
        }
        recreateRecorderRequested = true
        if (unblock) {
            expectingReadInterruption = true
            safeStop(activeRecorder)
            safeStop(activeTrack)
        }
    }

    private fun stopServiceSafely(reason: String) {
        AudioHealthLog.record(this, "SERVICE STOP: $reason")
        synchronized(recorderLifecycleLock) { isServiceDisposing = true }
        healthHandler.removeCallbacks(healthWatchdog)
        stopSelf()
    }

    private fun beginStartupDiagnostics(
        reason: String,
        sampleRate: Int,
        encoding: AudioEncoding,
        bufferSizeBytes: Int,
        bufferSamples: Int,
    ): StartupAudioDiagnostics {
        startupDiagnostics?.finishIfDue(force = true)
        healthHandler.removeCallbacks(startupDiagnosticsFinisher)
        val probe = StartupAudioDiagnostics.begin(
            reason = reason,
            sampleRate = sampleRate,
            encodingName = encoding.name,
            bufferSizeBytes = bufferSizeBytes,
            bufferSamples = bufferSamples,
            mediaProjectionReady = mediaProjection != null,
            nativeHandleReady = engine.isNativeHandleReady(),
            measurementGeneratorActive = measGenActive,
            processorIdle = isProcessorIdle,
        )
        startupDiagnostics = probe
        // This is intentionally Handler-driven rather than audio-loop-driven. If READ_BLOCKING or
        // WRITE_BLOCKING never returns, the diagnostic still emits at the one-second deadline.
        healthHandler.postDelayed(startupDiagnosticsFinisher, StartupAudioDiagnostics.WINDOW_MS)
        return probe
    }

    private fun realtimeDiagnostics(): RealtimeDiagnostics? {
        val stats = audioStats
        if (!::engine.isInitialized || (stats.processCallCount == 0L && stats.readCallCount == 0L)) return null
        val counters = LongArray(NativeDsp.REALTIME_COUNT)
        val countersRead = engine.readRealtimeCounters(counters)
        val (underrunsTotal, underrunsLastMinute) = stats.underruns(SystemClock.elapsedRealtime())
        return RealtimeDiagnostics(
            processCalls = stats.processCallCount,
            processMeanMicros = stats.processMeanMicros,
            processRecentMaxMicros = stats.processRecentMaxMicros,
            processMaxMicros = stats.processMaxMicros,
            budgetMicros = stats.budgetMicros,
            budgetBuckets = stats.budgetBucketCounts,
            readCalls = stats.readCallCount,
            readRequested = stats.readRequestedSamples,
            readMean = stats.readMean,
            readStdDev = stats.readStdDev,
            readMin = stats.readMinSamples,
            readMax = stats.readMaxSamples,
            shortReads = stats.shortReadCount,
            underrunsTotal = underrunsTotal,
            underrunsLastMinute = underrunsLastMinute,
            nativeCounters = if (countersRead) counters.toList() else null,
        )
    }

    // Called under the existing lifecycle lock so state getters cannot race release().
    private fun checkPipelineHealthLocked() {
        val now = SystemClock.elapsedRealtime()
        val recorderState = activeRecorder?.state
        val recordingState = activeRecorder?.recordingState
        val trackState = activeTrack?.state
        val playState = activeTrack?.playState
        val snapshot = AudioPipelineHealth.Snapshot(
            now, workerAlive, isProcessorDisposing || isServiceDisposing,
            recorderState == AudioRecord.STATE_INITIALIZED,
            recordingState == AudioRecord.RECORDSTATE_RECORDING,
            trackState == AudioTrack.STATE_INITIALIZED, playState == AudioTrack.PLAYSTATE_PLAYING,
            pipelineStartedAt, flowExpectedSince,
            lastSuccessfulRead, lastSuccessfulProcess, lastSuccessfulWrite,
            consecutiveReadFailures, consecutiveWriteFailures,
            isProcessorIdle, recorderSuspended, measGenActive,
            recreateRecorderRequested, recreationInProgress, recreationSince,
        )
        val health = AudioPipelineHealth.evaluate(snapshot)
        activeTrack?.let { track ->
            try { audioStats.sampleUnderruns(track.underrunCount, now) } catch (_: Exception) {}
        }
        if (health != lastHealth) {
            fun age(time: Long) = if (time < 0) -1 else now - time
            Timber.i(
                "Audio pipeline %s -> %s: %s; ages read/process/write=%s/%s/%sms; " +
                    "record=%s/%s track=%s/%s failures=%s/%s idle=%s suspended=%s generator=%s recreate=%s/%s",
                lastHealth?.state, health.state, health.reason,
                age(snapshot.lastRead), age(snapshot.lastProcess), age(snapshot.lastWrite),
                recorderState, recordingState, trackState, playState,
                snapshot.readFailures, snapshot.writeFailures, isProcessorIdle, recorderSuspended,
                measGenActive, recreateRecorderRequested, recreationInProgress,
            )
            AudioHealthLog.record(this, "PIPELINE ${lastHealth?.state ?: "-"} -> ${health.state}: ${health.reason}")
            if (health.state == AudioPipelineHealth.State.HEALTHY && recreationSince >= 0) {
                Timber.i("Audio pipeline recovery succeeded: %s", recreationReason)
                recreationSince = -1
            }
            lastHealth = health
        }
        when (health.state) {
            AudioPipelineHealth.State.STALLED -> {
                while (recoveryTimes.isNotEmpty() && now - recoveryTimes.first() >= AudioPipelineHealth.RECOVERY_WINDOW_MS)
                    recoveryTimes.removeFirst()
                if (recoveryTimes.size >= AudioPipelineHealth.MAX_RECOVERIES_PER_WINDOW) {
                    lastHealth = AudioPipelineHealth.Result(AudioPipelineHealth.State.FAILED, "recovery budget exhausted")
                    Timber.e("Audio pipeline recovery failed: retry budget exhausted (%s)", health.reason)
                    stopServiceSafely("recovery budget exhausted (${health.reason})")
                } else {
                    recoveryTimes.addLast(now)
                    totalRecoveries++
                    AudioHealthLog.record(this, "RECOVERY #$totalRecoveries: ${health.reason}")
                    requestRecreationLocked(health.reason, unblock = true)
                }
            }
            AudioPipelineHealth.State.FAILED -> {
                Timber.e("Audio pipeline recovery failed: %s", health.reason)
                stopServiceSafely("pipeline failed (${health.reason})")
            }
            else -> Unit
        }
    }

    @SuppressLint("BinaryOperationInTimber")
    private fun startRecording() {
        synchronized(recorderLifecycleLock) {
            if (isServiceDisposing || isProcessorDisposing) return
            if(recorderThread?.isAlive == true) {
                Timber.w("startRecording: recorder thread already running")
                return
            }

            if (!hasRecordPermission()) {
                Timber.e("Record audio permission missing. Can't record")
                stopServiceSafely("record audio permission missing")
                return
            }

            isProcessorDisposing = false
            recreateRecorderRequested = false
            recreationInProgress = false
            recreationSince = -1
            expectingReadInterruption = false
            lastSuccessfulRead = -1
            lastSuccessfulProcess = -1
            lastSuccessfulWrite = -1
            consecutiveReadFailures = 0
            consecutiveWriteFailures = 0
            recorderSuspended = false
            pipelineStartedAt = SystemClock.elapsedRealtime()
            flowExpectedSince = pipelineStartedAt
            lastHealth = null

            val encoding = AudioEncoding.fromInt(
                preferences.get<String>(R.string.key_audioformat_encoding).toIntOrNull() ?: 1
            )
            val requestedSamples = preferences.get<Float>(R.string.key_audioformat_buffersize).toInt().coerceAtLeast(2)
            val bytesPerSample = if (encoding == AudioEncoding.PcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
            val encodingFormat = if (encoding == AudioEncoding.PcmShort)
                AudioFormat.ENCODING_PCM_16BIT
            else
                AudioFormat.ENCODING_PCM_FLOAT
            val sampleRate = clamp(determineSamplingRate(), 44100, 48000)
            val frameSizeBytes = CHANNEL_COUNT * bytesPerSample
            val requestedBytes = requestedSamples * bytesPerSample
            val minRecordBytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encodingFormat)
                .takeIf { it > 0 } ?: requestedBytes
            val minTrackBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, encodingFormat)
                .takeIf { it > 0 } ?: requestedBytes
            val bufferSizeBytes = alignUp(maxOf(requestedBytes, minRecordBytes, minTrackBytes), frameSizeBytes)
            val bufferSamples = bufferSizeBytes / bytesPerSample
            activePcmFloat = encoding == AudioEncoding.PcmFloat
            activeBufferSamples = bufferSamples

            Timber.i(
                "Sample rate: $sampleRate; Encoding: ${encoding.name}; " +
                    "Requested samples: $requestedSamples; Buffer samples: $bufferSamples; " +
                    "Buffer bytes: $bufferSizeBytes; HAL frames: ${determineBufferSize()}"
            )

            if(engine.sampleRate.toInt() != sampleRate) {
                Timber.d("Sampling rate changed to ${sampleRate}Hz")
                engine.sampleRate = sampleRate.toFloat()
            }

            AudioHealthLog.record(
                this,
                "PIPELINE START: ${sampleRate}Hz ${encoding.name} buffer=${bufferSamples} samples",
            )
            beginStartupDiagnostics("service start", sampleRate, encoding, bufferSizeBytes, bufferSamples)

            val worker = Thread({
                runRecorderLoop(encoding, encodingFormat, sampleRate, bufferSizeBytes, bufferSamples)
            }, "SiphonDSP-RootlessAudio")

            recorderThread = worker
            worker.start()
            healthHandler.removeCallbacks(healthWatchdog)
            healthHandler.postDelayed(healthWatchdog, AudioPipelineHealth.WATCHDOG_INTERVAL_MS)
        }
    }

    private fun runRecorderLoop(
        encoding: AudioEncoding,
        encodingFormat: Int,
        sampleRate: Int,
        bufferSizeBytes: Int,
        bufferSamples: Int
    ) {
        // This is the actual real-time buffer loop (read -> native process() -> write) and had
        // never asked for elevated scheduling -- it ran at Android's default thread priority
        // (Process.THREAD_PRIORITY_DEFAULT, nice value 0; not Java's unrelated
        // Thread.NORM_PRIORITY = 5, a different scale this loop never set or read), competing
        // with everything else on the device for CPU time same as any background
        // worker. THREAD_PRIORITY_URGENT_AUDIO is the same class the platform's own audio HAL
        // callback threads use; a foreground service (see startForeground() above) is entitled to
        // ask for it. Doesn't fix any specific slow stage on its own, but widens the scheduling
        // margin against exactly the kind of transient CPU contention (GC, UI, other threads) that
        // shows up as random, worsening audio skips on a loop with no priority protection.
        //
        // Best-effort: this runs on the BMW head unit's own (likely customized/locked-down) AOSP
        // fork, not stock Android, so a SecurityException here should degrade to "keep running at
        // default priority" rather than take the whole audio thread down.
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (e: SecurityException) {
            Timber.w(e, "runRecorderLoop: platform refused THREAD_PRIORITY_URGENT_AUDIO, continuing at default priority")
        }
        // On the fast cores, with a performance hint session asking for clocks that keep each
        // buffer's engine time under half its budget (see AudioThreadTuning).
        val tuning = AudioThreadTuning.start(applicationContext, bufferSamples / CHANNEL_COUNT, sampleRate)
        audioStats.reset()

        var recorder: AudioRecord? = null
        var track: AudioTrack? = null
        var diagnostics = startupDiagnostics

        try {
            recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes * RECORD_BUFFER_BLOCKS)
            diagnostics?.recordRecorderCreated(recorder.state, recorder.recordingState, recorder.sampleRate)
            track = buildAudioTrack(encodingFormat, sampleRate, bufferSizeBytes * TRACK_BUFFER_BLOCKS)
            diagnostics?.recordTrackCreated(track.state, track.playState, track.sampleRate)
            synchronized(recorderLifecycleLock) {
                activeRecorder = recorder
                activeTrack = track
            }

            ServiceNotificationHelper.pushServiceNotification(applicationContext, arrayOf())

            // One direct buffer carries each block from AudioRecord through the native DSP (in
            // place) to AudioTrack: no Java array is pinned or copied on the way. The views share
            // its memory, for the diagnostics and the spectrum feed.
            val bytesPerSample = bufferSizeBytes / bufferSamples
            val audio = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())
            val audioShorts = audio.asShortBuffer()
            val audioFloats = audio.asFloatBuffer()
            // All zeros (allocateDirect clears it): the start-up priming block and the input
            // while the measurement generator runs.
            val silence = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())
            // Buffers the engine refused play as silence, never as captured (see RefusedBufferGuard).
            val refusedGuard = RefusedBufferGuard()
            // Why the next stream start happens, for the stream-start log (Native DSP Truth).
            var startReason = "service start"
            // The stream start below was announced and its track isn't playing yet: a read that
            // fails or comes back empty before the first block doesn't announce it again.
            var streamStartAnnounced = false

            while (!isProcessorDisposing && !isServiceDisposing) {
                if (diagnostics?.isFinished == true) diagnostics = null
                if(recreateRecorderRequested) {
                    // Stop and release under recorderLifecycleLock so a concurrent
                    // stopRecording() call on another thread can't call stop() on
                    // this AudioRecord while it's being release()'d here (concurrent
                    // stop+release is UB, same hazard as the final-stop path below).
                    synchronized(recorderLifecycleLock) {
                        if (isProcessorDisposing || isServiceDisposing) break
                        recreateRecorderRequested = false
                        recreationInProgress = true
                        Timber.i("Recreating audio pipeline on existing worker: %s", recreationReason)
                        pipelineRecreations++
                        lastRecreationReason = recreationReason
                        lastRecreationPackages = recreationPackages
                        lastRecreationAt = SystemClock.elapsedRealtime()
                        recreationPackages = emptySet()
                        startReason = "rebuild: $recreationReason"
                        streamStartAnnounced = false
                        safeStop(recorder)
                        safeStop(track)
                        track?.flush()
                        retireTrackUnderruns(track)
                        safeRelease(recorder)
                        safeRelease(track)
                        activeRecorder = null
                        activeTrack = null
                        recorder = null
                        track = null
                        expectingReadInterruption = false
                    }

                    if (mediaProjection == null || isProcessorDisposing || isServiceDisposing) {
                        diagnostics?.finishIfDue(force = true)
                        Timber.e("Media projection handle is null, stopping recorder worker")
                        break
                    }

                    diagnostics = beginStartupDiagnostics(
                        "recreate: $recreationReason",
                        sampleRate,
                        encoding,
                        bufferSizeBytes,
                        bufferSamples,
                    )
                    recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes * RECORD_BUFFER_BLOCKS)
                    diagnostics.recordRecorderCreated(recorder.state, recorder.recordingState, recorder.sampleRate)
                    track = buildAudioTrack(encodingFormat, sampleRate, bufferSizeBytes * TRACK_BUFFER_BLOCKS)
                    diagnostics.recordTrackCreated(track.state, track.playState, track.sampleRate)
                    synchronized(recorderLifecycleLock) {
                        activeRecorder = recorder
                        activeTrack = track
                        recreationInProgress = false
                        // Only this worker resets its telemetry; old buffers cannot certify a
                        // replacement pipeline as healthy. A request arriving during build is
                        // retained for the next iteration.
                        lastSuccessfulRead = -1
                        lastSuccessfulProcess = -1
                        lastSuccessfulWrite = -1
                        consecutiveReadFailures = 0
                        consecutiveWriteFailures = 0
                        pipelineStartedAt = SystemClock.elapsedRealtime()
                    }
                    Timber.i("Audio pipeline recreated; awaiting successful flow")
                    continue
                }

                val currentRecorder = recorder ?: break
                val currentTrack = track ?: break

                if(isProcessorIdle && suspendOnIdle && !measGenActive &&
                    idleSinceMillis != 0L && SystemClock.elapsedRealtime() - idleSinceMillis >= IDLE_SUSPEND_DEBOUNCE_MS) {
                    diagnostics?.markExpectedIdle()
                    // Locked for the same reason stopRecording() and
                    // unblockRecorderForMeasurementGenerator() lock their own stop() calls: so
                    // this can never race either of those stopping/releasing the same
                    // AudioRecord/AudioTrack concurrently from another thread.
                    synchronized(recorderLifecycleLock) {
                        recorderSuspended = true
                        startReason = "resume after idle"
                        safeStop(currentRecorder)
                        safeStop(currentTrack)
                    }
                    currentTrack.flush()
                    try {
                        Thread.sleep(50)
                    }
                    catch(e: InterruptedException) {
                        if(isProcessorDisposing)
                            break
                    }
                    continue
                }

                var primeTrack = false
                synchronized(recorderLifecycleLock) {
                    if (isProcessorDisposing || isServiceDisposing) break
                    if (recreateRecorderRequested) continue
                    if (recorderSuspended) {
                        recorderSuspended = false
                        flowExpectedSince = SystemClock.elapsedRealtime()
                    }
                    if(currentRecorder.recordingState == AudioRecord.RECORDSTATE_STOPPED)
                        currentRecorder.startRecording()
                    diagnostics?.recordRecorderStarted(currentRecorder.recordingState)
                    // Not played yet: the track starts once the first block is ready (see below).
                    primeTrack = currentTrack.playState != AudioTrack.PLAYSTATE_PLAYING
                }
                if (primeTrack && !streamStartAnnounced) {
                    streamStartAnnounced = true
                    // The track just (re)started: a new stream. Start the DSP chain from silence
                    // rather than whatever the last stream left in its filters, delays, limiters
                    // and convolver, fading the output in over 50 ms -- except while measuring
                    // (measurement neutral or the generator on), so a sweep plays untouched.
                    engine.notifyStreamStart()
                    StreamStartLog.begin(
                        startReason, sampleRate, bufferSamples, encoding == AudioEncoding.PcmFloat,
                        SystemClock.elapsedRealtime(),
                    )
                    startReason = "track restart"
                }

                // The measurement generator fully replaces whatever's captured (see
                // NativeBmwDspProcessor::applyMeasurementGenerator(), called before anything else
                // in the native process() path), so it doesn't need real captured audio -- and
                // when no other app is actively playing, which is the normal case for a
                // deliberate measurement run, it never gets any: AudioPlaybackCaptureConfiguration
                // taps another app's live mixer output, so with none playing there's no mix
                // stream to tap, and recorder.read() below would just block forever, silently
                // starving the generator of any chance to run at all. Feed zero-filled input
                // instead; writeFully()'s blocking AudioTrack.write() further down still provides
                // real-time pacing since the output device drains at its own clock regardless.
                val generatedInput = measGenActive
                val readCount = if (generatedInput) {
                    audio.clear()
                    silence.clear()
                    audio.put(silence)
                    audio.clear()
                    bufferSamples
                } else {
                    // Bytes from AudioRecord (written at position 0, which read() leaves as it
                    // is); a negative value is an error code, passed through.
                    audio.clear()
                    Trace.beginSection("SiphonDSP read")
                    val bytes = try {
                        currentRecorder.read(audio, bufferSizeBytes, AudioRecord.READ_BLOCKING)
                    } finally {
                        Trace.endSection()
                    }
                    if (bytes > 0) bytes / bytesPerSample else bytes
                }

                diagnostics?.recordRead(readCount, generatedInput)
                if(readCount < 0) {
                    if(isProcessorDisposing)
                        break
                    // Only a deliberate stop is exempt from failure accounting.
                    if(expectingReadInterruption) {
                        expectingReadInterruption = false
                        continue
                    }
                    consecutiveReadFailures = (consecutiveReadFailures + 1)
                        .coerceAtMost(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES)
                    if (consecutiveReadFailures == 1)
                        Timber.w("AudioRecord.read failed with error %s", readCount)
                    Thread.sleep(AudioPipelineHealth.IO_RETRY_DELAY_MS)
                    continue
                }
                if(readCount == 0) {
                    Thread.sleep(AudioPipelineHealth.IO_RETRY_DELAY_MS)
                    continue
                }

                val processCount = readCount - (readCount % CHANNEL_COUNT)
                if(processCount <= 0)
                    continue

                if (!generatedInput) {
                    lastSuccessfulRead = SystemClock.elapsedRealtime()
                    consecutiveReadFailures = 0
                    audioStats.recordRead(readCount, bufferSamples)
                }
                if (recreateRecorderRequested || isProcessorDisposing || isServiceDisposing) continue

                val nativeReady = engine.isNativeHandleReady()
                diagnostics?.recordDspStart(nativeReady, !engine.enabled || !nativeReady)

                val spectrum = SpectrumEngine.isActive
                if (encoding == AudioEncoding.PcmShort) {
                    diagnostics?.recordShortInput(audioShorts, processCount)
                    if (spectrum) SpectrumEngine.captureDry(audioShorts, processCount)
                } else {
                    diagnostics?.recordFloatInput(audioFloats, processCount)
                    if (spectrum) SpectrumEngine.captureDry(audioFloats, processCount)
                }
                // Only for the first buffers after a stream start (see StreamStartLog).
                val logStart = StreamStartLog.recording
                val inPeakDb = if (!logStart) 0f
                    else if (encoding == AudioEncoding.PcmShort) StreamStartLog.peakDb(audioShorts, processCount)
                    else StreamStartLog.peakDb(audioFloats, processCount)
                // A deliberate bypass passes the buffer through as captured; anything else the
                // engine refuses (no handle, native rejection) is silenced below.
                val bypass = !engine.enabled
                val processStart = System.nanoTime()
                val processed = try {
                    // In place; a refused or bypassed buffer is left as it was read. Coming back from
                    // refused buffers it is a new stream: the engine clears its state and fades in
                    // (natively skipped while measuring) instead of stepping in at full level. The
                    // notify rides on the same handle hold as the process (see processDirect).
                    engine.processDirect(audio, processCount, encoding, startStream = refusedGuard.restartPending)
                } catch (e: Throwable) {
                    diagnostics?.recordDspFailure(e)
                    throw e
                }
                val processNanos = System.nanoTime() - processStart
                tuning.reportWork(processNanos)
                if (processed || bypass) {
                    audioStats.recordProcess(processNanos, processCount / CHANNEL_COUNT, sampleRate)
                    lastSuccessfulProcess = SystemClock.elapsedRealtime()
                    diagnostics?.recordDspSuccess(processCount)
                    if (processed) {
                        val run = refusedGuard.onProcessed()
                        if (run > 0) Timber.i("DSP processing resumed after %d refused buffer(s)", run)
                    }
                } else {
                    // Master volume, headroom and the limiter are all in the engine and the car's
                    // volume is fixed at max: the raw capture would play at full scale.
                    val firstOfRun = refusedGuard.onRefused(audio, silence, processCount * bytesPerSample)
                    StreamStartLog.recordRefused()
                    diagnostics?.recordDspRefused()
                    if (firstOfRun) {
                        val reason = if (engine.isNativeHandleReady()) RefusedBufferGuard.Reason.REJECTED
                            else RefusedBufferGuard.Reason.NO_HANDLE
                        Timber.w("DSP refused a buffer (%s); playing silence until it processes again", reason.label)
                    }
                }
                if (logStart) {
                    val outPeakDb = if (encoding == AudioEncoding.PcmShort) StreamStartLog.peakDb(audioShorts, processCount)
                        else StreamStartLog.peakDb(audioFloats, processCount)
                    StreamStartLog.record(SystemClock.elapsedRealtime(), processCount, inPeakDb, outPeakDb, processed, generatedInput)
                }
                if (StreamStartLog.wantsEngine) {
                    val peq = engine.appliedPeqState
                    StreamStartLog.recordEngine(engine.engineStatus(), peq.enabled, peq.preampDb)
                }
                if (encoding == AudioEncoding.PcmShort) {
                    diagnostics?.recordShortOutput(audioShorts, processCount)
                    if (spectrum) SpectrumEngine.publishWet(audioShorts, sampleRate)
                } else {
                    diagnostics?.recordFloatOutput(audioFloats, processCount)
                    if (spectrum) SpectrumEngine.publishWet(audioFloats, sampleRate)
                }
                if (primeTrack) {
                    startPrimedTrack(currentTrack, silence, bufferSizeBytes, bytesPerSample, diagnostics)
                    streamStartAnnounced = false
                }
                writeFully(currentTrack, audio, processCount * bytesPerSample, bytesPerSample, diagnostics)
            }
        }
        catch (e: IOException) {
            diagnostics?.finishIfDue(force = true)
            if(!isProcessorDisposing) {
                Timber.e(e, "Audio worker I/O failure")
                stopServiceSafely("audio worker I/O failure (${e.message})")
            }
        }
        catch (e: Exception) {
            diagnostics?.finishIfDue(force = true)
            if(!isProcessorDisposing) {
                Timber.e(e, "Exception in recorder worker")
                stopServiceSafely("audio worker exception (${e.message})")
            }
        }
        finally {
            tuning.close()
            diagnostics?.finishIfDue(force = true)
            healthHandler.removeCallbacks(startupDiagnosticsFinisher)
            // Null the shared references under the lock before releasing so an
            // overlapping stopRecording() call on another thread either sees null
            // (and no-ops) or has already finished its stop() call before we
            // release() below — the two can never run concurrently on the same object.
            synchronized(recorderLifecycleLock) {
                activeRecorder = null
                activeTrack = null
                recreationInProgress = false
            }
            safeStop(recorder)
            safeStop(track)
            retireTrackUnderruns(track)
            safeRelease(recorder)
            safeRelease(track)

            val closeEngine = synchronized(recorderLifecycleLock) {
                if(recorderThread === Thread.currentThread())
                    recorderThread = null
                closeEngineOnWorkerExit
            }
            if (closeEngine) engine.close()
        }
    }

    /**
     * Writes [lengthBytes] of [buffer] from position 0, blocking until the track took all of it
     * (or the pipeline is being stopped or recreated). AudioTrack advances the position as it
     * goes; it's left cleared for the next block.
     */
    /**
     * Starts a (re)started track with a block in hand. The loop writes one block per block read, so
     * the track only ever holds what it's given: a larger buffer alone stays near empty. Here a block
     * of silence goes in, then play(), and the caller writes the first processed block straight
     * after: two blocks queued, so one is always slack a late process() draws on instead of
     * underrunning (see TRACK_BUFFER_BLOCKS).
     *
     * This waits for the first captured block. Playing (and priming) as soon as the stream started
     * let the silence run out while the first read was still filling -- a block of capture plus the
     * capture's own start-up delay plus the first process() -- so every start began with an
     * underrun, and the slack it was meant to give was gone from then on. The silence goes in
     * before play() so the track never starts empty; one block fits even a stopped track, so the
     * write doesn't block.
     */
    private fun startPrimedTrack(
        track: AudioTrack,
        silence: ByteBuffer,
        blockBytes: Int,
        bytesPerSample: Int,
        diagnostics: StartupAudioDiagnostics?,
    ) {
        writeFully(track, silence, blockBytes, bytesPerSample, diagnostics)
        synchronized(recorderLifecycleLock) {
            if (isProcessorDisposing || isServiceDisposing || recreateRecorderRequested) return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
            diagnostics?.recordTrackStarted(track.playState)
        }
    }

    private fun writeFully(
        track: AudioTrack,
        buffer: ByteBuffer,
        lengthBytes: Int,
        bytesPerSample: Int,
        diagnostics: StartupAudioDiagnostics?,
    ) {
        buffer.clear()
        buffer.limit(lengthBytes)
        Trace.beginSection("SiphonDSP write")
        try {
            while(buffer.hasRemaining() && !isProcessorDisposing && !isServiceDisposing && !recreateRecorderRequested) {
                val written = track.write(buffer, buffer.remaining(), AudioTrack.WRITE_BLOCKING)
                val writtenSamples = if (written > 0) written / bytesPerSample else written
                diagnostics?.recordWrite(writtenSamples)
                recordWriteResult(written)
            }
        } finally {
            Trace.endSection()
            buffer.clear()
        }
    }

    private fun recordWriteResult(written: Int): Boolean {
        if (written > 0) {
            lastSuccessfulWrite = SystemClock.elapsedRealtime()
            consecutiveWriteFailures = 0
            return true
        }
        if (isProcessorDisposing || isServiceDisposing || recreateRecorderRequested) return false
        consecutiveWriteFailures = (consecutiveWriteFailures + 1)
            .coerceAtMost(AudioPipelineHealth.MAX_CONSECUTIVE_FAILURES)
        if (consecutiveWriteFailures == 1)
            Timber.w("AudioTrack.write made no progress: %s", written)
        Thread.sleep(AudioPipelineHealth.IO_RETRY_DELAY_MS)
        return false
    }

    fun stopRecording() {
        val worker: Thread?
        synchronized(recorderLifecycleLock) {
            healthHandler.removeCallbacks(healthWatchdog)
            isProcessorDisposing = true
            checkPipelineHealthLocked()
            worker = recorderThread
            if(worker == null)
                return

            // Only stop() here to unblock the worker's blocking read()/write() calls; release() is
            // deliberately left to the worker's own finally block so the objects are never released
            // while that thread may still be using them (concurrent release+read/write is UB).
            // Done under the same lock the recreate-recorder path uses to release(), so this
            // stop() can never race that release() on the same AudioRecord.
            safeStop(activeRecorder)
            safeStop(activeTrack)
        }
        worker.interrupt()

        if(worker !== Thread.currentThread()) {
            val deadline = System.currentTimeMillis() + STOP_JOIN_TIMEOUT_MS
            while(worker.isAlive && System.currentTimeMillis() < deadline) {
                try {
                    worker.join(250)
                }
                catch(e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if(worker.isAlive)
                Timber.e("stopRecording: recorder worker did not terminate within ${STOP_JOIN_TIMEOUT_MS}ms")
        }

        synchronized(recorderLifecycleLock) {
            if(recorderThread === worker && !worker.isAlive)
                recorderThread = null
        }
    }

    fun restartRecording() {
        // Session callbacks may originate off-main. Serialize stop/join/start with service
        // commands and destruction; never start a second worker from the old worker itself.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            healthHandler.post { restartRecording() }
            return
        }
        if(isServiceDisposing) {
            Timber.e("restartRecording: service already disposing")
            return
        }

        stopRecording()
        if(recorderThread?.isAlive == true) {
            Timber.e("restartRecording: previous recorder worker did not terminate")
            stopServiceSafely("previous recorder worker did not terminate")
            return
        }

        synchronized(recorderLifecycleLock) {
            if (isServiceDisposing) return
            isProcessorDisposing = false
            recreateRecorderRequested = false
            startRecording()
        }
    }

    private fun buildAudioTrack(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioTrack {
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

        return AudioTrack.Builder()
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(attributesBuilder.build())
            .setBufferSizeInBytes(bufferSizeBytes)
            .build()
            .also {
                check(it.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack failed to initialize" }
                check(it.sampleRate == sampleRate) {
                    "AudioTrack sample rate ${it.sampleRate} does not match requested $sampleRate"
                }
            }
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        if (!hasRecordPermission())
            throw SecurityException("RECORD_AUDIO not granted")

        val projection = mediaProjection ?: throw IllegalStateException("Media projection is unavailable")
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

        if (!excludeRestrictedSessions) sessionManager.pollOnce(false)
        val exclusions = computeExclusions()
        // Published the moment it's read: a re-check finding null means this read hasn't happened
        // yet and will see the change itself, so nothing can fall between the two.
        builtExclusions = exclusions
        val excluded = exclusions.all.toList()

        excluded.forEach { configBuilder.excludeUid(it) }
        sessionManager.sessionDatabase.setExcludedUids(excluded.toTypedArray())
        sessionManager.pollOnce(false)

        Timber.d("buildAudioRecord: Excluded UIDs: ${excluded.joinToString("; ")}")

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeBytes)
            .setAudioPlaybackCaptureConfig(configBuilder.build())
            .build()
            .also {
                check(it.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord failed to initialize" }
                check(it.sampleRate == sampleRate) {
                    "AudioRecord sample rate ${it.sampleRate} does not match requested $sampleRate"
                }
            }
    }

    private fun safeStop(recorder: AudioRecord?) {
        if(recorder == null)
            return
        try {
            if(recorder.state == AudioRecord.STATE_INITIALIZED &&
                recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                recorder.stop()
        }
        catch(_: IllegalStateException) {
        }
    }

    private fun safeStop(track: AudioTrack?) {
        if(track == null)
            return
        try {
            if(track.state == AudioTrack.STATE_INITIALIZED &&
                track.playState != AudioTrack.PLAYSTATE_STOPPED)
                track.stop()
        }
        catch(_: IllegalStateException) {
        }
    }

    private fun safeRelease(recorder: AudioRecord?) {
        try {
            recorder?.release()
        }
        catch(_: Exception) {
        }
    }

    // Counts the track's last underruns before it's released (see AudioThreadStats.retireTrack).
    private fun retireTrackUnderruns(track: AudioTrack?) {
        val underruns = try { track?.underrunCount } catch (_: Exception) { null } ?: return
        audioStats.retireTrack(underruns)
    }

    private fun safeRelease(track: AudioTrack?) {
        try {
            track?.release()
        }
        catch(_: Exception) {
        }
    }

    private fun alignUp(value: Int, alignment: Int): Int {
        if(alignment <= 1)
            return value
        return ((value + alignment - 1) / alignment) * alignment
    }

    private fun determineSamplingRate(): Int {
        val sampleRateStr = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        val sampleRate = sampleRateStr?.toIntOrNull()?.takeUnless { it == 0 } ?: 48000
        Timber.i("Real HAL sampling rate is $sampleRate")
        return sampleRate
    }

    private fun determineBufferSize(): Int {
        val framesPerBuffer = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return framesPerBuffer?.toIntOrNull()?.takeUnless { it == 0 } ?: 256
    }

    companion object {
        @Volatile private var activeInstance: RootlessAudioProcessorService? = null
        private const val CHANNEL_COUNT = 2

        // The loop reads, processes and writes one block (bufferSizeBytes) at a time. With the
        // recorder and track holding exactly one block each there was no slack at all: a slow
        // process() (on the head unit 28 ms average, but peaks past 60 ms of an 80 ms block) let the
        // track run dry (dropouts) and the recorder overflow (skips), with nothing ever over budget.
        // The recorder holds extra blocks at no latency cost (it only fills while the loop is late);
        // the track's second block is the slack, filled with silence when the track starts, at
        // one block of added latency.
        private const val RECORD_BUFFER_BLOCKS = 3
        private const val TRACK_BUFFER_BLOCKS = 2
        private const val STOP_JOIN_TIMEOUT_MS = 2000L
        private const val IDLE_SUSPEND_DEBOUNCE_MS = 400L
        // A burst of app-session churn is re-checked once, 2 s after it goes quiet (10 s at most).
        private const val EXCLUSION_RECHECK_DEBOUNCE_MS = 2_000L
        private const val EXCLUSION_RECHECK_MAX_WAIT_MS = 10_000L
        const val SESSION_LOSS_MAX_RETRIES = 1

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP"
        const val EXTRA_MEDIA_PROJECTION_DATA = "mediaProjectionData"
        const val EXTRA_APP_UID = "uid"
        const val EXTRA_APP_COMPAT_INTERNAL_CALL = "appCompatInternalCall"

        fun applyNativeBmwPeq(state: BmwPeqState): Boolean {
            val service = activeInstance ?: return false
            return service.engine.configureNativeBmwPeq(state)
        }

        /** [applyNativeBmwPeq] without saving it: a −/+ hold's live steps (saved once on release). */
        fun previewNativeBmwPeq(state: BmwPeqState): Boolean {
            val service = activeInstance ?: return false
            return service.engine.configureNativeBmwPeq(state, persistOnSuccess = false, source = "editor-preview")
        }

        fun nativeBmwPeqSampleRate(): Float? = activeInstance?.engine?.sampleRate

        /** The automatic headroom the engine is running, or null in manual mode / with no service. */
        fun appliedAutoHeadroomDb(): Float? = activeInstance?.appliedAutoHeadroomDb

        fun nativeBmwPeqHandleReady(): Boolean? = activeInstance?.engine?.isNativeHandleReady()

        fun nativeConfigRevisionStatus(): NativeConfigRevisionStatus? =
            activeInstance?.engine?.nativeConfigRevisionStatus()

        fun nativeTruthSnapshot(): NativeDspTruthSnapshot? =
            activeInstance?.engine?.nativeTruthSnapshot()

        /** Per-stage timing on the running engine (see [app.siphondsp.model.debug.StageProfile]). */
        fun setStageProfiling(on: Boolean) {
            activeInstance?.engine?.setStageProfiling(on)
        }

        fun stageProfile(): DoubleArray? = activeInstance?.engine?.stageProfile()

        /** What the running engine reports it is running; null with no service or engine. */
        fun engineStatus(): app.siphondsp.model.debug.EngineStatus? = activeInstance?.engine?.engineStatus()

        /** True while an edit waits for audio to flow before the engine installs it. */
        fun engineConfigPending(): Boolean = activeInstance?.engine?.engineConfigPending() ?: false

        /** The measurement self-test on the running engine; null with no service. Blocking: off main. */
        fun runSelfTest(): app.siphondsp.model.debug.SelfTestReport? = activeInstance?.engine?.runSelfTest()

        /** The level-matched A/B bypass on the running engine (see [NativeDsp.setCompareBypass]);
         *  nothing with no service. Its state is read back from [NativeDsp.METER_COMPARE]. */
        fun setCompareBypass(on: Boolean) {
            activeInstance?.engine?.setCompareBypass(on)
        }

        /** Fills [out] from one native meter (see [NativeDsp.readNativeBmwMeter]); false
         *  while no service or engine is running. */
        fun readNativeBmwMeter(kind: Int, out: FloatArray): Boolean =
            activeInstance?.engine?.readNativeBmwMeter(kind, out) ?: false

        fun nativeBmwMasterLimiterMeter(): FloatArray? =
            activeInstance?.engine?.nativeBmwMasterLimiterMeter()

        fun nativeBmwVirtualMeter(): FloatArray? =
            activeInstance?.engine?.nativeBmwVirtualMeter()

        fun startNativeBmwCapture(): Boolean {
            val service = activeInstance ?: return false
            service.engine.startNativeBmwCapture()
            return true
        }

        fun stopNativeBmwCapture() {
            activeInstance?.engine?.stopNativeBmwCapture()
        }

        fun nativeBmwCaptureFrameCount(): Long? = activeInstance?.engine?.nativeBmwCaptureFrameCount()

        /**
         * Reloads the convolver from [ConvolverIrStore] (after an import or a clear) on the running
         * engine. Blocking: call off the main thread. Null on success or with no service running
         * (the next start loads it); otherwise why the engine rejected it.
         */
        fun reloadConvolverIr(band: Int = -1): String? = activeInstance?.reloadConvolverSlot(band)

        /** Applies first, then persists. Offline selection is saved by the screen after validation. */
        fun setConvolverMode(mode: Int): String? = activeInstance?.applyConvolverMode(mode)
        fun reloadBandConvolverSet(): String? = activeInstance?.reloadBandConvolverSet()
        fun convolverMode(): Int? = activeInstance?.engine?.convolverMode()
        /** The mode the audio runs: stereo while per-band is selected but the crossovers are bypassed. */
        fun activeConvolverMode(): Int? = activeInstance?.engine?.activeConvolverMode()
        fun convolverLoadError(): String? = activeInstance?.convolverLoadError

        /** What the running engine's convolver holds, or null with no service. */
        fun convolverStatus(band: Int = -1): ConvolverStatus? = activeInstance?.engine?.let {
            if (band == -1) it.convolverStatus() else it.bandConvolverStatus(band)
        }

        /** The running engine's convolver generation, or null with no service. */
        fun convolverGeneration(): Long? = activeInstance?.engine?.convolverGeneration()

        /** The running IR's response on [frequencies], or null. Blocking: off the main thread. */
        fun convolverResponse(frequencies: DoubleArray, band: Int = -1): app.siphondsp.dsp.ConvolverResponse? =
            activeInstance?.engine?.convolverResponse(frequencies, band)

        /**
         * Live rootless-pipeline runtime state for the native-truth debug screen. Every field is
         * read directly off the running service/AudioRecord/AudioTrack -- recorder/track "active"
         * queries the actual object's recordingState/playState, not a cached "started" flag -- so
         * this can't drift from what the audio loop is really doing the way a mirrored boolean
         * could. Null when the service isn't currently running.
         */
        fun pipelineRuntimeSnapshot(): RootlessPipelineRuntimeSnapshot? {
            val service = activeInstance ?: return null
            // Recorder recreation and stopRecording() both stop()/release() activeRecorder/
            // activeTrack under recorderLifecycleLock (see requestRecreationLocked()/
            // stopRecording()'s own comments on why). Without that same lock here, the objects
            // read below could be released between this function copying the references and its
            // state/recordingState/playState getters running on them -- querying a retired
            // AudioRecord/AudioTrack from a since-superseded pipeline generation, the same hazard
            // checkPipelineHealthLocked() takes this lock to avoid.
            val snapshot = synchronized(service.recorderLifecycleLock) {
                val recorder = service.activeRecorder
                val track = service.activeTrack
                RootlessPipelineRuntimeSnapshot(
                    recorderStateInitialized = recorder?.state == AudioRecord.STATE_INITIALIZED,
                    recorderRecording = recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING,
                    trackStateInitialized = track?.state == AudioTrack.STATE_INITIALIZED,
                    trackPlaying = track?.playState == AudioTrack.PLAYSTATE_PLAYING,
                    recreateRequested = service.recreateRecorderRequested,
                    recreationInProgress = service.recreationInProgress,
                    measurementGeneratorActive = service.measGenActive,
                    processorDisposing = service.isProcessorDisposing,
                    serviceDisposing = service.isServiceDisposing,
                    pipelineHealthState = service.lastHealth?.state?.name,
                    pipelineHealthReason = service.lastHealth?.reason,
                    underrunCount = try { track?.underrunCount ?: 0 } catch (_: Exception) { 0 },
                    recoveriesThisSession = service.totalRecoveries,
                    pipelineRecreations = service.pipelineRecreations,
                    lastRecreationReason = service.lastRecreationReason,
                    lastRecreationPackages = service.lastRecreationPackages.toList(),
                    lastRecreationAgeMs = service.lastRecreationAt.let {
                        if (it < 0) -1L else SystemClock.elapsedRealtime() - it
                    },
                    exclusionRechecksSkipped = service.exclusionRechecksSkipped,
                    lastFlowAgeMs = service.lastSuccessfulWrite.let {
                        if (it < 0) -1L else SystemClock.elapsedRealtime() - it
                    },
                    pcmFloat = service.activePcmFloat,
                    bufferSamples = service.activeBufferSamples,
                    playbackSessions = service.sessionDatabaseOrNull()?.sessionList?.size ?: 0,
                    excludedApps = service.blockedApps?.map { it.packageName }.orEmpty(),
                    autoExcludedApps = service.autoExcludedPackages(),
                    excludedPlaying = service.sessionDatabaseOrNull()?.excludedPlayingPackages.orEmpty(),
                )
            }
            // Outside the lifecycle lock: the native counters are read under the engine's meter
            // lock, which is never taken inside it anywhere else.
            return snapshot.copy(realtime = service.realtimeDiagnostics())
        }

        /**
         * Rebuilds the recorder/track pair on the running service (the same recreation the
         * watchdog performs when audio stalls). False when the engine isn't running -- in that
         * case it has to be started again, which needs a fresh capture permission.
         */
        fun requestPipelineRestart(): Boolean {
            val service = activeInstance ?: return false
            AudioHealthLog.record(service, "MANUAL RESTART requested from the status badge")
            synchronized(service.recorderLifecycleLock) {
                service.requestRecreationLocked("manual restart from status badge", unblock = true)
            }
            return true
        }

        fun exportNativeBmwCaptureWav(rawInPath: String, outPath: String): FloatArray? =
            activeInstance?.engine?.exportNativeBmwCaptureWav(rawInPath, outPath)

        fun start(context: Context, data: Intent?) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, data))
            }
            catch(ex: Exception) {
                Timber.e(ex, "Failed to start the audio processor service")
            }
        }

        fun stop(context: Context) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStopIntent(context))
            }
            catch(ex: Exception) {
                Timber.e(ex, "Failed to stop the audio processor service")
            }
        }
    }
}

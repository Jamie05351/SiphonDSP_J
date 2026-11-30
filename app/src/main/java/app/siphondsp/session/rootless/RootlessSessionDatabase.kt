package app.siphondsp.session.rootless

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.siphondsp.model.AudioSessionDumpEntry
import app.siphondsp.model.IEffectSession
import app.siphondsp.model.rootless.MutedEffectSession
import app.siphondsp.session.dump.data.ISessionInfoDump
import app.siphondsp.session.shared.BaseSessionDatabase
import app.siphondsp.session.rootless.SessionMuteLog.Kind
import app.siphondsp.session.rootless.SessionMuteLog.Trigger
import app.siphondsp.utils.MutedAudioEffectFactory
import timber.log.Timber

class RootlessSessionDatabase(
    context: Context,
    private val factory: MutedAudioEffectFactory = MutedAudioEffectFactory(),
) : BaseSessionDatabase(context) {
    private var sessionLossListener: OnSessionLossListener? = null
    private var appProblemListener: OnAppProblemListener? = null

    // Mutes kept for sessions that went quiet, by session id, oldest first. The app's own audio
    // only stays silent while its session has a mute on it: one made only after it starts
    // playing again lets its first audio out unprocessed, at the head unit's full volume. Kept
    // here, apart from sessionList, so a quiet session still reads as idle everywhere else. A
    // mute on a session with nothing playing does nothing. Released when the id comes back for
    // anything that wouldn't be processed, when the app is excluded, past MAX_HELD_MUTES, and
    // whenever the sessions are cleared (a dump-method change, or the service stopping). Main thread, plus the audio worker via setExcludedUids().
    //
    // Mutes armed ahead of any dump (see arm()) wait here too: to everything else they are a
    // held mute, so the dump that finds the session playing takes it as KEPT.
    private val heldMutes = LinkedHashMap<Int, Held>()
    private val heldLock = Any()
    private val confirmationHandler = Handler(Looper.getMainLooper())

    /** A mute waiting on a session that isn't (known to be) playing, and when it was attached. */
    private class Held(val session: MutedEffectSession, val attachedAtMs: Long, val trigger: Trigger) {
        var confirmationTimeout: Runnable? = null
    }

    // Successful arms only: a failed creation must remain immediately retryable. Under heldLock.
    private val lastSuccessfulArmMs = HashMap<Int, Long>()

    private fun heldCount() = synchronized(heldLock) { heldMutes.size }

    private fun log(
        sid: Int, packageName: String, kind: Kind, detail: String = "",
        trigger: Trigger? = null, attachedAtMs: Long? = null,
    ) = SessionMuteLog.record(SystemClock.elapsedRealtime(), sid, packageName, kind, heldCount(), detail, trigger, attachedAtMs)

    /**
     * Attach a mute to session [sid] of [uid]/[packageName] now, ahead of any dump: called on
     * the app's session-open broadcast, or on the playback callback reporting a player start.
     * Requires current attributes for this exact session and an explicitly allowed capture
     * policy. An id/package broadcast or a historical session alone is insufficient. Main thread.
     */
    fun arm(
        sid: Int, uid: Int, packageName: String, trigger: Trigger,
        attributes: AudioAttributes, policyAllowed: Boolean,
    ): Boolean {
        if (!policyAllowed || attributes.allowedCapturePolicy != AudioAttributes.ALLOW_CAPTURE_BY_ALL ||
            attributes.usage !in RECORDABLE_USAGES) return false
        if (sid <= 0 || sessionList.containsKey(sid)) return false
        if (synchronized(heldLock) { heldMutes.containsKey(sid) }) return false
        if (isExcludedOwner(uid, packageName) || captureBlocked(uid)) return false
        val now = SystemClock.elapsedRealtime()
        val last = synchronized(heldLock) { lastSuccessfulArmMs[sid] }
        if (last != null && now - last < ARM_RETRY_MS) return false

        val effect = factory.make(sid, packageName)
        if (effect == null) {
            log(sid, packageName, Kind.ARM_FAILED, "early mute creation failed · ${factory.lastMakeSummary}", trigger = trigger)
            return false
        }
        val attachedAt = SystemClock.elapsedRealtime()
        synchronized(heldLock) {
            lastSuccessfulArmMs[sid] = attachedAt
            if (lastSuccessfulArmMs.size > MAX_ARM_ATTEMPTS) {
                lastSuccessfulArmMs.entries.removeAll { attachedAt - it.value >= ARM_RETRY_MS }
            }
        }
        hold(sid, Held(MutedEffectSession(uid, packageName, effect), attachedAt, trigger))
        Timber.d("Session $sid ($packageName) armed on ${trigger.label} in ${attachedAt - now} ms")
        log(sid, packageName, Kind.ARMED, factory.lastMakeSummary, trigger = trigger, attachedAtMs = attachedAt)
        return true
    }

    /** Hold [held] for [sid], releasing whatever that pushes out. */
    private fun hold(sid: Int, held: Held) {
        val evicted = mutableListOf<Pair<Int, Held>>()
        synchronized(heldLock) {
            heldMutes.remove(sid)?.let {
                cancelConfirmationTimeout(it)
                if (it.session !== held.session) evicted += sid to it
            }
            heldMutes[sid] = held
            if (held.trigger != Trigger.HELD) {
                // Independent of dumps: an absent or failed dump must not leave an early
                // mute attached indefinitely. Identity protects a newer mute on the same id.
                val timeout = Runnable {
                    val expired = synchronized(heldLock) {
                        if (heldMutes[sid] !== held) false
                        else {
                            heldMutes.remove(sid)
                            true
                        }
                    }
                    if (expired) {
                        releaseHeld(held)
                        log(sid, held.session.packageName, Kind.RELEASED, "early mute not confirmed")
                    }
                }
                held.confirmationTimeout = timeout
                confirmationHandler.postDelayed(timeout, ARM_CONFIRMATION_TIMEOUT_MS)
            }
            while (heldMutes.size > MAX_HELD_MUTES) {
                val oldest = heldMutes.keys.first()
                evicted += oldest to heldMutes.remove(oldest)!!
            }
        }
        evicted.forEach { (id, h) -> releaseHeld(h); log(id, h.session.packageName, Kind.RELEASED, "too many held") }
    }

    private fun cancelConfirmationTimeout(held: Held) {
        held.confirmationTimeout?.let { confirmationHandler.removeCallbacks(it) }
    }

    private fun releaseHeld(held: Held) {
        cancelConfirmationTimeout(held)
        release(held.session)
    }

    override val excludedPackages = arrayOf(
        context.packageName,

        // Non-music apps known to cause issues
        "com.google.android.googlequicksearchbox",
        "com.google.android.as",
        "com.kieronquinn.app.pixelambientmusic",
        "com.draftkings.sportsbook",
        "com.samsung.gpuwatchapp",
        "com.kalkiarts.hexabloompro"
    )

    override fun shouldAcceptSessionDump(id: Int, session: AudioSessionDumpEntry): Boolean {
        if (!session.isUsageRecordable()) {
            Timber.d("Skipped session $id due to usage ($session)")
            return false
        }
        return true
    }

    /**
     * Whether [uid] is known (from the cached capture allowlist) to block capture while such apps
     * are excluded: its audio can't be recorded, so a mute would only silence it. Set by the
     * session manager; main thread.
     */
    var captureBlocked: (uid: Int) -> Boolean = { false }

    // Sessions to release with a fade rather than at once (see releaseCaptureBlocked). Main thread.
    private val fadeOnRelease = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MutedEffectSession, Boolean>())
    // Fades in progress, and their own handler, so clearing the sessions (a dump-method change,
    // or the service stopping) can cancel every pending step and release them at once.
    private val fading = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MutedEffectSession, Boolean>())
    private val fadeHandler = Handler(Looper.getMainLooper())

    override fun shouldAddSession(id: Int, uid: Int, packageName: String): Boolean {
        if (captureBlocked(uid)) {
            Timber.d("Session $id ($packageName) not muted: the app blocks capture")
            return false
        }
        return true
    }

    /**
     * The capture allowlist, checked after the mute, says some muted apps block capture: their
     * mutes go, each with a short fade so the app's own audio comes back without a click, until
     * the recorder excludes them. Rare, so a few ms of mute on such an app is harmless. Main thread.
     */
    fun releaseCaptureBlocked() {
        val blocked = sessionList.filter { (_, s) -> captureBlocked(s.uid) }
        blocked.forEach { (sid, item) ->
            val session = item as MutedEffectSession
            fadeOnRelease += session
            removeSession(sid)
            log(sid, session.packageName, Kind.RELEASED, "blocks capture (faded)")
        }
        val held = synchronized(heldLock) {
            heldMutes.filter { captureBlocked(it.value.session.uid) }.onEach { heldMutes.remove(it.key) }
        }
        held.forEach { (sid, h) ->
            // Faded too: an early (armed) mute may sit on a player that is already playing.
            cancelConfirmationTimeout(h)
            fadeOutAndRelease(h.session)
            log(sid, h.session.packageName, Kind.RELEASED, "blocks capture (faded)")
        }
    }

    override fun createSession(id: Int, uid: Int, packageName: String): MutedEffectSession? {
        val held = synchronized(heldLock) { heldMutes.remove(id) }
        var replaced = false
        if (held != null) {
            cancelConfirmationTimeout(held)
            val s = held.session
            if (s.uid == uid && s.packageName == packageName && reassertMute(s.audioMuteEffect)) {
                Timber.d("Session $id ($packageName) plays; its mute was already attached (${held.trigger.label})")
                log(id, packageName, Kind.KEPT, trigger = held.trigger, attachedAtMs = held.attachedAtMs)
                return s
            }
            release(s)
            replaced = true
        }
        val muteEffect = factory.make(id, packageName)
        if(muteEffect == null)
        {
            log(id, packageName, Kind.FAILED, factory.lastMakeSummary)
            // Something weird happened, request user to solve issue
            appProblemListener?.onAppProblemDetected(uid)
            return null
        }
        log(id, packageName, if (replaced) Kind.REPLACED else Kind.NEW, factory.lastMakeSummary, trigger = Trigger.DUMP)
        return MutedEffectSession(uid, packageName, muteEffect)
    }

    override fun onSessionRemoved(item: IEffectSession) {
        val session = item as MutedEffectSession
        if (fadeOnRelease.remove(session)) fadeOutAndRelease(session) else release(session)
    }

    /** Lift [session]'s mute over [FADE_STEPS_DB] (a few ms apart), then release it. */
    private fun fadeOutAndRelease(session: MutedEffectSession) {
        val effect = session.audioMuteEffect
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || effect !is DynamicsProcessing) {
            release(session)
            return
        }
        // Listeners off first, as in release(): nothing may re-assert the mute mid-fade.
        runCatching {
            effect.setEnableStatusListener(null)
            effect.setControlStatusListener(null)
        }
        if (!fading.add(session)) return // already fading
        // release() nulls audioMuteEffect, so a step that lands after it touches nothing.
        FADE_STEPS_DB.forEachIndexed { i, db ->
            fadeHandler.postDelayed({
                if (session.audioMuteEffect === effect) runCatching { effect.setInputGainAllChannelsTo(db) }
            }, i * FADE_STEP_MS)
        }
        fadeHandler.postDelayed({
            if (fading.remove(session)) release(session)
        }, FADE_STEPS_DB.size * FADE_STEP_MS)
    }

    override fun onSessionGone(sid: Int, item: IEffectSession) {
        val session = item as MutedEffectSession
        if (!hasControl(session.audioMuteEffect)) {
            release(session)
            log(sid, session.packageName, Kind.RELEASED, "no control")
            return
        }
        // Attached before this session's last start, so it's there before the next one.
        hold(sid, Held(session, attachedAtMs = 0L, trigger = Trigger.HELD))
        Timber.d("Session $sid (${session.packageName}) went quiet; keeping its mute attached")
        log(sid, session.packageName, Kind.HELD)
    }

    override fun onDumpApplied(dump: ISessionInfoDump, accepted: (Int, AudioSessionDumpEntry) -> Boolean) {
        // A held id that's back for anything that won't be processed (another app, an excluded
        // one, a usage the capture doesn't take) must not stay muted: nothing would play it.
        // Back for the same app and processed, createSession() has already taken it.
        val stale = synchronized(heldLock) {
            heldMutes.filter { (sid, held) ->
                val entry = dump.sessions[sid] ?: return@filter false
                entry.uid != held.session.uid || !accepted(sid, entry)
            }.onEach { heldMutes.remove(it.key) }
        }
        stale.forEach { (sid, h) -> releaseHeld(h); log(sid, h.session.packageName, Kind.RELEASED, "id reused, not processed") }
    }

    override fun onExcludedUidsChanged(uids: Array<Int>) {
        val excluded = synchronized(heldLock) {
            heldMutes.filter { uids.contains(it.value.session.uid) }.onEach { heldMutes.remove(it.key) }
        }
        excluded.forEach { (sid, h) -> releaseHeld(h); log(sid, h.session.packageName, Kind.RELEASED, "excluded") }
    }

    override fun onSessionsCleared() {
        fadeHandler.removeCallbacksAndMessages(null)
        fading.toList().also { fading.clear() }.forEach(::release)
        fadeOnRelease.clear()
        val all = synchronized(heldLock) {
            lastSuccessfulArmMs.clear()
            heldMutes.values.toList().also { heldMutes.clear() }
        }
        all.forEach(::releaseHeld)
    }

    private fun release(session: MutedEffectSession) {
        try {
            session.audioMuteEffect?.let { effect ->
                // Listeners off first: disabling fires the factory's enable-status listener, which
                // would try to re-enable a mute on its way out and, failing, report a session loss
                // -- for an id that may already be playing again under a new mute.
                effect.setEnableStatusListener(null)
                effect.setControlStatusListener(null)
                effect.enabled = false
                effect.release()
            }
        }
        catch (ex: Exception) {
            Timber.e("release: effect already destroyed")
            Timber.d(ex)
        }
        session.audioMuteEffect = null
    }

    private fun hasControl(effect: AudioEffect?): Boolean =
        try { effect != null && effect.hasControl() } catch (_: Exception) { false }

    // A held mute about to be used again: still ours, still enabled, still at full cut.
    private fun reassertMute(effect: AudioEffect?): Boolean {
        if (!hasControl(effect)) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && effect is DynamicsProcessing)
                effect.setInputGainAllChannelsTo(-200f)
            effect!!.enabled = true
            true
        } catch (ex: Exception) {
            Timber.w(ex, "reassertMute: held mute unusable")
            false
        }
    }

    init {
        factory.sessionLossListener = { sid, packageName ->
            val held = synchronized(heldLock) {
                heldMutes[sid]?.takeIf { !sessionList.containsKey(sid) }?.also { heldMutes.remove(sid) }
            }
            if (held != null) {
                // A quiet session's held mute lost control: nothing is playing through it, so
                // it's no reason to restart or stop. Let it go; the next player start arms the
                // id again if its current metadata is eligible, or a dump makes a new mute.
                releaseHeld(held)
                log(sid, packageName, Kind.RELEASED, "lost control")
            } else {
                sendFxCloseBroadcast(packageName, sid)
                sessionLossListener?.onSessionLost(sid)
            }
        }
    }

    private fun sendFxCloseBroadcast(pkgName: String, sid: Int) {
        val intent = Intent("android.media.action.CLOSE_AUDIO_EFFECT_CONTROL_SESSION")
        intent.putExtra("android.media.extra.PACKAGE_NAME", pkgName)
        intent.putExtra("android.media.extra.AUDIO_SESSION", sid)
        intent.putExtra(EXTRA_IGNORE, 1)
        context.sendBroadcast(intent)

        Timber.d("Sent control session close request for $pkgName")
    }

    fun setOnSessionLossListener(newSessionLossListener: OnSessionLossListener) {
        sessionLossListener = newSessionLossListener
    }

    fun setOnAppProblemListener(newAppProblemListener: OnAppProblemListener) {
        appProblemListener = newAppProblemListener
    }

    interface OnSessionLossListener {
        fun onSessionLost(sid: Int)
    }

    interface OnAppProblemListener {
        fun onAppProblemDetected(uid: Int)
    }

    companion object {
        const val EXTRA_IGNORE = "siphondsp.ignore"
        // Sessions are usually reused per player, so a handful covers every app in use.
        private const val MAX_HELD_MUTES = 16
        private const val MAX_ARM_ATTEMPTS = 64
        private val RECORDABLE_USAGES = setOf(
            AudioAttributes.USAGE_UNKNOWN, AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME,
        )
        private const val ARM_RETRY_MS = 500L
        private const val ARM_CONFIRMATION_TIMEOUT_MS = 3_000L
        // ~28 ms from silence back to unity.
        private val FADE_STEPS_DB = floatArrayOf(-48f, -36f, -24f, -16f, -10f, -5f, -2f, 0f)
        private const val FADE_STEP_MS = 4L
    }
}

typealias OnRootlessSessionChangeListener = BaseSessionDatabase.OnSessionChangeListener

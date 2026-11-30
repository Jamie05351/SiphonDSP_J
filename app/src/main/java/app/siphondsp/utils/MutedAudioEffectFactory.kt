package app.siphondsp.utils

import android.media.audiofx.AudioEffect
import android.media.audiofx.AudioEffectHidden
import android.media.audiofx.DynamicsProcessing
import android.os.Build.VERSION_CODES
import androidx.annotation.RequiresApi
import dev.rikka.tools.refine.Refine
import timber.log.Timber
import java.util.*

class MutedAudioEffectFactory {
    var sessionLossListener: ((sid: Int, packageName: String) -> Unit)? = null

    /**
     * How the last [make] went, for the session mute log: which effect, and how long making it
     * took (it is part of the unmuted window). Main thread, like [make].
     */
    var lastMakeSummary = ""
        private set

    // Which DynamicsProcessing configuration the last DynamicsProcessing mute was made with.
    private var lastDpConfig = ""

    fun make(sid: Int, packageName: String): AudioEffect? {
        val start = System.nanoTime()
        var made: AudioEffect? = null
        var madeAs = "none"
        if(isDeviceCompatible()) {
            for ((name, uuid) in supportedTypeUuids) {
                if(!AudioEffectHidden.isEffectTypeAvailable(uuid))
                    continue

                try {
                    made = make(name, sid, packageName)
                    madeAs = if (name == MuteEffects.DynamicsProcessing) "DP $lastDpConfig" else name.name
                    break
                }
                catch (ex: Exception) {
                    Timber.e("Failed to attach $name effect to session $sid (pkg: $packageName; message: ${ex.message})")
                }
            }
        }
        lastMakeSummary = "effect $madeAs ${(System.nanoTime() - start) / 1_000_000} ms"
        return made
    }

    fun make(type: MuteEffects, sid: Int, packageName: String): AudioEffect? {
        val name = type.name
        Timber.d("make: Creating $name effect instance")

        val muteEffect: AudioEffect?
        try {
            muteEffect = when (type) {
                MuteEffects.DynamicsProcessing -> {
                    sdkAbove<AudioEffect?>(VERSION_CODES.P) {
                        makeDynamicsProcessingMute(sid)
                    }.below {
                        Timber.e("DynamicsProcessing unsupported below P")
                        null
                    }
                }
                MuteEffects.Volume -> {
                    with(AudioEffectHidden(
                        volumeHiddenTypeUuid,
                        AudioEffectHidden.EFFECT_TYPE_NULL,
                        Int.MAX_VALUE,
                        sid)
                    ) {
                        setParameter(VolumeParams.MUTE.ordinal, 1)
                        setParameter(VolumeParams.LEVEL.ordinal, -96)
                        Refine.unsafeCast(this)
                    }
                }
            }
        }
        catch (ex: IllegalArgumentException) {
            Timber.e("make: Effect not supported")
            Timber.i(ex)
            throw ex
        }
        catch (ex: UnsupportedOperationException) {
            Timber.e("make: Effect library not loaded")
            Timber.i(ex)
            throw ex
        }
        catch (ex: RuntimeException) {
            Timber.e("make: Runtime exception")
            Timber.i(ex)
            throw ex
        }

        muteEffect ?: return null

        muteEffect.enabled = true
        muteEffect.setEnableStatusListener { effect, enabled ->
            if (!enabled) {
                try {
                    if(SdkCheck.isPie && effect is DynamicsProcessing)
                        effect.setInputGainAllChannelsTo(-200f)
                    effect.enabled = true
                    Timber.d("$name effect re-enabled (session $sid)")
                }
                catch(ex: Exception)
                {
                    /* Triggered if another app takes full control over effect */
                    Timber.w("Failed to re-enable $name effect (session $sid)")
                    Timber.w(ex)
                    sessionLossListener?.invoke(sid, packageName)
                }
            }
        }
        muteEffect.setControlStatusListener { effect, controlGranted ->
            if(!controlGranted)
            {
                sessionLossListener?.invoke(sid, packageName)
            }
            else {
                try {
                    if(SdkCheck.isPie && effect is DynamicsProcessing)
                        effect.setInputGainAllChannelsTo(-200f)
                    effect.enabled = true
                    Timber.d("$name effect regained control (session $sid)")
                }
                catch(ex: Exception)
                {
                    Timber.w("Failed to regain control over $name effect (session $sid)")
                    Timber.w(ex)
                    sessionLossListener?.invoke(sid, packageName)
                }
            }
            Timber.d(
                "$name effect control %s",
                if (controlGranted) " returned" else "taken (session $sid)"
            )
        }

        return muteEffect
    }

    /**
     * A DynamicsProcessing that only mutes. Made with [muteOnlyConfig]: every stage off, no
     * bands, the input gain already at -200 dB. Made with no config, Android builds its default
     * one (pre-EQ, multiband compressor, post-EQ, 6 bands each, and the limiter, for every
     * channel) and sends it one parameter call per stage and band, all before the effect is
     * enabled. That is time the app's own audio plays unmuted, at full volume.
     *
     * Should a device's effect refuse that config, falls back to the default one, as before.
     */
    @RequiresApi(VERSION_CODES.P)
    private fun makeDynamicsProcessingMute(sid: Int): DynamicsProcessing {
        try {
            return DynamicsProcessing(Int.MAX_VALUE, sid, muteOnlyConfig).also { lastDpConfig = "mute-only" }
        } catch (ex: RuntimeException) {
            Timber.w(ex, "Mute-only DynamicsProcessing config refused (session $sid); using the default config")
        }
        return DynamicsProcessing(Int.MAX_VALUE, sid, null).apply {
            setInputGainAllChannelsTo(-200f)
            lastDpConfig = "default config"
        }
    }

    companion object {
        /** See [makeDynamicsProcessingMute]. Copied per channel by DynamicsProcessing. */
        @get:RequiresApi(VERSION_CODES.P)
        private val muteOnlyConfig: DynamicsProcessing.Config by lazy {
            DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, // the default config's
                2,
                false, 0, // pre-EQ
                false, 0, // multiband compressor
                false, 0, // post-EQ
                false, // limiter
            )
                .setInputGainAllChannelsTo(-200f)
                .build()
        }

        enum class MuteEffects {
            DynamicsProcessing,
            Volume
        }

        enum class VolumeParams {
            LEVEL,                 // type SLmillibel = typedef SLuint16 (set & get)
            MAXLEVEL,              // type SLmillibel = typedef SLuint16 (get)
            MUTE,                  // type SLboolean  = typedef SLuint32 (set & get)
            ENABLESTEREOPOSITION,  // type SLboolean  = typedef SLuint32 (set & get)
            STEREOPOSITION,        // type SLpermille = typedef SLuint16 (set & get)
        }

        private val volumeHiddenTypeUuid = UUID.fromString("09e8ede0-ddde-11db-b4f6-0002a5d5c51b")
        private val dynamicsProcessingTypeUuid = sdkAbove(VERSION_CODES.P) {
            AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING
        }.below {
            UUID.fromString("00000000-0000-0000-0000-000000000000")
        }

        private val supportedTypeUuids = mapOf(
            MuteEffects.DynamicsProcessing to dynamicsProcessingTypeUuid,
            MuteEffects.Volume to volumeHiddenTypeUuid,
        )

        fun isDeviceCompatible(): Boolean {
            var isCompatible = false
            supportedTypeUuids.forEach {
                if(AudioEffectHidden.isEffectTypeAvailable(it.value)) {
                    isCompatible = true
                    Timber.i("isDeviceCompatible: device supports ${it.key}")
                }
            }
            return isCompatible
        }
    }
}
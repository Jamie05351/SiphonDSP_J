package app.siphondsp.session.dump.provider

import android.content.Context
import app.siphondsp.BuildConfig
import app.siphondsp.model.AudioSessionDumpEntry
import app.siphondsp.session.dump.data.AudioPolicyServiceDump
import app.siphondsp.session.dump.data.ISessionInfoDump
import app.siphondsp.session.dump.utils.DumpUtils
import app.siphondsp.utils.extensions.ContextExtensions.getPackageNameFromUid
import app.siphondsp.utils.isRootless
import timber.log.Timber
import java.util.Locale

class AudioPolicyServiceDumpProvider : ISessionDumpProvider {

    override fun dump(context: Context): ISessionInfoDump? {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        dump ?: return null

        return process(context, dump)
    }

    private fun process(context: Context, dump: String): ISessionInfoDump {
        // API 29+
        val sessionRegex = """Session Id:\s*(\d+)\s+UID:\s*(\d+)[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""".toRegex()
        // API 33+
        val sessionRegex33 = SESSION_REGEX_33
        // General
        val captureAllowedRegex = """allowPlaybackCapture=(\S+)(?:\s*,).+packageName=(\S+)""".toRegex()

        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()

        var matches = sessionRegex.findAll(dump)
        // The API 33+ match has the port state as group 3, before content and usage.
        var stateGroups = 0
        if(matches.count() <= 0)
        {
            matches = sessionRegex33.findAll(dump)
            stateGroups = 1
        }

        matches.forEach next@ {
            try {
                val sid = it.groups[1]?.value?.toInt()
                val uid = it.groups[2]?.value?.toInt()
                // The API 33+ line also carries the port's state: a paused or stopped player's port
                // stays listed, Inactive, and must not count as playing.
                if (stateGroups > 0 && !isPortActive(it.groups[3]?.value)) {
                    Timber.v("Skipped inactive session id $sid (uid $uid)")
                    return@next
                }
                val content = it.groups[3 + stateGroups]?.value ?: "CONTENT_TYPE_UNKNOWN"
                val usage = it.groups[4 + stateGroups]?.value
                if(sid == null || uid == null || usage == null)
                {
                    Timber.e("Incomplete match at '${it.value}': uid=$uid; sid=$sid; content=$content; usage=$usage")
                    return@next
                }

                val pkg = context.getPackageNameFromUid(uid) ?: uid.toString()
                sessions[sid] = AudioSessionDumpEntry(uid, pkg, usage, content)
                Timber.v("Found session id $sid (uid $uid; usage $usage; content $content; pkg $pkg)")

            } catch (ex: NumberFormatException) {
                Timber.e("Failed to parse match")
                Timber.e(ex)
            }
        }

        // Parse capture allow log
        val captureAllowLog = hashMapOf<String, Boolean>()
        captureAllowedRegex.findAll(dump).forEach regexLoop@{ it2 ->
            val pkgName = it2.groups[2]?.value?.replace("shared:", "") ?: return@regexLoop
            val allowed = it2.groups[1]?.value?.trim()?.lowercase(Locale.ROOT) == "true"
            captureAllowLog[pkgName] = allowed
            if (!allowed && isRootless()) {
                Timber.v("Playback capture restricted by $pkgName")
            }
        }

        Timber.d("Dump processed")
        return AudioPolicyServiceDump(sessions, captureAllowLog)
    }

    override fun dumpString(context: Context): String {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        val sb = StringBuilder("=====> $TARGET_SERVICE raw dump\n")
        sb.append(dump)
        sb.append("\n\n")
        sb.append("=====> $TARGET_SERVICE processed dump\n")
        sb.append(process(context, dump ?: ""))

        return sb.toString()
    }

    companion object
    {
        const val TARGET_SERVICE = "media.audio_policy"

        // API 33+: "Session ID: 87649; uid 10473; State: Inactive", then the attributes. The state
        // is optional, for builds that leave it out.
        internal val SESSION_REGEX_33 =
            """Session ID:\s*(\d+);\s*uid \s*(\d+);(?:\s*State:\s*(\w+))?[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""".toRegex()

        /** A port is playing unless the dump says it's Inactive; no state at all keeps the old behaviour. */
        internal fun isPortActive(state: String?): Boolean = !state.equals("Inactive", ignoreCase = true)
    }
}

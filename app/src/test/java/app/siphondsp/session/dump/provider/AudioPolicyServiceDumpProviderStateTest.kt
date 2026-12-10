package app.siphondsp.session.dump.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A paused player's port stays in the policy dump, Inactive: it must not count as playing. */
class AudioPolicyServiceDumpProviderStateTest {

    // As a Samsung Android 16 dump prints them, with Spotify paused and SiphonDSP's own track playing.
    private val dump = """
      3. Port ID: 61575; Session ID: 87641; uid 10688; State: Active
         AUDIO_FORMAT_PCM_FLOAT; 48000; Channel mask: 0x3
         Attributes: { Content type: AUDIO_CONTENT_TYPE_UNKNOWN Usage: AUDIO_USAGE_UNKNOWN Source: AUDIO_SOURCE_INVALID Flags: 0x1c00 Tags:  }
         Stream: 3; Flags: 00000008; Refcount: 1; InternalMute: No
      4. Port ID: 61576; Session ID: 87649; uid 10473; State: Inactive
         AUDIO_FORMAT_PCM_FLOAT; 44100; Channel mask: 0x3
         Attributes: { Content type: AUDIO_CONTENT_TYPE_MUSIC Usage: AUDIO_USAGE_MEDIA Source: AUDIO_SOURCE_INVALID Flags: 0xa00 Tags:  }
         Stream: 3; Flags: 00000008; Refcount: 0; InternalMute: No
    """.trimIndent()

    private val matches = AudioPolicyServiceDumpProvider.SESSION_REGEX_33.findAll(dump).toList()

    @Test fun readsTheStateOfEachPort() {
        assertEquals(listOf("87641", "87649"), matches.map { it.groupValues[1] })
        assertEquals(listOf("Active", "Inactive"), matches.map { it.groupValues[3] })
    }

    @Test fun contentAndUsageFollowTheState() {
        val spotify = matches[1]
        assertEquals("AUDIO_CONTENT_TYPE_MUSIC", spotify.groupValues[4])
        assertEquals("AUDIO_USAGE_MEDIA", spotify.groupValues[5])
    }

    @Test fun onlyActivePortsCount() {
        assertTrue(AudioPolicyServiceDumpProvider.isPortActive("Active"))
        assertFalse(AudioPolicyServiceDumpProvider.isPortActive("Inactive"))
        assertEquals(listOf("87641"), matches.filter { AudioPolicyServiceDumpProvider.isPortActive(it.groups[3]?.value) }
            .map { it.groupValues[1] })
    }

    @Test fun aLineWithoutAStateStillCounts() {
        val legacy = """
          Session ID: 7; uid 1000;
             Attributes: { Content type: AUDIO_CONTENT_TYPE_MUSIC Usage: AUDIO_USAGE_MEDIA }
        """.trimIndent()
        val match = AudioPolicyServiceDumpProvider.SESSION_REGEX_33.find(legacy)!!
        assertNull(match.groups[3])
        assertTrue(AudioPolicyServiceDumpProvider.isPortActive(match.groups[3]?.value))
        assertEquals("AUDIO_USAGE_MEDIA", match.groupValues[5])
    }

    @Test fun readsEachPortsAttributeFlags() {
        assertEquals(listOf("1c00", "a00"), matches.map { it.groupValues[6] })
    }

    @Test fun aStreamThatOptsOutOfCaptureIsSeen() {
        // Spotify's AAudio player since late 2026: DEEP_BUFFER | NO_MEDIA_PROJECTION.
        val spotify = """
          1. Port ID: 63562; Session ID: 95065; uid 10475; State: Active
             AUDIO_FORMAT_PCM_FLOAT; 44100; Channel mask: 0x3
             Attributes: { Content type: AUDIO_CONTENT_TYPE_MUSIC Usage: AUDIO_USAGE_MEDIA Source: AUDIO_SOURCE_DEFAULT Flags: 0x600 Tags:  }
        """.trimIndent()
        val match = AudioPolicyServiceDumpProvider.SESSION_REGEX_33.find(spotify)!!
        assertEquals("600", match.groupValues[6])
        assertTrue(AudioPolicyServiceDumpProvider.streamBlocksCapture(match.groups[6]?.value))
    }

    @Test fun onlyTheNoMediaProjectionFlagBlocksCapture() {
        // The older Spotify AudioTrack (DEEP_BUFFER | MUTE_HAPTIC) was captured.
        assertFalse(AudioPolicyServiceDumpProvider.streamBlocksCapture("a00"))
        assertFalse(AudioPolicyServiceDumpProvider.streamBlocksCapture("0"))
        assertFalse(AudioPolicyServiceDumpProvider.streamBlocksCapture(null))
        assertFalse(AudioPolicyServiceDumpProvider.streamBlocksCapture("zz"))
        assertTrue(AudioPolicyServiceDumpProvider.streamBlocksCapture("400"))
        assertTrue(AudioPolicyServiceDumpProvider.streamBlocksCapture("1c00"))
    }
}

package app.siphondsp.usbaudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAudioDescriptorsTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val device = bytes(18, 1, 0x00, 0x02, 0, 0, 0, 64, 0x34, 0x12, 0x78, 0x56, 0, 1, 1, 2, 3, 1)

    /** A UAC1 DAC: 16-bit stereo at 44.1 and 48 kHz, adaptive. */
    private val uac1 = device + bytes(
        9, 2, 0, 0, 2, 1, 0, 0x80, 50,
        9, 4, 0, 0, 0, 1, 1, 0, 0, // audio control
        9, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, // header, UAC 1.00
        9, 4, 1, 0, 0, 1, 2, 0, 0, // streaming, alt 0 (no endpoints)
        9, 4, 1, 1, 1, 1, 2, 0, 0, // streaming, alt 1
        7, 0x24, 1, 1, 1, 1, 0, // AS general, terminal 1, PCM
        14, 0x24, 2, 1, 2, 2, 16, 2, 0x44, 0xAC, 0x00, 0x80, 0xBB, 0x00, // type I: 2 ch, 2 bytes, 16 bit, 44100, 48000
        9, 5, 0x01, 0x09, 0xC8, 0x00, 1, 0, 0, // iso OUT, adaptive (0b1001), 200 bytes
    )

    /** A UAC1 async DAC: its data endpoint names the feedback endpoint in bSynchAddress (0x82). */
    private val uac1Async = device + bytes(
        9, 2, 0, 0, 2, 1, 0, 0x80, 50,
        9, 4, 0, 0, 0, 1, 1, 0, 0,
        9, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1,
        9, 4, 1, 0, 0, 1, 2, 0, 0,
        9, 4, 1, 1, 2, 1, 2, 0, 0,
        7, 0x24, 1, 1, 1, 1, 0,
        11, 0x24, 2, 1, 2, 3, 24, 1, 0x80, 0xBB, 0x00, // type I: 2 ch, 3 bytes, 24 bit, 48000
        9, 5, 0x01, 0x05, 0x26, 0x01, 1, 0, 0x82, // iso OUT, async, bSynchAddress 0x82
        9, 5, 0x82, 0x01, 3, 0, 1, 5, 0, // iso IN synch endpoint (UAC1: usage bits 0)
    )

    /** A UAC2 DAC: 24-in-32 stereo, internal programmable clock, async with a feedback endpoint. */
    private val uac2 = device + bytes(
        9, 2, 0, 0, 2, 1, 0, 0x80, 50,
        8, 0x0B, 0, 2, 1, 0, 0x20, 0, // IAD
        9, 4, 0, 0, 0, 1, 1, 0x20, 0,
        9, 0x24, 1, 0x00, 0x02, 8, 60, 0, 0, // header, UAC 2.00
        8, 0x24, 0x0A, 0x29, 3, 0x07, 0, 0, // clock 0x29, internal programmable, freq settable
        17, 0x24, 2, 2, 1, 1, 0, 0x29, 2, 3, 0, 0, 0, 0, 0, 0, 0, // input terminal 2 -> clock 0x29
        9, 4, 1, 0, 0, 1, 2, 0x20, 0,
        9, 4, 1, 1, 2, 1, 2, 0x20, 0,
        16, 0x24, 1, 2, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0, // AS general: terminal 2, 2 ch
        6, 0x24, 2, 1, 4, 24, // type I: 4-byte subslot, 24 bit
        7, 5, 0x01, 0x05, 0x00, 0x04, 1, // iso OUT, async (0b0101), 1024 bytes
        8, 0x25, 1, 0, 0, 0, 0, 0, // CS endpoint
        7, 5, 0x81, 0x11, 4, 0, 4, // iso IN, feedback usage
    )

    @Test
    fun readsUac1Output() {
        val d = UsbAudioDescriptors.parse(uac1)!!
        assertEquals(0x1234, d.vendorId)
        assertEquals(0x5678, d.productId)
        assertFalse(d.uac2)
        assertEquals(0, d.controlInterface)
        val o = d.outputs.single()
        assertEquals(1, o.interfaceNumber)
        assertEquals(1, o.alternateSetting)
        assertEquals(2, o.channels)
        assertEquals(16, o.bitResolution)
        assertEquals(listOf(44100, 48000), o.rates)
        assertEquals(UsbAudioOutput.Sync.ADAPTIVE, o.sync)
        assertEquals(200, o.maxPacketBytes)
        assertNull(o.feedbackEndpoint)
    }

    @Test
    fun readsUac1FeedbackFromSynchAddress() {
        val o = UsbAudioDescriptors.parse(uac1Async)!!.outputs.single()
        assertEquals(UsbAudioOutput.Sync.ASYNC, o.sync)
        assertEquals(0x82, o.feedbackEndpoint)
        assertEquals(listOf(48000), o.rates)
        assertEquals(24, o.bitResolution)
    }

    @Test
    fun readsUac2OutputWithClockAndFeedback() {
        val d = UsbAudioDescriptors.parse(uac2)!!
        assertTrue(d.uac2)
        val clock = d.clocks.single()
        assertEquals(0x29, clock.id)
        assertEquals(3, clock.type)
        assertTrue(clock.rateSettable)
        val o = d.outputs.single()
        assertEquals(2, o.channels)
        assertEquals(4, o.subslotBytes)
        assertEquals(24, o.bitResolution)
        assertTrue(o.rates.isEmpty())
        assertEquals(UsbAudioOutput.Sync.ASYNC, o.sync)
        assertEquals(0x81, o.feedbackEndpoint)
        assertEquals(1024, o.maxPacketBytes)
        assertEquals(0x29, o.clockId)
    }

    @Test
    fun noOutputMeansNoDevice() {
        assertNull(UsbAudioDescriptors.parse(device))
        assertNull(UsbAudioDescriptors.parse(bytes(1, 2, 3)))
    }

    @Test
    fun reportLinesDescribeTheStream() {
        val report = UsbAudioReport(
            name = "DAC", vendorId = 0x1234, productId = 0x5678,
            descriptors = UsbAudioDescriptors.parse(uac2), permission = true,
            androidRates = listOf(44100, 48000), androidEncodings = emptyList(), androidChannels = listOf(2),
        )
        val text = report.lines().joinToString("\n")
        assertTrue(text, text.contains("USB Audio Class 2"))
        assertTrue(text, text.contains("internal programmable, rate set by the host"))
        assertTrue(text, text.contains("2 ch, 24-bit in 4 bytes"))
        assertTrue(text, text.contains("asynchronous"))
        assertTrue(text, text.contains("44.1 kHz, 48 kHz"))
    }
}

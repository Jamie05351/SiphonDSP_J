package app.siphondsp.usbaudio

/**
 * What a USB audio device can play, read from its raw descriptors (the bytes
 * `UsbDeviceConnection.getRawDescriptors()` returns): the USB Audio Class version, its clocks and,
 * for each way of streaming audio to it (an alternate setting of an output streaming interface),
 * the format, rates, endpoint and how the device keeps time.
 *
 * UAC1 devices list their rates in the format descriptor; UAC2 devices keep them behind a clock
 * source that has to be asked ([UsbAudioOutput.rates] stays empty for UAC2), so [UsbAudioProbe]
 * takes the rates Android reports for the device instead.
 */
data class UsbAudioDevice(
    val vendorId: Int,
    val productId: Int,
    /** 0x0100 (UAC1) or 0x0200 (UAC2), from the audio control header. */
    val uacVersion: Int,
    /** The audio control interface: UAC2 clock requests go to it. */
    val controlInterface: Int?,
    val clocks: List<UsbAudioClock>,
    /** Every alternate setting that streams audio to the device. */
    val outputs: List<UsbAudioOutput>,
) {
    val uac2: Boolean get() = uacVersion >= 0x0200
}

data class UsbAudioClock(
    val id: Int,
    /** 0 external, 1 internal fixed, 2 internal variable, 3 internal programmable. */
    val type: Int,
    /** The host can set its rate (UAC2 bmControls bits 0-1 == 3). */
    val rateSettable: Boolean,
) {
    val typeLabel: String get() = listOf("external", "internal fixed", "internal variable", "internal programmable").getOrElse(type) { "?" }
}

data class UsbAudioOutput(
    val interfaceNumber: Int,
    val alternateSetting: Int,
    /** The input terminal this stream feeds; on UAC2 it names the clock that drives it. */
    val terminalLink: Int,
    val channels: Int,
    /** Bytes per sample in the stream (2, 3 or 4). */
    val subslotBytes: Int,
    /** Bits used of each sample (16, 24, 32). */
    val bitResolution: Int,
    /** UAC1: listed rates; empty when [rateRange] is given instead, and always empty for UAC2. */
    val rates: List<Int>,
    /** UAC1 continuous rate range, min to max. */
    val rateRange: IntRange?,
    val endpoint: Int,
    val maxPacketBytes: Int,
    /** Packets per (micro)frame interval exponent, as bInterval. */
    val interval: Int,
    val sync: Sync,
    /**
     * The device's feedback endpoint (an IN endpoint in the same setting), for [Sync.ASYNC]: marked
     * as feedback on UAC2, named by the data endpoint's bSynchAddress on UAC1.
     */
    val feedbackEndpoint: Int?,
    /** The UAC2 clock behind this stream (via its terminal), if found. */
    val clockId: Int?,
) {
    enum class Sync { NONE, ASYNC, ADAPTIVE, SYNC }
}

object UsbAudioDescriptors {
    private const val DT_DEVICE = 1
    private const val DT_INTERFACE = 4
    private const val DT_ENDPOINT = 5
    private const val DT_CS_INTERFACE = 0x24
    private const val CLASS_AUDIO = 1
    private const val SUB_CONTROL = 1
    private const val SUB_STREAMING = 2

    // Audio control subtypes.
    private const val AC_HEADER = 1
    private const val AC_INPUT_TERMINAL = 2
    private const val AC2_CLOCK_SOURCE = 0x0A

    // Audio streaming subtypes.
    private const val AS_GENERAL = 1
    private const val AS_FORMAT_TYPE = 2

    /** Parses [raw], or null if it holds no audio streaming output. */
    fun parse(raw: ByteArray): UsbAudioDevice? {
        var vendor = 0
        var product = 0
        var version = 0x0100
        var controlInterface: Int? = null
        val clocks = ArrayList<UsbAudioClock>()
        val terminalClock = HashMap<Int, Int>() // UAC2 input terminal id -> clock id
        val outputs = ArrayList<UsbAudioOutput>()

        // The interface being read, and what it has said so far.
        var ifClass = 0
        var ifSub = 0
        var ifNumber = 0
        var ifAlt = 0
        var terminalLink = 0
        var channels = 0
        var subslot = 0
        var bits = 0
        var rates = emptyList<Int>()
        var range: IntRange? = null
        var dataEndpoint: IntArray? = null // address, maxPacket, attributes, interval
        var feedback: Int? = null
        var synchAddress: Int? = null // UAC1: the data endpoint's bSynchAddress

        fun flush() {
            val ep = dataEndpoint
            if (ifClass == CLASS_AUDIO && ifSub == SUB_STREAMING && ep != null && ep[0] and 0x80 == 0 && channels > 0) {
                outputs += UsbAudioOutput(
                    interfaceNumber = ifNumber,
                    alternateSetting = ifAlt,
                    terminalLink = terminalLink,
                    channels = channels,
                    subslotBytes = subslot,
                    bitResolution = bits,
                    rates = rates,
                    rateRange = range,
                    endpoint = ep[0],
                    maxPacketBytes = ep[1],
                    interval = ep[3],
                    sync = UsbAudioOutput.Sync.entries[(ep[2] shr 2) and 3],
                    feedbackEndpoint = feedback ?: synchAddress,
                    clockId = null,
                )
            }
            terminalLink = 0; channels = 0; subslot = 0; bits = 0
            rates = emptyList(); range = null; dataEndpoint = null; feedback = null; synchAddress = null
        }

        var i = 0
        while (i + 1 < raw.size) {
            val len = raw.u8(i)
            if (len < 2 || i + len > raw.size) break
            val type = raw.u8(i + 1)
            when (type) {
                DT_DEVICE -> if (len >= 12) {
                    vendor = raw.u16(i + 8)
                    product = raw.u16(i + 10)
                }
                DT_INTERFACE -> if (len >= 9) {
                    flush()
                    ifNumber = raw.u8(i + 2)
                    ifAlt = raw.u8(i + 3)
                    ifClass = raw.u8(i + 5)
                    ifSub = raw.u8(i + 6)
                    if (ifClass == CLASS_AUDIO && ifSub == SUB_CONTROL && controlInterface == null) controlInterface = ifNumber
                }
                DT_CS_INTERFACE -> if (ifClass == CLASS_AUDIO && len >= 3) {
                    val subtype = raw.u8(i + 2)
                    if (ifSub == SUB_CONTROL) {
                        when (subtype) {
                            AC_HEADER -> if (len >= 5) version = raw.u16(i + 3)
                            AC2_CLOCK_SOURCE -> if (version >= 0x0200 && len >= 8) {
                                clocks += UsbAudioClock(raw.u8(i + 3), raw.u8(i + 4) and 3, raw.u8(i + 5) and 3 == 3)
                            }
                            AC_INPUT_TERMINAL -> if (version >= 0x0200 && len >= 17) {
                                terminalClock[raw.u8(i + 3)] = raw.u8(i + 7)
                            }
                        }
                    } else if (ifSub == SUB_STREAMING) {
                        when (subtype) {
                            AS_GENERAL -> if (len >= 4) {
                                terminalLink = raw.u8(i + 3)
                                if (version >= 0x0200 && len >= 11) channels = raw.u8(i + 10)
                            }
                            AS_FORMAT_TYPE -> if (len >= 4 && raw.u8(i + 3) == 1) { // Type I PCM
                                if (version >= 0x0200) {
                                    if (len >= 6) {
                                        subslot = raw.u8(i + 4)
                                        bits = raw.u8(i + 5)
                                    }
                                } else if (len >= 8) {
                                    channels = raw.u8(i + 4)
                                    subslot = raw.u8(i + 5)
                                    bits = raw.u8(i + 6)
                                    val count = raw.u8(i + 7)
                                    if (count == 0 && len >= 14) {
                                        range = raw.u24(i + 8)..raw.u24(i + 11)
                                    } else {
                                        rates = (0 until count).mapNotNull { k ->
                                            val at = i + 8 + k * 3
                                            if (at + 3 <= i + len) raw.u24(at) else null
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                DT_ENDPOINT -> if (ifClass == CLASS_AUDIO && ifSub == SUB_STREAMING && len >= 7) {
                    val address = raw.u8(i + 2)
                    val attributes = raw.u8(i + 3)
                    val isochronous = attributes and 3 == 1
                    val usage = (attributes shr 4) and 3
                    if (isochronous && usage == 1 && address and 0x80 != 0) {
                        feedback = address
                    } else if (isochronous && address and 0x80 == 0) {
                        dataEndpoint = intArrayOf(address, raw.u16(i + 4) and 0x7FF, attributes, raw.u8(i + 6))
                        // UAC1 marks no endpoint as feedback: the 9-byte data endpoint names it.
                        if (len >= 9 && raw.u8(i + 8) and 0x80 != 0) synchAddress = raw.u8(i + 8)
                    }
                }
            }
            i += len
        }
        flush()
        if (outputs.isEmpty()) return null
        return UsbAudioDevice(
            vendorId = vendor,
            productId = product,
            uacVersion = version,
            controlInterface = controlInterface,
            clocks = clocks,
            outputs = outputs.map { it.copy(clockId = terminalClock[it.terminalLink]) },
        )
    }

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
    private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun ByteArray.u24(i: Int) = u16(i) or (u8(i + 2) shl 16)
}

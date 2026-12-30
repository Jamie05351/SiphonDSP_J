package app.siphondsp.usbaudio

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What one USB audio device offers, for the diagnostics panel. */
data class UsbAudioReport(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    /** Null until the user allows the app to read the device. */
    val descriptors: UsbAudioDevice?,
    val permission: Boolean,
    /** What Android itself can open it at: rates, encodings and channel counts. */
    val androidRates: List<Int>,
    val androidEncodings: List<Int>,
    val androidChannels: List<Int>,
) {
    /** The panel's text, one line per fact. */
    fun lines(): List<String> = buildList {
        add("$name  ·  ${hex(vendorId)}:${hex(productId)}")
        val d = descriptors
        if (d == null) {
            add(if (permission) "Its descriptors couldn't be read." else "Allow the app to read it to see its USB audio details.")
        } else {
            add("USB Audio Class ${if (d.uac2) "2" else "1"}")
            for (clock in d.clocks) add("Clock ${clock.id}: ${clock.typeLabel}${if (clock.rateSettable) ", rate set by the host" else ""}")
            for (o in d.outputs) {
                val rates = when {
                    o.rates.isNotEmpty() -> o.rates.joinToString(", ") { khz(it) }
                    o.rateRange != null -> "${khz(o.rateRange.first)} to ${khz(o.rateRange.last)}"
                    else -> "set by its clock"
                }
                val sync = when (o.sync) {
                    UsbAudioOutput.Sync.ASYNC -> "asynchronous (the amp's clock, with feedback${if (o.feedbackEndpoint == null) ": none found" else ""})"
                    UsbAudioOutput.Sync.ADAPTIVE -> "adaptive (follows the host)"
                    UsbAudioOutput.Sync.SYNC -> "synchronous"
                    UsbAudioOutput.Sync.NONE -> "no sync type"
                }
                add("Output ${o.interfaceNumber}.${o.alternateSetting}: ${o.channels} ch, ${o.bitResolution}-bit in ${o.subslotBytes} bytes, $rates")
                add("    sync $sync, endpoint ${hex(o.endpoint)}, ${o.maxPacketBytes} bytes per packet")
            }
        }
        if (androidRates.isNotEmpty() || androidEncodings.isNotEmpty()) {
            val enc = androidEncodings.joinToString(", ") { encodingLabel(it) }
            add("Android opens it at: ${androidRates.joinToString(", ") { khz(it) }.ifEmpty { "any rate" }}${if (enc.isNotEmpty()) "; $enc" else ""}")
        }
    }

    companion object {
        fun hex(v: Int) = "%04x".format(v)
        fun khz(rate: Int) = if (rate % 1000 == 0) "${rate / 1000} kHz" else "%.1f kHz".format(rate / 1000.0)
        fun encodingLabel(e: Int) = when (e) {
            AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
            AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
            AudioFormat.ENCODING_PCM_FLOAT -> "float"
            AudioFormat.ENCODING_PCM_8BIT -> "8-bit"
            else -> "format $e"
        }
    }
}

/**
 * Finds the USB audio devices plugged in and reads what they can play: their own descriptors (with
 * the user's permission, without taking the device from Android) and what Android reports for them.
 */
object UsbAudioProbe {
    private const val ACTION_PERMISSION = "app.siphondsp.usbaudio.PERMISSION"
    private const val CLASS_AUDIO = 1
    private const val SUB_STREAMING = 2

    private val _reports = MutableStateFlow<List<UsbAudioReport>?>(null)
    /** Null until the first [probe]. */
    val reports: StateFlow<List<UsbAudioReport>?> = _reports.asStateFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            probe(context, askPermission = false)
        }
    }

    fun isAudioOutput(device: UsbDevice): Boolean = (0 until device.interfaceCount).any {
        val itf = device.getInterface(it)
        itf.interfaceClass == CLASS_AUDIO && itf.interfaceSubclass == SUB_STREAMING &&
            (0 until itf.endpointCount).any { e -> itf.getEndpoint(e).direction == UsbConstants.USB_DIR_OUT }
    }

    /** Reads every USB audio output; with [askPermission], asks to read those it may not yet. */
    fun probe(context: Context, askPermission: Boolean = true) {
        val app = context.applicationContext
        val manager = app.getSystemService(UsbManager::class.java) ?: return run { _reports.value = emptyList() }
        if (!registered) {
            registered = true
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        val android = app.getSystemService(AudioManager::class.java)
            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            .filter { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
        val devices = runCatching { manager.deviceList.values.filter(::isAudioOutput) }.getOrDefault(emptyList())
        _reports.value = devices.map { device ->
            val permitted = manager.hasPermission(device)
            if (!permitted && askPermission) {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
                manager.requestPermission(device, PendingIntent.getBroadcast(app, 1, intent, flags))
            }
            // Opening the device and reading its descriptors claims no interface: Android keeps it.
            val descriptors = if (permitted) {
                runCatching {
                    manager.openDevice(device)?.let { c -> try { c.rawDescriptors } finally { c.close() } }
                }.getOrNull()?.let(UsbAudioDescriptors::parse)
            } else null
            val match = android.firstOrNull { it.productName?.toString() == device.productName } ?: android.singleOrNull()?.takeIf { devices.size == 1 }
            UsbAudioReport(
                name = device.productName ?: device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                descriptors = descriptors,
                permission = permitted,
                androidRates = match?.sampleRates?.sorted().orEmpty(),
                androidEncodings = match?.encodings?.toList().orEmpty(),
                androidChannels = match?.channelCounts?.toList().orEmpty(),
            )
        }
    }
}

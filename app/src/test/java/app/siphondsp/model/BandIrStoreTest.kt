package app.siphondsp.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BandIrStoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun oldStereoPathAndBandSlotsAreIndependent() {
        val stereo = ConvolverIrStore.irFile(context)
        assertEquals(File(context.filesDir, "convolver/ir.wav"), stereo)
        val files = (-1..2).map { ConvolverIrStore.irFile(context, it) }
        assertEquals(4, files.toSet().size)
        files.forEachIndexed { i, file -> file.parentFile!!.mkdirs(); file.writeText("slot $i") }
        ConvolverIrStore.clear(context, 1)
        assertFalse(files[2].exists())
        assertEquals("slot 0", files[0].readText())
        assertEquals("slot 1", files[1].readText())
        assertEquals("slot 3", files[3].readText())
        assertFalse(ConvolverIrStore.bandSetStored(context, threeWay = true))
        assertFalse(ConvolverIrStore.bandSetStored(context, threeWay = false))
        // 2-way: Low and Mid are the whole set; 3-way still needs High.
        files[2].writeText("slot 1")
        files[3].delete()
        assertTrue(ConvolverIrStore.bandSetStored(context, threeWay = false))
        assertFalse(ConvolverIrStore.bandSetStored(context, threeWay = true))
    }

    @Test fun modeAndIndependentTrimsSurviveSubsequentReads() {
        assertTrue(ConvolverIrStore.setMode(context, 1))
        assertEquals(1, ConvolverIrStore.mode(context))
        assertTrue(ConvolverIrStore.saveGain(context, 0, -5f))
        assertTrue(ConvolverIrStore.saveGain(context, 1, -2f))
        assertEquals(-5f, ConvolverIrStore.savedGain(context, 0, 0f), 0f)
        assertEquals(-2f, ConvolverIrStore.savedGain(context, 1, 0f), 0f)
        assertFalse(ConvolverIrStore.saveGain(context, 1, Float.NaN))
        assertEquals(-2f, ConvolverIrStore.savedGain(context, 1, 0f), 0f)
    }

    @Test fun manifestRejectsBakedCrossoversAndUnsafeFilenames() {
        val valid = """{"format":"siphondsp-band-ir","version":1,"correction_only":true,"sample_rate":48000,"taps":1024,"latency_frames":512,"crossover_hz":{"low_mid":150,"mid_high":3500},"files":{"low":"low.wav","mid":"mid.wav","high":"high.wav"}}"""
        val manifest = BandIrManifest.parse(valid)
        assertTrue(manifest.matchesCrossovers(150f, 3500f))
        assertFalse(manifest.matchesCrossovers(180f, 3500f))
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(valid.replace("true", "false")) }
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(valid.replace("low.wav", "../low.wav")) }
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(valid.replace("48000", "96000")) }
    }

    @Test fun twoWayManifestHasNoMidHighAndNoHighFile() {
        val twoWay = """{"format":"siphondsp-band-ir","version":1,"correction_only":true,"sample_rate":48000,"taps":1024,"latency_frames":512,"crossover_hz":{"low_mid":150},"files":{"low":"low.wav","mid":"mid.wav"}}"""
        val manifest = BandIrManifest.parse(twoWay)
        assertTrue(manifest.twoWay)
        assertEquals(listOf("low.wav", "mid.wav"), manifest.files)
        // Only Low/Mid is matched: whatever High's corner reads, it isn't used.
        assertTrue(manifest.matchesCrossovers(150f, 3500f))
        assertTrue(manifest.matchesCrossovers(150f, 8000f))
        assertFalse(manifest.matchesCrossovers(180f, 3500f))
        // Half a 2-way package (a High file without mid_high, or the reverse) is malformed.
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(twoWay.replace("\"mid.wav\"}", "\"mid.wav\",\"high\":\"high.wav\"}")) }
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(twoWay.replace("\"low_mid\":150", "\"low_mid\":150,\"mid_high\":3500")) }
        assertThrows(IllegalArgumentException::class.java) { BandIrManifest.parse(twoWay.replace("\"mid\":\"mid.wav\"", "\"mid\":\"low.wav\"")) }
    }
}

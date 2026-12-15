package app.siphondsp.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.UUID

class BmwPeqPresetTest {
    @Test
    fun completeStateRoundTripsWithIdentity() {
        val id = UUID.randomUUID()
        val state = BmwPeqState(
            true,
            -3.5f,
            ParametricEqBandList().apply {
                add(ParametricEqBand(1000.5, -4.25, 1.2, uuid = id))
                add(ParametricEqBand(80.0, 2.0, 0.8, channel = ParametricEqChannel.LEFT))
            },
        )

        val decoded = BmwPeqPreset.decode(
            BmwPeqPreset.encode(BmwPeqPreset.fromState(state, "Road tune"))
        )
        val restored = decoded.toState()

        assertEquals("Road tune", decoded.name)
        assertEquals(state.preampDb, restored.preampDb)
        assertEquals(id, restored.fullRangeBands.first().uuid)
        assertEquals(ParametricEqChannel.LEFT, restored.fullRangeBands[1].channel)
        // The retired band banks are written empty.
        assertEquals(0, decoded.lowBand.size + decoded.midBand.size + decoded.highBand.size)
    }

    @Test
    fun anOldPresetWithBandBanksLoadsItsPreEqOnly() {
        // v1 had no "highBand" key; both versions carried Low and Mid banks. Those are the
        // DTX480E's job now: they still parse, and are dropped.
        val json = """
            {"version":1,"enabled":true,"preampDb":-1.0,
             "fullRange":[{"id":"00000000-0000-0000-0000-000000000001","frequency":500.0,"gain":-2.0,"q":1.0,"type":0,"channel":0}],
             "lowBand":[{"id":"00000000-0000-0000-0000-000000000002","frequency":60.0,"gain":3.0,"q":1.0,"type":0,"channel":0}],
             "midBand":[]}
        """.trimIndent()
        val state = BmwPeqPreset.decode(json).toState()
        assertEquals(-1f, state.preampDb)
        assertEquals(1, state.fullRangeBands.size)
        assertEquals(500.0, state.fullRangeBands[0].frequency, 0.0)
    }

    @Test
    fun rejectsFutureVersionAndDuplicateUuids() {
        val duplicate = UUID.randomUUID().toString()
        val band = BmwPeqPreset.PresetBand(duplicate, 1000.0, 0.0, 1.0, 0, 0)
        val preset = BmwPeqPreset(
            version = BmwPeqPreset.CURRENT_VERSION + 1,
            enabled = true,
            preampDb = 0f,
            fullRange = listOf(band, band),
        )
        assertThrows(IllegalArgumentException::class.java) { preset.toState() }

        assertThrows(IllegalArgumentException::class.java) {
            preset.copy(version = BmwPeqPreset.CURRENT_VERSION).toState()
        }
    }
}

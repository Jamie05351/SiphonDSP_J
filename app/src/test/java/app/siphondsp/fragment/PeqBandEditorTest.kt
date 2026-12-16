package app.siphondsp.fragment

import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqBandList
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.model.ParametricEqFilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PeqBandEditorTest {

    private fun band(
        freq: Double = 1000.0,
        gain: Double = 0.0,
        q: Double = 1.0,
        type: ParametricEqFilterType = ParametricEqFilterType.PEAKING,
        channel: ParametricEqChannel = ParametricEqChannel.LEFT_RIGHT,
    ) = ParametricEqBand(freq, gain, q, type, channel, UUID.randomUUID())

    private fun listOfBands(vararg bands: ParametricEqBand) =
        ParametricEqBandList().apply { bands.forEach { add(it) } }

    private fun fill(n: Int) = ParametricEqBandList().apply {
        repeat(n) { add(band(freq = 100.0 + it)) }
    }

    private fun state(full: ParametricEqBandList = ParametricEqBandList()) =
        BmwPeqState.empty().copy(fullRangeBands = full)

    // --- duplicate / move -------------------------------------------------------------------

    @Test
    fun duplicateFilterInsertsACopyWithANewIdAfterTheSource() {
        val a = band(freq = 100.0)
        val b = band(freq = 200.0)
        val original = state(full = listOfBands(a, b))
        val result = PeqBandEditor.duplicateFilter(original, index = 1)
        result as PeqBandEditResult.Changed
        val bands = result.candidate.fullRangeBands
        assertEquals(3, bands.size)
        assertEquals(200.0, bands[2].frequency, 0.0)
        assertEquals(bands[2].uuid, result.select)
        assertFalse(bands[2].uuid == b.uuid)
    }

    @Test
    fun duplicateFilterOverflowsWhenBankAlreadyFull() {
        val result = PeqBandEditor.duplicateFilter(state(full = fill(BmwPeqState.MAX_BANDS)), index = 0)
        assertEquals(PeqBandEditResult.Overflow(alreadyFull = true), result)
    }

    @Test
    fun moveFilterReordersWithinTheBank() {
        val original = state(full = listOfBands(band(freq = 100.0), band(freq = 111.0)))
        val result = PeqBandEditor.moveFilter(original, from = 1, to = 0)
        result as PeqBandEditResult.Changed
        assertEquals(111.0, result.candidate.fullRangeBands[0].frequency, 0.0)
    }

    @Test
    fun moveFilterIgnoresOutOfRangeIndices() {
        val original = state(full = listOfBands(band(), band()))
        assertEquals(PeqBandEditResult.Ignored, PeqBandEditor.moveFilter(original, from = 0, to = 5))
        assertEquals(PeqBandEditResult.Ignored, PeqBandEditor.moveFilter(original, from = -1, to = 1))
    }

    // --- copyChannelFilters ---------------------------------------------------------------

    @Test
    fun copyChannelFiltersDuplicatesMatchingChannelWithoutRemovingSource() {
        val original = state(
            full = listOfBands(
                band(freq = 100.0, channel = ParametricEqChannel.LEFT),
                band(freq = 200.0, channel = ParametricEqChannel.LEFT),
                band(freq = 300.0, channel = ParametricEqChannel.RIGHT),
            ),
        )
        val result = PeqBandEditor.copyChannelFilters(
            original, ParametricEqChannel.LEFT, ParametricEqChannel.RIGHT, replaceBoth = false,
        )
        result as PeqBandEditResult.Changed
        assertEquals("copy-channel", result.undoSource)
        val bands = result.candidate.fullRangeBands
        assertEquals(5, bands.size)
        assertEquals(2, bands.count { it.channel == ParametricEqChannel.LEFT })
        assertEquals(3, bands.count { it.channel == ParametricEqChannel.RIGHT })
    }

    @Test
    fun copyChannelFiltersSplitRemovesBothAndEmitsLeftAndRight() {
        val original = state(
            full = listOfBands(
                band(freq = 100.0, channel = ParametricEqChannel.LEFT_RIGHT),
                band(freq = 200.0, channel = ParametricEqChannel.LEFT_RIGHT),
            ),
        )
        val result = PeqBandEditor.copyChannelFilters(
            original, ParametricEqChannel.LEFT_RIGHT, ParametricEqChannel.LEFT, replaceBoth = true,
        )
        result as PeqBandEditResult.Changed
        val bands = result.candidate.fullRangeBands
        assertEquals(4, bands.size)
        assertEquals(0, bands.count { it.channel == ParametricEqChannel.LEFT_RIGHT })
        assertEquals(2, bands.count { it.channel == ParametricEqChannel.LEFT })
        assertEquals(2, bands.count { it.channel == ParametricEqChannel.RIGHT })
    }

    @Test
    fun copyChannelFiltersReportsNoMatchingChannel() {
        val original = state(full = listOfBands(band(channel = ParametricEqChannel.LEFT_RIGHT)))
        val result = PeqBandEditor.copyChannelFilters(
            original, ParametricEqChannel.LEFT, ParametricEqChannel.RIGHT, replaceBoth = false,
        )
        assertEquals(PeqBandEditResult.NoMatchingChannel, result)
    }

    @Test
    fun copyChannelFiltersOverflowsBeforeMutating() {
        val many = ParametricEqBandList().apply {
            repeat(9) { add(band(freq = 100.0 + it, channel = ParametricEqChannel.LEFT)) }
        }
        val result = PeqBandEditor.copyChannelFilters(
            state(full = many), ParametricEqChannel.LEFT, ParametricEqChannel.RIGHT, replaceBoth = false,
        )
        assertEquals(PeqBandEditResult.Overflow(alreadyFull = false), result)
    }

    // --- overflowToast ---------------------------------------------------------------

    // --- toast / import ------------------------------------------------------------------

    @Test
    fun overflowToastNamesThePreEq() {
        assertTrue(PeqBandEditor.overflowToast(PeqBandEditResult.Overflow(alreadyFull = false)).startsWith("Pre EQ would exceed"))
        assertTrue(PeqBandEditor.overflowToast(PeqBandEditResult.Overflow(alreadyFull = true)).startsWith("Pre EQ already has"))
    }

    @Test
    fun importIntoBankReplaceClearsAndAppliesPreamp() {
        val original = state(full = fill(3)).copy(preampDb = 0f)
        val result = PeqBandEditor.importIntoBank(
            original, listOfBands(band(freq = 63.0)), importedPreamp = -4.5f, append = false,
        )
        result as PeqBandEditResult.Changed
        assertEquals(1, result.candidate.fullRangeBands.size)
        assertEquals(63.0, result.candidate.fullRangeBands[0].frequency, 0.0)
        assertEquals(-4.5f, result.candidate.preampDb)
    }

    @Test
    fun importIntoBankAppendKeepsBandsAndPreamp() {
        val original = state(full = fill(1)).copy(preampDb = -2f)
        val result = PeqBandEditor.importIntoBank(
            original, listOfBands(band(), band()), importedPreamp = -9f, append = true,
        )
        result as PeqBandEditResult.Changed
        assertEquals(3, result.candidate.fullRangeBands.size)
        assertEquals(-2f, result.candidate.preampDb)
    }

    @Test
    fun importIntoBankOverflowsPastTheCap() {
        val result = PeqBandEditor.importIntoBank(
            state(full = fill(3)), fill(BmwPeqState.MAX_BANDS + 1), importedPreamp = 0f, append = false,
        )
        assertEquals(PeqBandEditResult.Overflow(alreadyFull = false), result)
    }

    private fun routed(channel: ParametricEqChannel, count: Int, preamp: Double = 0.0) = RoutedApoImport(
        name = "${channel.name}.txt",
        channel = channel,
        bands = fill(count),
        preampDb = preamp,
        skipped = 0,
    )

    @Test
    fun importRoutedApoReplaceClearsAndTakesTheFirstPreamp() {
        val original = state(full = fill(4)).copy(preampDb = 0f)
        val result = PeqBandEditor.importRoutedApo(
            original,
            listOf(routed(ParametricEqChannel.LEFT, 2, preamp = -6.0), routed(ParametricEqChannel.RIGHT, 3)),
            append = false,
        )
        result as PeqBandEditResult.Changed
        val bands = result.candidate.fullRangeBands
        assertEquals(5, bands.size)
        assertEquals(2, bands.count { it.channel == ParametricEqChannel.LEFT })
        assertEquals(3, bands.count { it.channel == ParametricEqChannel.RIGHT })
        assertEquals(-6f, result.candidate.preampDb)
    }

    @Test
    fun importRoutedApoAppendKeepsBandsAndIgnoresPreamp() {
        val original = state(full = fill(3)).copy(preampDb = -1f)
        val result = PeqBandEditor.importRoutedApo(
            original, listOf(routed(ParametricEqChannel.LEFT_RIGHT, 1, preamp = -6.0)), append = true,
        )
        result as PeqBandEditResult.Changed
        assertEquals(4, result.candidate.fullRangeBands.size)
        assertEquals(-1f, result.candidate.preampDb)
    }

    @Test
    fun importRoutedApoOverflowsPastTheCap() {
        val result = PeqBandEditor.importRoutedApo(
            state(), listOf(routed(ParametricEqChannel.LEFT_RIGHT, BmwPeqState.MAX_BANDS + 1)), append = false,
        )
        assertEquals(PeqBandEditResult.Overflow(alreadyFull = false), result)
    }

    @Test
    fun editsNeverMutateTheOriginal() {
        val original = state(full = fill(2))
        PeqBandEditor.duplicateFilter(original, index = 0)
        PeqBandEditor.moveFilter(original, 0, 1)
        PeqBandEditor.importIntoBank(original, fill(1), 0f, append = false)
        assertEquals(2, original.fullRangeBands.size)
        assertEquals(100.0, original.fullRangeBands[0].frequency, 0.0)
    }
}

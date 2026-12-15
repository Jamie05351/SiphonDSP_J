package app.siphondsp.fragment

import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.ParametricEqBand
import app.siphondsp.model.ParametricEqBandList
import app.siphondsp.model.ParametricEqChannel
import java.util.UUID

/** Outcome of a [PeqBandEditor] operation. The fragment turns each case into a toast and/or an
 *  `applyCandidate(...)` call, keeping every op's existing before/after-commit selection ordering. */
sealed interface PeqBandEditResult {
    /** Hand [candidate] to `applyCandidate([undoSource])`. [select], when non-null, is the band
     *  the caller should mark selected (same value the fragment used to set inline). */
    data class Changed(
        val candidate: BmwPeqState,
        val undoSource: String,
        val select: UUID? = null,
    ) : PeqBandEditResult

    /** A capacity check failed. Render via [PeqBandEditor.overflowToast]. */
    data class Overflow(val alreadyFull: Boolean) : PeqBandEditResult

    /** Stale / out-of-range index on a move: do nothing, silently (the old `return true`). */
    data object Ignored : PeqBandEditResult

    /** No band carried the requested channel; caller shows the "No <label> filters" toast. */
    data object NoMatchingChannel : PeqBandEditResult
}

/**
 * Pure band-list surgery for the Parametric EQ "filter tools" menu -- duplicate / move / copy a
 * filter, copy or split by channel. There is one bank, the Pre EQ: the Low/Mid/High banks went
 * with the band split, which the DTX480E does now. Every function deep-copies the supplied
 * [BmwPeqState], mutates the copy, and reports what the caller should do; nothing here touches
 * Android, persistence, undo history or selection state.
 *
 * Extracted verbatim from [ParametricEqualizerFragment]; bodies are unchanged bar the two
 * capacity messages now living in [overflowToast] and [copyChannelFilters]'s empty-source check
 * moving ahead of a mutation loop it made no difference to (the candidate is discarded either way).
 */
object PeqBandEditor {

    fun bandsFor(state: BmwPeqState): ParametricEqBandList = state.fullRangeBands

    fun overflowToast(result: PeqBandEditResult.Overflow): String =
        if (result.alreadyFull) {
            "Pre EQ already has the maximum ${BmwPeqState.MAX_BANDS} filters"
        } else {
            "Pre EQ would exceed the maximum ${BmwPeqState.MAX_BANDS} filters"
        }

    fun duplicateFilter(state: BmwPeqState, index: Int): PeqBandEditResult {
        val candidate = state.deepCopy()
        val bands = bandsFor(candidate)
        if (bands.size >= BmwPeqState.MAX_BANDS) {
            return PeqBandEditResult.Overflow(alreadyFull = true)
        }
        val duplicate = bands[index].copyWithUuid(UUID.randomUUID())
        bands.add(index + 1, duplicate)
        return PeqBandEditResult.Changed(candidate, "duplicate", select = duplicate.uuid)
    }

    fun moveFilter(state: BmwPeqState, from: Int, to: Int): PeqBandEditResult {
        val candidate = state.deepCopy()
        val bands = bandsFor(candidate)
        if (from !in bands.indices || to !in bands.indices) return PeqBandEditResult.Ignored
        val band = bands.removeAt(from)
        bands.add(to, band)
        return PeqBandEditResult.Changed(candidate, "reorder", select = band.uuid)
    }

    fun copyChannelFilters(
        state: BmwPeqState,
        source: ParametricEqChannel,
        destination: ParametricEqChannel,
        replaceBoth: Boolean,
    ): PeqBandEditResult {
        val candidate = state.deepCopy()
        val bands = bandsFor(candidate)
        val matching = bands.filter { it.channel == source }
        if (bands.size + matching.size > BmwPeqState.MAX_BANDS) {
            return PeqBandEditResult.Overflow(alreadyFull = false)
        }
        if (matching.isEmpty()) return PeqBandEditResult.NoMatchingChannel
        if (replaceBoth) {
            val sourceIds = matching.mapTo(mutableSetOf()) { it.uuid }
            bands.removeAll { it.uuid in sourceIds }
        }
        matching.forEach { band ->
            bands.add(
                ParametricEqBand(
                    band.frequency,
                    band.gain,
                    band.q,
                    band.filterType,
                    destination,
                    UUID.randomUUID(),
                    band.enabled,
                )
            )
            if (replaceBoth) {
                bands.add(
                    ParametricEqBand(
                        band.frequency,
                        band.gain,
                        band.q,
                        band.filterType,
                        ParametricEqChannel.RIGHT,
                        UUID.randomUUID(),
                        band.enabled,
                    )
                )
            }
        }
        return PeqBandEditResult.Changed(candidate, "copy-channel")
    }

    /** Merge one or more filename-routed REW/APO files into the Pre EQ, each on its own channel.
     *  Replace clears the bank first and takes the first file's preamp; Append keeps both. */
    fun importRoutedApo(
        state: BmwPeqState,
        routed: List<RoutedApoImport>,
        append: Boolean,
    ): PeqBandEditResult {
        val candidate = state.deepCopy()
        val destination = bandsFor(candidate)
        if (!append) destination.clear()
        routed.forEach { r ->
            r.bands.forEach {
                destination.add(ParametricEqBand(it.frequency, it.gain, it.q, it.filterType, r.channel, UUID.randomUUID(), it.enabled))
            }
        }
        if (destination.size > BmwPeqState.MAX_BANDS) return PeqBandEditResult.Overflow(alreadyFull = false)
        val preamp = routed.firstOrNull()?.preampDb
        val finalCandidate =
            if (!append && preamp != null) candidate.copy(preampDb = preamp.toFloat()) else candidate
        return PeqBandEditResult.Changed(
            finalCandidate,
            if (append) "rew-import-append" else "rew-import-replace",
        )
    }

    /** Merge a single previewed filter set into the Pre EQ. On Replace, [importedPreamp] becomes
     *  the preamp. */
    fun importIntoBank(
        state: BmwPeqState,
        imported: ParametricEqBandList,
        importedPreamp: Float,
        append: Boolean,
    ): PeqBandEditResult {
        val candidate = state.deepCopy()
        val destination = bandsFor(candidate)
        if (!append) destination.clear()
        if (destination.size + imported.size > BmwPeqState.MAX_BANDS) {
            return PeqBandEditResult.Overflow(alreadyFull = false)
        }
        imported.forEach { destination.add(it.copyWithUuid(UUID.randomUUID())) }
        val completeCandidate = if (!append) candidate.copy(preampDb = importedPreamp) else candidate
        return PeqBandEditResult.Changed(
            completeCandidate,
            if (append) "import-append" else "import-replace",
        )
    }

    private fun ParametricEqBand.copyWithUuid(uuid: UUID) = ParametricEqBand(
        frequency, gain, q, filterType, channel, uuid, enabled,
    )
}

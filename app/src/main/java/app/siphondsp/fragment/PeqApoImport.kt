package app.siphondsp.fragment

import app.siphondsp.compose.dialogs.AppDialog
import app.siphondsp.compose.dialogs.AppDialogs
import android.content.Context
import android.net.Uri
import app.siphondsp.R
import app.siphondsp.model.ApoImportResult
import app.siphondsp.model.BmwPeqState
import app.siphondsp.model.ParametricEqBandList
import app.siphondsp.model.ParametricEqChannel
import app.siphondsp.utils.extensions.ContextExtensions.toast
import app.siphondsp.utils.storage.StorageUtils
import timber.log.Timber

/**
 * The REW/APO plain-text import/export flow, lifted verbatim out of [ParametricEqualizerFragment]:
 * read one or more picked files, route each by filename to a Pre EQ channel, preview the plan in
 * a dialog, and merge on confirm via [PeqBandEditor]; plus the text export.
 *
 * The two `registerForActivityResult` launchers stay on the fragment (they must be registered
 * before it is created); their callbacks now just forward the Uri(s) here.
 */
class PeqApoImport(private val host: Host) {

    interface Host {
        val context: Context
        val state: BmwPeqState
        fun applyCandidate(candidate: BmwPeqState, source: String): Boolean
    }

    private data class ParsedApoFile(
        val name: String,
        val bands: ParametricEqBandList,
        val result: ApoImportResult,
    )

    fun handleApoImport(uris: List<Uri>) {
        val parsed = try {
            uris.mapNotNull { uri ->
                val name = StorageUtils.queryName(host.context, uri) ?: "file"
                val text = host.context.contentResolver.openInputStream(uri)
                    ?.use(ApoImportRouter::readImportText) ?: return@mapNotNull null
                val bands = ParametricEqBandList()
                ParsedApoFile(name, bands, bands.fromApoString(text))
            }
        } catch (error: Exception) {
            Timber.e(error, "Failed to read import files")
            host.context.toast(R.string.peq_import_error)
            return
        }
        if (parsed.isEmpty()) return

        val routed = LinkedHashMap<ParametricEqChannel, RoutedApoImport>()
        val unmatched = mutableListOf<String>()
        parsed.forEach { file ->
            val route = ApoImportRouter.routeApoFileName(file.name)
            if (route == null) {
                unmatched += file.name
            } else {
                // last file wins if two map to the same channel
                routed[route] = RoutedApoImport(
                    file.name, route, file.bands,
                    file.result.preampDb, file.result.skippedFilters, file.result.preampInFileDb,
                )
            }
        }

        if (routed.isEmpty()) {
            if (parsed.size == 1) {
                promptSingleImport(parsed[0].bands, parsed[0].result)
            } else {
                host.context.toast(
                    "No filenames recognised. Name them like input.txt / input_left.txt / input_right.txt"
                )
            }
            return
        }

        val channelSuffix = { c: ParametricEqChannel ->
            when (c) {
                ParametricEqChannel.LEFT -> " · L"
                ParametricEqChannel.RIGHT -> " · R"
                ParametricEqChannel.LEFT_RIGHT -> ""
            }
        }
        val lines = routed.values.joinToString("\n") {
            "${it.name} → Pre EQ${channelSuffix(it.channel)}: ${it.bands.size}"
        }
        val skippedNote = if (unmatched.isEmpty()) "" else
            "\n\nNot recognised, ignored: ${unmatched.joinToString(", ")}"
        // Only the first file's preamp is used (PeqBandEditor.importRoutedApo).
        val preampNote = routed.values.firstOrNull()?.let {
            val summary = ApoImportRouter.preampSummary(it.preampDb, it.preampInFileDb)
            "\n\n" + if (summary != null) "$summary, applied on Replace, ignored on Append." else
                "${ApoImportRouter.NO_PREAMP_ON_REPLACE}."
        } ?: ""

        AppDialogs.show(
            AppDialog.Message(
                title = "Import REW filter set",
                message = "$lines$skippedNote$preampNote\n\nReplace clears the Pre EQ first; Append adds to it.",
                confirm = "Replace",
                onConfirm = { applyApoImport(routed.values.toList(), append = false) },
                neutral = "Append",
                onNeutral = { applyApoImport(routed.values.toList(), append = true) },
                dismiss = host.context.getString(android.R.string.cancel),
            ),
        )
    }

    private fun promptSingleImport(imported: ParametricEqBandList, result: ApoImportResult) {
        val detail = if (result.skippedFilters > 0) {
            "${result.skippedFilters} malformed or unsupported lines will be skipped."
        } else {
            "All ${imported.size} parsed filters are supported."
        }
        val preampNote = run {
            val summary = ApoImportRouter.preampSummary(result.preampDb, result.preampInFileDb)
            "\n\n" + if (summary != null) "$summary, applied on Replace, ignored on Append." else
                "${ApoImportRouter.NO_PREAMP_ON_REPLACE}."
        }
        AppDialogs.show(
            AppDialog.Message(
                title = "Import into Pre EQ",
                message = "$detail Choose how to apply the previewed filters.$preampNote",
                confirm = "Replace",
                onConfirm = { applySingleImport(imported, result.preampDb.toFloat(), append = false, result.skippedFilters) },
                neutral = "Append",
                onNeutral = { applySingleImport(imported, result.preampDb.toFloat(), append = true, result.skippedFilters) },
                dismiss = host.context.getString(android.R.string.cancel),
            ),
        )
    }

    private fun applyApoImport(routed: List<RoutedApoImport>, append: Boolean) {
        when (val result = PeqBandEditor.importRoutedApo(host.state, routed, append)) {
            is PeqBandEditResult.Overflow -> host.context.toast(PeqBandEditor.overflowToast(result))
            is PeqBandEditResult.Changed ->
                if (host.applyCandidate(result.candidate, result.undoSource)) {
                    val total = routed.sumOf { it.bands.size }
                    val skipped = routed.sumOf { it.skipped }
                    val base = "Imported $total filters into the Pre EQ"
                    val withSkipped = if (skipped > 0) "$base ($skipped lines skipped)" else base
                    host.context.toast(withPreamp(withSkipped, result.candidate, append))
                }
            else -> Unit
        }
    }

    private fun applySingleImport(
        imported: ParametricEqBandList,
        importedPreamp: Float,
        append: Boolean,
        skippedFilters: Int,
    ) {
        when (
            val result = PeqBandEditor.importIntoBank(host.state, imported, importedPreamp, append)
        ) {
            is PeqBandEditResult.Overflow -> host.context.toast(PeqBandEditor.overflowToast(result))
            is PeqBandEditResult.Changed ->
                if (host.applyCandidate(result.candidate, result.undoSource)) {
                    val message = host.context.getString(R.string.peq_import_success, imported.size)
                    val withSkipped =
                        if (skippedFilters > 0) "$message ($skippedFilters malformed or unsupported lines skipped)"
                        else message
                    host.context.toast(withPreamp(withSkipped, result.candidate, append))
                }
            else -> Unit
        }
    }

    /** [message] plus the preamp now running, when a Replace may have changed it. */
    private fun withPreamp(message: String, applied: BmwPeqState, append: Boolean): String =
        if (append) message else "$message. Preamp now ${ApoImportRouter.formatDb(applied.preampDb.toDouble())}"

    /** Body of the fragment's text-export launcher. */
    fun exportTo(uri: Uri) {
        try {
            val apoString = PeqBandEditor.bandsFor(host.state).toApoString(host.state.preampDb.toDouble())
            host.context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(apoString) }
            host.context.toast(R.string.peq_export_success)
        } catch (error: Exception) {
            Timber.e(error, "Failed to export PEQ file")
            host.context.toast("Export failed: ${error.message}")
        }
    }
}

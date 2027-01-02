package com.garlictransfer.core.localsaves

import java.io.File

/** File verification requires neither a destination nor a transfer session. No temporary paths escape. */
data class CheckedFile(val path: String, val size: Long, val sha256: String, val format: SaveFormat)

object SaveChecks {
    fun imported(
        imports: SaveImports,
        selection: Map<ImportedSave, Set<String>>,
        scratch: File,
        check: () -> Unit = {},
    ): List<CheckedFile> {
        if (selection.isEmpty()) throw SaveException(SaveIssue.MISSING)
        scratch.mkdirs()
        val result = mutableListOf<CheckedFile>()
        for ((batch, tokens) in selection) {
            check()
            SaveInbox(scratch, check = check).use { inbox ->
                // Recheck original hashes, ZIP paths and contents, then resolve the exact selected tokens.
                val items = imports.open(batch, inbox, check).selectedFiles(tokens)
                for (file in items) {
                    check()
                    result += CheckedFile(file.displayPath, file.size, file.sha256, file.format)
                }
            }
        }
        return result
    }

    fun downloaded(assets: File, selection: Set<Long>, check: () -> Unit = {}): List<CheckedFile> =
        LocalSaves.locked(assets) {
            if (selection.isEmpty()) throw SaveException(SaveIssue.MISSING)
            selection.sorted().flatMap { id ->
                check()
                LocalSaves.checked(assets, id).files.map { file ->
                    check()
                    CheckedFile(file.path, file.size, file.sha256, SaveInfo.format(payload(assets, id, file.file)))
                }
            }
        }
}

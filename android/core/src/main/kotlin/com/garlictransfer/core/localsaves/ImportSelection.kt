package com.garlictransfer.core.localsaves

import java.io.File

/** Select by archive, member and digest, never by display name or list position. */
fun List<IncomingSave>.selectedFiles(tokens: Set<String>): List<IncomingSave> {
    val selected = filter { it.token in tokens }
    if (tokens.isEmpty() || selected.map { it.token }.toSet() != tokens || selected.size != tokens.size) {
        throw SaveException(SaveIssue.CHANGED)
    }
    return selected
}

/** Preserve directory boundaries when two archives or backup entries have identical leaf names. */
fun selectedPaths(inputs: List<IncomingSave>): Map<String, IncomingSave> {
    val groups = inputs.map { it.archive to it.entryId }.distinct().withIndex().associate { it.value to it.index }
    val result = linkedMapOf<String, IncomingSave>()
    for (input in inputs) {
        val prefix = if (groups.size == 1) "" else "set-${groups.getValue(input.archive to input.entryId) + 1}/"
        val path = prefix + input.relativePath
        if (!path.split('/').all(::validLeaf)) throw SaveException(SaveIssue.ARCHIVE, path)
        if (result.put(path, input) != null) throw SaveException(SaveIssue.DUPLICATE, path)
    }
    return result
}

/** Imported workspace metadata and system files are read-only, even when a user picks them directly. */
val IncomingSave.editable: Boolean get() {
    if (format == SaveFormat.INCOMPLETE) return false
    if (workspace == null) return format != SaveFormat.READABLE
    val path = relativePath.removePrefix(workspace)
    return !path.startsWith("sce_sys/", ignoreCase = true) &&
        filename.uppercase() !in setOf("CHIVES.JSON", "PS5IMAGE", "PS5PARAM", "PS5KEY", "PS5PARAM_SIZE")
}

/** Keep the target name, path and identity. Never relabel a mismatched or unknown container. */
fun replaceImport(
    inputs: List<IncomingSave>, token: String, source: IncomingSave, includeProtected: Boolean,
): List<IncomingSave> {
    val before = inputs.selectedFiles(setOf(token)).single()
    if (before.sha256 == source.sha256) throw SaveException(SaveIssue.UNCHANGED)
    if (before.protectedFor(before.title ?: source.title.orEmpty()) && !includeProtected) throw SaveException(SaveIssue.MATCH)
    if (!before.editable || !source.editable || source.size <= 0 ||
        before.format != source.format && !(before.workspace != null && source.format == SaveFormat.UNKNOWN)
    ) throw SaveException(SaveIssue.FORMAT, source.relativePath)
    fun mismatch(a: Any?, b: Any?) = a != null && b != null && a != b
    if (mismatch(before.title, source.title) || mismatch(before.owner, source.owner) ||
        mismatch(before.originProfile, source.originProfile) || mismatch(before.entryId, source.entryId) ||
        mismatch(before.consolePath, source.consolePath) ||
        mismatch(before.readable?.accountInFile, source.readable?.accountInFile) ||
        before.workspace == null && source.consolePath != null && source.filename != before.filename
    ) throw SaveException(SaveIssue.IDENTITY)
    return inputs.map { file ->
        if (file !== before) file else file.copy(
            source = source.source, size = source.size, sha256 = source.sha256, time = source.time,
            title = file.title ?: source.title, owner = file.owner ?: source.owner,
            originProfile = file.originProfile ?: source.originProfile,
            entryId = file.entryId ?: source.entryId, consolePath = file.consolePath ?: source.consolePath,
        )
    }
}

/** An explicit, disposable copy of downloaded files for processing. */
fun stageDownloaded(
    assets: File, selection: Set<SaveKey>, inbox: SaveInbox, check: () -> Unit,
): List<IncomingSave> = LocalSaves.locked(assets) {
    val entries = LocalSaves.inventory(assets)
    val bindings = mutableMapOf<String, Pair<LocalEntry, LocalFile>>()
    for (entry in entries) {
        for (file in entry.files) {
            if (SaveKey(entry.id, file.file) !in selection) continue
            check()
            if (!entry.complete) throw SaveException(SaveIssue.MISSING)
            val path = "${entry.id}/${entry.owner}/${entry.title}/${file.file}"
            bindings[path] = entry to file
            payload(assets, entry.id, file.file).inputStream().use { inbox.add(path, it) }
            if (inbox.hashes[path] != file.sha256) throw SaveException(SaveIssue.CHANGED)
        }
    }
    if (inbox.hashes.size != selection.size) throw SaveException(SaveIssue.MISSING)
    inbox.inspect().map { image ->
        val (entry, file) = bindings[image.relativePath] ?: throw SaveException(SaveIssue.FORMAT)
        image.copy(title = entry.title, owner = entry.owner, entryId = entry.id, consolePath = file.path,
            time = file.time, originProfile = profileKey(assets))
    }
}

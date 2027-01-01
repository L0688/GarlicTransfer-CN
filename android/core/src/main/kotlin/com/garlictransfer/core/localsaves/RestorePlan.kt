package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.metadata.Metadata
import java.io.File

/** An isolated input. Identity fields are populated only when the input carries that information. */
data class IncomingSave internal constructor(
    val source: File,
    val relativePath: String,
    val format: SaveFormat,
    val size: Long,
    val sha256: String,
    val title: String? = null,
    val owner: String? = null,
    val entryId: Long? = null,
    val consolePath: String? = null,
    val time: SaveTime? = null,
    val readable: SaveInfo? = null,
    val originProfile: String? = null,
) {
    val filename get() = relativePath.substringAfterLast('/')

    companion object {
        internal fun raw(source: File, path: String = source.name) = IncomingSave(
            source, path, SaveInfo.format(source), source.length(), Metadata.sha256Hex(source),
        )
    }
}

data class Replacement(val key: SaveKey, val before: LocalFile, val after: IncomingSave)

data class RestorePlan internal constructor(
    internal val profile: String,
    val game: Game,
    val originals: List<LocalEntry>,
    val changes: List<Replacement>,
) {
    fun selected(includeProtected: Boolean) = changes.filter { includeProtected || !it.before.isProtected }
    fun retained(includeProtected: Boolean) = originals.sumOf { it.files.size } - selected(includeProtected).size
    val includesProtected get() = changes.any { it.before.isProtected }
}

/** Match complete identities, never ZIP order. Missing selected targets are conflicts in selection mode. */
internal fun planReplacements(
    assets: File,
    targets: Set<SaveKey>,
    inputs: List<IncomingSave>,
    merge: Boolean,
    manual: Boolean = false,
): List<RestorePlan> {
    if (targets.isEmpty() || inputs.isEmpty()) throw DtException("Select saves and a non-empty input")
    val inventory = LocalSaves.inventory(assets)
    val games = inventory.filter { entry -> entry.keys.any { it in targets } }.map { it.game }.distinct()
    val all = inventory.filter { it.game in games }
    val files = all.flatMap { entry -> entry.files.map { SaveKey(entry.id, it.file) to (entry.game to it) } }.toMap()
    if (all.any { !it.complete } || !files.keys.containsAll(targets)) throw DtException("Incomplete or missing save entry")
    val matched = hashSetOf<SaveKey>()
    val changes = mutableListOf<Replacement>()
    for (input in inputs) {
        if (input.originProfile != null && input.originProfile != profileKey(assets)) {
            throw DtException("Backup belongs to a different console profile")
        }
        if (input.size <= 0 || input.readable != null ||
            input.format in setOf(SaveFormat.READABLE, SaveFormat.INCOMPLETE)
        ) throw DtException("A readable workspace or incomplete file cannot replace a console image: ${input.relativePath}")
        if (games.size > 1 && (input.title == null || input.owner == null)) {
            throw DtException("Select one user and game for files without backup identity")
        }
        val candidates = files.filter { (key, pair) ->
            val (game, file) = pair
            (manual && key in targets || !manual && input.filename == key.file) &&
                (input.title == null || game.title == input.title) &&
                (input.owner == null || game.owner == input.owner) &&
                (input.entryId == null || input.entryId == key.entryId) &&
                (input.consolePath == null || input.consolePath == file.path)
        }.keys
        val key = candidates.singleOrNull()
            ?: throw DtException("No unique matching user, game, entry and path: ${input.relativePath}")
        if (!matched.add(key)) throw DtException("Duplicate replacement: ${key.file}")
        if (key !in targets) continue
        val original = files.getValue(key).second
        if (input.format != SaveFormat.ENCRYPTED &&
            !(input.format == SaveFormat.UNKNOWN && original.format == SaveFormat.UNKNOWN &&
                (manual || input.consolePath != null))
        ) throw DtException("Unrecognized image: ${input.relativePath}")
        if (original.format == SaveFormat.READABLE) throw DtException("Incompatible target: ${key.file}")
        if (input.sha256 != original.sha256) changes += Replacement(key, original, input)
    }
    if (!merge && !matched.containsAll(targets)) {
        throw DtException("Missing selected files: ${(targets - matched).joinToString { it.file }}")
    }
    if (changes.isEmpty()) throw DtException("No changed files in this selection")
    return changes.groupBy { files.getValue(it.key).first }.map { (game, group) ->
        RestorePlan(assets.canonicalPath, game, all.filter { it.game == game }, group)
    }
}

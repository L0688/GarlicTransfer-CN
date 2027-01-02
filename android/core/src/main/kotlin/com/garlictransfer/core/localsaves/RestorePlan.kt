package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.util.toHex
import java.io.File
import java.security.MessageDigest

enum class SaveIssue { PROFILE, MISSING, FORMAT, IDENTITY, MATCH, DUPLICATE, UNCHANGED, CHANGED, SPACE, DAMAGED, ARCHIVE, LIMIT }

class SaveException(val issue: SaveIssue, val detail: String = "") : DtException(
    issue.name.lowercase() + if (detail.isBlank()) "" else " · $detail"
)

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
    val archive: String? = null,
    val member: String = relativePath,
    val workspace: String? = null,
    val imageName: String? = null,
) {
    val filename get() = relativePath.substringAfterLast('/')
    val displayPath get() = if (archive == null) relativePath else "$archive › $relativePath"
    // Stable across re-opening a ZIP. Temporary extraction paths and iteration order are deliberately excluded.
    val token: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(
            listOf(archive.orEmpty(), member, sha256).joinToString("\u0000").toByteArray(),
        ).toHex()
    }
    val canUpload get() = format == SaveFormat.ENCRYPTED && size > 0 && readable == null
    fun protectedFor(gameId: String): Boolean {
        val titleId = gameId.ifBlank { "PPSA01547" }
        // A readable member can be called simply "data". Keep the protection of its original image.
        return listOfNotNull(filename, imageName).any {
            SaveInfo.slot(titleId, it) in setOf(SlotKind.PLAYER, SlotKind.SETTINGS)
        }
    }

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

/** A console path or a title folder is authoritative. Do not flatten subdirectories into another slot. */
private fun IncomingSave.matchesPath(game: Game, key: SaveKey, current: LocalFile, manual: Boolean): Boolean {
    if (consolePath != null) return consolePath == current.path
    if (manual) return true
    if (filename != key.file) return false
    val local = current.path.removePrefix("/").split('/').drop(5)
    val parts = relativePath.split('/')
    val titleAt = parts.indexOfFirst { it.equals(game.title, true) }
    val inside = if (titleAt >= 0) parts.drop(titleAt + 1) else parts
    val relative = if (inside.firstOrNull() == "payload") inside.drop(1) else inside
    return relative == local
}

/** Match complete identities, never ZIP order. Missing selected targets are conflicts in selection mode. */
internal fun planReplacements(
    assets: File,
    targets: Set<SaveKey>,
    inputs: List<IncomingSave>,
    merge: Boolean,
    manual: Boolean = false,
    includeUnchanged: Boolean = false,
): List<RestorePlan> {
    if (targets.isEmpty() || inputs.isEmpty()) throw DtException("Select saves and a non-empty input")
    val inventory = LocalSaves.inventory(assets)
    val games = inventory.filter { entry -> entry.keys.any { it in targets } }.map { it.game }.distinct()
    val all = inventory.filter { it.game in games }
    val files = all.flatMap { entry -> entry.files.map { SaveKey(entry.id, it.file) to (entry.game to it) } }.toMap()
    if (all.any { !it.complete } || !files.keys.containsAll(targets)) throw SaveException(SaveIssue.MISSING)
    val matched = hashSetOf<SaveKey>()
    val changes = mutableListOf<Replacement>()
    for (input in inputs) {
        if (input.originProfile != null && input.originProfile != profileKey(assets)) {
            throw SaveException(SaveIssue.PROFILE)
        }
        if (input.size <= 0 || input.readable != null ||
            input.format in setOf(SaveFormat.READABLE, SaveFormat.INCOMPLETE)
        ) throw SaveException(SaveIssue.FORMAT, input.relativePath)
        if (games.size > 1 && (input.title == null || input.owner == null)) {
            throw SaveException(SaveIssue.IDENTITY)
        }
        val candidates = files.filter { (key, pair) ->
            val (game, file) = pair
            (!manual || key in targets) &&
                (input.title == null || game.title == input.title) &&
                (input.owner == null || game.owner == input.owner) &&
                (input.entryId == null || input.entryId == key.entryId) &&
                input.matchesPath(game, key, file, manual)
        }.keys
        val key = candidates.singleOrNull()
            ?: throw SaveException(SaveIssue.MATCH, input.relativePath)
        if (!matched.add(key)) throw SaveException(SaveIssue.DUPLICATE, key.file)
        if (key !in targets) continue
        val original = files.getValue(key).second
        if (input.format != SaveFormat.ENCRYPTED &&
            !(input.format == SaveFormat.UNKNOWN && original.format == SaveFormat.UNKNOWN &&
                (manual || input.consolePath != null))
        ) throw SaveException(SaveIssue.FORMAT, input.relativePath)
        if (original.format == SaveFormat.READABLE) throw SaveException(SaveIssue.FORMAT, key.file)
        if (includeUnchanged || input.sha256 != original.sha256) changes += Replacement(key, original, input)
    }
    if (!merge && !matched.containsAll(targets)) {
        throw SaveException(SaveIssue.MISSING, (targets - matched).take(8).joinToString { it.file })
    }
    if (changes.isEmpty()) throw SaveException(SaveIssue.UNCHANGED)
    return changes.groupBy { files.getValue(it.key).first }.map { (game, group) ->
        RestorePlan(assets.canonicalPath, game, all.filter { it.game == game }, group)
    }
}

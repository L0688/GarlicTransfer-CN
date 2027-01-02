package com.garlictransfer.core.localsaves

import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.DtException
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.EXTERNAL_SAVE_ENTRY_ID
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.toHex
import com.garlictransfer.core.metadata.SqlDbFactory
import com.garlictransfer.core.metadata.parseEntryManifest
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.toJson
import java.io.File
import java.nio.file.Files

/** All paths used by a transfer live in this private directory until the server stops. */
class UploadSnapshot private constructor(val assets: File, val entryIds: Set<Long>, val fileCount: Int) : AutoCloseable {
    val metadata = File(assets, "metadata.db")
    val manifest = File(assets, "manifest.json")

    override fun close() { assets.deleteRecursively() }

    /** Compare the frozen target and the current console profile with the identity shown to the user. */
    fun checkDestination(dbFactory: SqlDbFactory, profile: File?, user: ConsoleUser) {
        // A manual target has no console account mapping. Do not treat a generated UUID as one.
        if (profile == null) return
        LocalSaves.locked(profile) {
            val source = File(profile, "metadata.db")
            if (!source.isFile || !metadata.isFile) throw SaveException(SaveIssue.PROFILE)
            val current = dbFactory.open(source).use { db -> Metadata.readUsers(db).singleOrNull { it.id == user.id } }
            val frozen = dbFactory.open(metadata).use { db -> Metadata.readUsers(db).singleOrNull() }
            if (current != user || frozen != user) throw SaveException(SaveIssue.IDENTITY)
        }
    }

    fun verify(dbFactory: SqlDbFactory, owner: String, ids: Set<Long>) {
        if (!metadata.isFile || parseJsonObjectFile(manifest).keys != ids.map { it.toString() }.toSet()) {
            throw DtException("Snapshot manifest does not match the requested entries")
        }
        dbFactory.open(metadata).use { db ->
            val (entries, users) = Metadata.readInventory(db, ids)
            if (users.singleOrNull()?.id?.equals(owner, true) != true) throw SaveException(SaveIssue.IDENTITY)
            if (entries.map { it.id }.toSet() != ids || entries.size != ids.size) throw DtException("Snapshot entry mismatch")
            val totals = mutableMapOf<String, Long>()
            for (row in entries) {
                val entry = LocalSaves.checked(assets, row.id)
                val local = parseEntryManifest(row.id, File(assets, "${row.id}/manifest.json").readText())
                val title = Metadata.inferTitleId(entry.files.map { it.path })
                if (local != entry || row.kind != EntryKind.SAVE || !row.owner.equals(owner, true) ||
                    !row.title.equals(title, true) || row.size != entry.files.sumOf { it.size }
                ) throw DtException("Snapshot data differs from the manifest or database for ${row.id}")
                totals[title] = totals.getOrDefault(title, 0L) + row.size
            }
            val saved = db.query("SELECT title_id, size FROM users_savedata_tbl WHERE user_id = ?", owner.toLong(16)) {
                it.getString(0).orEmpty().uppercase() to it.getLong(1)
            }
            if (saved.size != totals.size || saved.toMap() != totals) throw DtException("Snapshot game size mismatch")
        }
    }

    companion object {
        fun prepare(
            dbFactory: SqlDbFactory,
            profile: File,
            userId: String,
            userName: String,
            entryIds: List<Long>,
            cache: File,
            check: () -> Unit = {},
        ): UploadSnapshot = prepareWithChanges(dbFactory, profile, userId, userName, entryIds, cache, emptyMap(), check)

        private fun prepareWithChanges(
            dbFactory: SqlDbFactory, profile: File, userId: String, userName: String, entryIds: List<Long>,
            cache: File, changes: Map<SaveKey, IncomingSave>, check: () -> Unit,
        ): UploadSnapshot = LocalSaves.locked(profile) {
            val source = File(profile, "metadata.db")
            if (!source.isFile || entryIds.isEmpty() || entryIds.distinct().size != entryIds.size) {
                throw DtException("Missing metadata or invalid upload selection")
            }
            val owner = Metadata.validateUser(userId, userName)
            val revisions = dbFactory.open(source).use { Game.revisions(it) }
            val entries = entryIds.map { id ->
                check()
                val entry = LocalSaves.checked(profile, id)
                val first = entry.files.first()
                val game = LocalSaves.saveGame(first.path, first.file)
                if (game.owner != owner) throw SaveException(SaveIssue.IDENTITY, game.title)
                val downloaded = LocalSaves.downloadedRevision(profile, id)
                if (downloaded != null && revisions[game] != downloaded) throw SaveException(SaveIssue.CHANGED, game.title)
                entry
            }
            cache.mkdirs()
            val size = entries.sumOf { e -> e.files.sumOf { changes[SaveKey(e.entryId, it.file)]?.size ?: it.size } }
            requireSpace(cache, source.length() + size + 1024 * 1024)
            val snapshot = UploadSnapshot(Files.createTempDirectory(cache.toPath(), "send-").toFile(),
                entryIds.toSet(), entries.sumOf { it.files.size })
            try {
                for (entry in entries) {
                    val dir = File(snapshot.assets, entry.entryId.toString())
                    for (item in entry.files) {
                        val replacement = changes[SaveKey(entry.entryId, item.file)]
                        val from = replacement?.source ?: payload(profile, entry.entryId, item.file)
                        if (replacement != null) {
                            item.size = replacement.size
                            item.sha256 = replacement.sha256
                            item.replacementTime = replacement.time?.seconds ?: 0
                            item.header = Gfp5.patchSize(item.header.hexToBytes(), item.size).toHex()
                        }
                        copyVerified(from, File(dir, item.file), item.sha256, check)
                    }
                    File(dir, "manifest.json").writeSynced(entry.toJson())
                }
                check()
                Metadata.createFilteredMetadata(dbFactory, snapshot.metadata, source, userId, userName,
                    entryIds, snapshot.assets, snapshot.manifest)
                snapshot.verify(dbFactory, userId, entryIds.toSet())
                check()
                snapshot
            } catch (failure: Exception) {
                snapshot.close()
                throw failure
            }
        }

        /** Re-open the exact selected members. No live profile, database or import is ever edited. */
        fun prepareImported(
            dbFactory: SqlDbFactory, profile: File?, userId: String, userName: String, titleId: String,
            imports: SaveImports, selection: Map<ImportedSave, Set<String>>, cache: File,
            allowNew: Boolean, includeProtected: Boolean = false, check: () -> Unit = {},
        ): UploadSnapshot {
            val owner = Metadata.validateUser(userId, userName)
            val game = Game(owner, titleId.trim().uppercase())
            if (!game.title.matches(Regex("PPSA[0-9]{5}")) || selection.isEmpty()) throw SaveException(SaveIssue.IDENTITY)
            cache.mkdirs()
            val opened = mutableListOf<SaveInbox>()
            try {
                val images = selection.flatMap { (batch, tokens) ->
                    check()
                    val box = SaveInbox(cache, check = check).also(opened::add)
                    imports.open(batch, box, check).selectedFiles(tokens)
                }
                if (images.size !in 1..4096 || images.sumOf { it.size } > 8L * 1024 * 1024 * 1024) {
                    throw SaveException(SaveIssue.LIMIT)
                }
                for (image in images) {
                    if (!image.canUpload) throw SaveException(SaveIssue.FORMAT, image.displayPath)
                    if (image.title != null && image.title != game.title || image.owner != null && image.owner != owner) {
                        throw SaveException(SaveIssue.IDENTITY, image.displayPath)
                    }
                    if (image.originProfile != null && (profile == null || image.originProfile != profileKey(profile))) {
                        throw SaveException(SaveIssue.PROFILE)
                    }
                    if (!includeProtected && image.protectedFor(game.title)) throw SaveException(SaveIssue.MATCH, image.filename)
                }
                if (profile == null) {
                    if (!allowNew) throw SaveException(SaveIssue.MISSING)
                    return external(dbFactory, null, game, userName, images, cache, check)
                }
                return LocalSaves.locked(profile) {
                    val dbFile = File(profile, "metadata.db")
                    if (!dbFile.isFile) throw SaveException(SaveIssue.PROFILE)
                    val (inventory, revisions) = dbFactory.open(dbFile).use { db ->
                        Metadata.readInventory(db, emptySet()) to Game.revisions(db)
                    }
                    val (catalog, users) = inventory
                    if (users.singleOrNull { it.id.equals(owner, true) } == null) throw SaveException(SaveIssue.IDENTITY)
                    val expected = game.expectedEntries(catalog)
                    val local = LocalSaves.inventory(profile, allowEmpty = true).filter { it.game == game }
                    if (expected.isEmpty() && local.isEmpty() && game !in revisions && allowNew) {
                        return@locked external(dbFactory, dbFile, game, userName, images, cache, check)
                    }
                    if (expected.isEmpty() || expected != local.map { it.id }.toSet() || local.any { !it.complete }) {
                        throw SaveException(SaveIssue.MISSING, game.title)
                    }
                    val targets = local.flatMap { it.keys }.toSet()
                    val plan = planReplacements(profile, targets, images, merge = true, includeUnchanged = true).single()
                    val changes = plan.selected(includeProtected).associate { it.key to it.after }
                    if (changes.size != images.size) throw SaveException(SaveIssue.MATCH)
                    prepareWithChanges(dbFactory, profile, owner, userName, expected.sorted(), cache, changes, check)
                }
            } finally {
                opened.forEach { it.close() }
            }
        }

        private fun external(
            dbFactory: SqlDbFactory, metadata: File?, game: Game, userName: String,
            images: List<IncomingSave>, cache: File, check: () -> Unit,
        ): UploadSnapshot {
            if (images.map { it.filename.lowercase() }.distinct().size != images.size) throw SaveException(SaveIssue.DUPLICATE)
            if (images.any { !validLeaf(it.filename) || it.filename.lowercase() in setOf("metadata.db", "manifest.json") ||
                    it.consolePath != null && it.consolePath != "/user/home/${game.owner}/savedata_prospero/${game.title}/${it.filename}"
                }) throw SaveException(SaveIssue.MATCH)
            requireSpace(cache, images.sumOf { it.size } + (metadata?.length() ?: 0L) + 1024 * 1024)
            val snapshot = UploadSnapshot(Files.createTempDirectory(cache.toPath(), "send-").toFile(),
                setOf(EXTERNAL_SAVE_ENTRY_ID), images.size)
            try {
                val files = images.map { image ->
                    val target = File(snapshot.assets, "$EXTERNAL_SAVE_ENTRY_ID/${image.filename}")
                    copyVerified(image.source, target, image.sha256, check)
                    target
                }
                check()
                Metadata.createExternalSaves(dbFactory, snapshot.metadata, game.owner, game.title, files,
                    snapshot.assets, userName, snapshot.manifest, metadata)
                snapshot.verify(dbFactory, game.owner, snapshot.entryIds)
                check()
                return snapshot
            } catch (e: Exception) {
                snapshot.close()
                throw e
            }
        }
    }
}

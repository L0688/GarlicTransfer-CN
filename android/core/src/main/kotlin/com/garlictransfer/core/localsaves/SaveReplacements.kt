package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.EntryManifest
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.toEntryJsonObject
import com.garlictransfer.core.metadata.toJsonObject
import com.garlictransfer.core.metadata.toJsonText
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.toHex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

data class RecoveryCopy internal constructor(
    val game: Game,
    val created: Long,
    val pinned: Boolean,
    internal val directory: File,
)

internal fun File.writeSynced(text: String) {
    parentFile?.mkdirs()
    outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
}

internal fun File.moveTo(target: File) {
    target.parentFile?.mkdirs()
    Files.move(toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

internal fun requireSpace(dir: File, bytes: Long) {
    if (bytes < 0 || dir.usableSpace < bytes) throw SaveException(SaveIssue.SPACE)
}

/** Every copy is compared against the hash shown in the preview, including unselected files. */
internal fun copyVerified(from: File, to: File, sha: String, check: () -> Unit = {}) {
    to.parentFile?.mkdirs()
    from.inputStream().use { input ->
        to.outputStream().use { output ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.fd.sync()
        }
    }
    if (Metadata.sha256Hex(to) != sha) throw DtException("SHA-256 mismatch: ${from.name}")
}

/** A directory rename marks commit. While a journal is present, recovery always restores the old set. */
object SaveReplacements {
    private const val PENDING = ".save-transaction"
    private const val JOURNAL = "switch.json"
    private const val ORIGINAL = "original"
    private const val KEEP = 3

    fun preview(assets: File, targets: Set<SaveKey>, inputs: List<IncomingSave>, merge: Boolean = false) =
        LocalSaves.locked(assets) { planReplacements(assets, targets, inputs, merge) }

    fun single(assets: File, key: SaveKey, source: File): RestorePlan =
        single(assets, key, IncomingSave.raw(source))

    fun single(assets: File, key: SaveKey, input: IncomingSave): RestorePlan = LocalSaves.locked(assets) {
        planReplacements(assets, setOf(key), listOf(input), merge = false, manual = true).single()
    }

    private fun backupsDir(assets: File, game: Game): File {
        require(validLeaf(game.owner) && validLeaf(game.title))
        return File(assets, ".save-backups/${game.owner}-${game.title}")
    }

    fun backups(assets: File, game: Game): List<RecoveryCopy> = LocalSaves.locked(assets) {
        backupsDir(assets, game).listFiles().orEmpty().mapNotNull { dir ->
            val created = dir.name.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
            if (!File(dir, JOURNAL).isFile) return@mapNotNull null
            RecoveryCopy(game, created, File(dir, ".keep").isFile, dir)
        }.sortedByDescending { it.created }
    }

    private fun requireBackup(assets: File, backup: RecoveryCopy) {
        if (backup.directory.parentFile?.canonicalFile != backupsDir(assets, backup.game).canonicalFile ||
            !File(backup.directory, JOURNAL).isFile
        ) throw DtException("Backup is no longer available")
    }

    fun pin(assets: File, backup: RecoveryCopy, keep: Boolean) = LocalSaves.locked(assets) {
        requireBackup(assets, backup)
        val marker = File(backup.directory, ".keep")
        if (keep) marker.writeSynced("keep") else Files.deleteIfExists(marker.toPath())
        Unit
    }

    fun previewBackup(assets: File, backup: RecoveryCopy): RestorePlan = LocalSaves.locked(assets) {
        requireBackup(assets, backup)
        val original = File(backup.directory, ORIGINAL)
        val ids = LocalSaves.inventory(original).filter { it.game == backup.game }.map { it.id }
        val inputs = ids.flatMap { id ->
            val entry = LocalSaves.checked(original, id)
            entry.files.map { item ->
                val source = payload(original, id, item.file)
                IncomingSave(source, item.file, SaveInfo.format(source), item.size, item.sha256,
                    backup.game.title, backup.game.owner, id, item.path, item.displayTime())
            }
        }
        val keys = LocalSaves.inventory(assets).filter { it.game == backup.game }.flatMap { it.keys }.toSet()
        preview(assets, keys, inputs, merge = true).single()
    }

    fun commit(assets: File, plan: RestorePlan, includeProtected: Boolean = false, check: () -> Unit = {}) =
        commitChecked(assets, plan, includeProtected, assets.usableSpace, check) {}

    internal fun commitChecked(
        assets: File,
        plan: RestorePlan,
        includeProtected: Boolean,
        available: Long,
        check: () -> Unit,
        afterMove: (Int) -> Unit,
    ): RecoveryCopy = LocalSaves.locked(assets) {
        val changes = plan.selected(includeProtected).associateBy { it.key }
        if (changes.isEmpty()) throw DtException("No replacements confirmed")
        if (assets.canonicalPath != plan.profile ||
            LocalSaves.inventory(assets).filter { it.game == plan.game } != plan.originals
        ) throw SaveException(SaveIssue.CHANGED)
        val oldSize = plan.originals.sumOf { e -> e.files.sumOf { it.size } }
        val newSize = oldSize + changes.values.sumOf { it.after.size - it.before.size }
        val overhead = (File(assets, "manifest.json").length() +
            plan.originals.sumOf { File(assets, "${it.id}/manifest.json").length() }) * 3 + 1024 * 1024
        if (available < oldSize + newSize + overhead) throw SaveException(SaveIssue.SPACE)

        val txn = File(assets, PENDING)
        val previous = File(txn, ORIGINAL)
        val next = File(txn, "next")
        val root = File(assets, "manifest.json")
        val rootDoc = if (root.isFile) LinkedHashMap(parseJsonObjectFile(root)) else linkedMapOf()
        val switches = linkedMapOf<String, JsonPrimitive>()
        val created = System.currentTimeMillis()
        val history = backupsDir(assets, plan.game)
        val committed = File(history, "$created-${UUID.randomUUID()}")
        if (!txn.mkdir()) throw DtException("Cannot create transaction directory")
        try {
            check()
            if (root.isFile) copyVerified(root, File(previous, root.name), Metadata.sha256Hex(root), check)
            for (entry in plan.originals) {
                val id = entry.id
                val manifest = LocalSaves.checked(assets, id)
                val filePath = "$id/manifest.json"
                val local = File(assets, filePath)
                val localDoc = if (local.isFile) parseJsonObjectFile(local) else JsonObject(emptyMap())
                if (local.isFile) copyVerified(local, File(previous, filePath), Metadata.sha256Hex(local), check)
                for (item in manifest.files) {
                    val source = payload(assets, id, item.file)
                    val relative = source.relativeTo(assets).path
                    val saved = File(previous, relative)
                    val staged = File(next, relative)
                    copyVerified(source, saved, item.sha256, check)
                    val replacement = changes[SaveKey(id, item.file)]
                    if (replacement == null) {
                        copyVerified(saved, staged, item.sha256, check)
                    } else {
                        val input = replacement.after
                        copyVerified(input.source, staged, input.sha256, check)
                        item.replacementTime = input.time?.seconds ?: 0
                        item.sha256 = input.sha256
                        item.size = staged.length()
                        item.header = Gfp5.patchSize(item.header.hexToBytes(), item.size).toHex()
                        switches[relative] = JsonPrimitive(true)
                    }
                }
                // Keep both downloader shapes and fields introduced by other versions.
                val key = id.toString()
                val oldEntry = localDoc[key] as? JsonObject
                val body = mergeEntry(oldEntry, manifest)
                val updated = LinkedHashMap(localDoc)
                updated["entry_id"] = JsonPrimitive(id)
                updated["files"] = mergeEntry(localDoc, manifest).getValue("files")
                updated[key] = body
                File(next, filePath).writeSynced(JsonObject(updated).toJsonText())
                rootDoc[key] = mergeEntry(rootDoc[key] as? JsonObject, manifest)
                if ((rootDoc["entry_id"] as? JsonPrimitive)?.content == key) {
                    rootDoc["files"] = mergeEntry(JsonObject(rootDoc), manifest).getValue("files")
                }
                switches[filePath] = JsonPrimitive(local.isFile)
            }
            File(next, root.name).writeSynced(JsonObject(rootDoc).toJsonText())
            switches[root.name] = JsonPrimitive(root.isFile)
            for (entry in plan.originals) {
                val old = LocalSaves.checked(previous, entry.id)
                val staged = LocalSaves.checked(next, entry.id)
                for (item in old.files) {
                    val expected = changes[SaveKey(entry.id, item.file)]?.after?.sha256 ?: item.sha256
                    if (staged.files.single { it.file == item.file }.sha256 != expected) throw DtException("Staged files changed")
                }
            }
            check()
            history.mkdirs()
            File(txn, "switch.tmp").apply { writeSynced(JsonObject(switches).toJsonText()) }.moveTo(File(txn, JOURNAL))
            for ((index, path) in switches.keys.withIndex()) {
                check()
                File(next, path).moveTo(File(assets, path))
                afterMove(index)
            }
            for (entry in plan.originals) LocalSaves.checked(assets, entry.id)
            check()
            txn.moveTo(committed)
        } catch (failure: Exception) {
            recover(assets)
            throw failure
        }
        // Only prune after a durable commit. Pinned copies are additional to the rolling three.
        File(committed, "next").deleteRecursively()
        backups(assets, plan.game).filterNot { it.pinned }.drop(KEEP).forEach { it.directory.deleteRecursively() }
        RecoveryCopy(plan.game, created, false, committed)
    }

    private fun mergeEntry(old: JsonObject?, entry: EntryManifest): JsonObject {
        val original = old.orEmpty()
        val byName = (original["files"] as? JsonArray)?.filterIsInstance<JsonObject>()
            ?.associateBy { it.string("file") }.orEmpty()
        val files = entry.files.map { item ->
            JsonObject(byName[item.file].orEmpty() + item.toJsonObject())
        }
        return JsonObject(original + entry.toEntryJsonObject() + ("files" to JsonArray(files)))
    }

    internal fun recover(assets: File) {
        val txn = File(assets, PENDING)
        if (!txn.exists()) return
        val journal = File(txn, JOURNAL)
        if (journal.exists()) {
            // Free unswitched copies before restoring, even after an out-of-space interruption.
            File(txn, "next").deleteRecursively()
            for ((path, existed) in parseJsonObjectFile(journal)) {
                val parts = path.split('/')
                if (!parts.all(::validLeaf) || parts.size > 2 || parts.size == 2 && parts[0].toLongOrNull() == null) {
                    throw DtException("Invalid recovery record")
                }
                val target = File(assets, path)
                val previous = File(File(txn, ORIGINAL), path)
                if (target.canonicalFile != File(assets.canonicalFile, path)) throw DtException("Invalid recovery target")
                if (existed == JsonPrimitive(true)) {
                    val temp = File(txn, "restore.tmp")
                    copyVerified(previous, temp, Metadata.sha256Hex(previous))
                    temp.moveTo(target)
                } else {
                    if (parts.last() != "manifest.json") throw DtException("Invalid recovery target")
                    Files.deleteIfExists(target.toPath())
                }
            }
            Files.delete(journal.toPath())
        }
        if (!txn.deleteRecursively()) throw DtException("Cannot clear interrupted transaction")
    }
}

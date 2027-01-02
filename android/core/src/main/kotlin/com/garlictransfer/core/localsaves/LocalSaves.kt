package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.metadata.EntryManifest
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.SqlDb
import com.garlictransfer.core.metadata.parseEntryManifest
import com.garlictransfer.core.metadata.parseJsonObjectFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class SaveKey(val entryId: Long, val file: String)

data class Game(val owner: String, val title: String) {
    fun expectedEntries(catalog: List<SaveEntry>): Set<Long> = catalog.filter {
        it.kind == EntryKind.SAVE && it.owner.equals(owner, true) && it.title.equals(title, true)
    }.map { it.id }.toSet()

    companion object {
        /** The per-user save table can still list a game when its directory entries are missing. */
        fun revisions(db: SqlDb): Map<Game, String> {
            val columns = db.query("PRAGMA table_info(users_savedata_tbl)") { it.getString(1)?.lowercase() }.toSet()
            if ("user_id" !in columns || "title_id" !in columns) return emptyMap()
            val size = if ("size" in columns) "size" else "NULL"
            val modified = if ("last_modified_time" in columns) "last_modified_time" else "NULL"
            return db.query("SELECT user_id, title_id, $size, $modified FROM users_savedata_tbl") { row ->
                val game = Game(row.getLong(0).toString(16).padStart(8, '0'), row.getString(1).orEmpty().uppercase())
                game to "${row.getString(2)}/${row.getString(3)}"
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.sorted().joinToString() }
        }
    }
}

data class LocalFile(
    val file: String,
    val path: String,
    val size: Long,
    val sha256: String,
    val format: SaveFormat = SaveFormat.UNKNOWN,
    val slot: SlotKind? = null,
    val time: SaveTime? = null,
) {
    val isProtected: Boolean get() = slot == SlotKind.PLAYER || slot == SlotKind.SETTINGS
}

data class LocalEntry(
    val id: Long,
    val title: String,
    val owner: String,
    val files: List<LocalFile>,
    val downloadedRevision: String? = null,
) {
    val game get() = Game(owner, title)
    val complete get() = files.isNotEmpty() && files.none { it.format == SaveFormat.INCOMPLETE }
    val keys get() = files.map { SaveKey(id, it.file) }
}

internal fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun validLeaf(name: String) = name.isNotBlank() && name != "." && name != ".." &&
    name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() } &&
    name.toByteArray().size <= 255

internal fun payload(assets: File, id: Long, name: String): File {
    if (!validLeaf(name) || name.equals("manifest.json", true) || name.equals("metadata.db", true)) throw DtException("Invalid payload name: $name")
    val file = File(assets, "$id/$name").takeIf { it.isFile } ?: File(assets, name)
    if (Files.isSymbolicLink(File(assets, id.toString()).toPath()) || Files.isSymbolicLink(file.toPath())) {
        throw DtException("Missing or linked payload: $name")
    }
    if (!file.isFile || file.canonicalFile != File(assets.canonicalFile, file.relativeTo(assets).path)) {
        throw DtException("Missing or linked payload: $name")
    }
    return file
}

/** A profile has one root manifest. Downloads and snapshot preparation use the same lock. */
object LocalSaves {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    fun <T> locked(assets: File, action: () -> T): T {
        val lock = locks.computeIfAbsent(assets.canonicalPath) { ReentrantLock() }
        return lock.withLock {
            if (lock.holdCount == 1) SaveReplacements.recover(assets)
            action()
        }
    }

    fun inventory(assets: File, allowEmpty: Boolean = false): List<LocalEntry> = locked(assets) {
        val root = File(assets, "manifest.json").takeIf(File::isFile)?.let {
            runCatching { parseJsonObjectFile(it) }.getOrNull()
        }
        val ids = sortedSetOf<Long>()
        root?.keys?.mapNotNullTo(ids) { key -> key.toLongOrNull()?.takeIf { it >= 0 } }
        assets.listFiles()?.forEach { child ->
            if (child.name.all(Char::isDigit) && child.isDirectory && !Files.isSymbolicLink(child.toPath()) && File(child, "manifest.json").isFile) {
                child.name.toLongOrNull()?.let { ids.add(it) }
            }
        }
        if (!allowEmpty && ids.isEmpty()) throw DtException("no downloaded saves were found under $assets")
        // A broken entry must not hide the other games in the profile.
        ids.mapNotNull { id ->
            val raw = runCatching { entryObject(assets, id, root) }.getOrNull() ?: return@mapNotNull null
            val records = (raw["files"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            val paths = records.mapNotNull { it.string("path") }
            val title = runCatching { Metadata.inferTitleId(paths) }.getOrNull() ?: return@mapNotNull null
            val owner = paths.first().trim('/').split('/').getOrNull(2)?.lowercase() ?: return@mapNotNull null
            val files = try {
                val manifest = checked(assets, id, raw)
                manifest.files.map { item ->
                    val file = payload(assets, id, item.file)
                    LocalFile(item.file, item.path, item.size, item.sha256, SaveInfo.format(file),
                        SaveInfo.slot(title, item.file), item.displayTime())
                }
            } catch (_: Exception) {
                records.map { item ->
                    LocalFile(item.string("file").orEmpty(), item.string("path").orEmpty(),
                        (item["size"] as? JsonPrimitive)?.longOrNull ?: 0L, item.string("sha256").orEmpty(),
                        SaveFormat.INCOMPLETE)
                }
            }
            LocalEntry(id, title, owner, files, downloadedRevision(assets, id))
        }
    }

    // This field stays in the private per-entry manifest, outside the upload payload.
    internal fun downloadedRevision(assets: File, id: Long): String? {
        val local = File(assets, "$id/manifest.json")
        if (!local.isFile) return null
        return runCatching { parseJsonObjectFile(local).string("downloaded_revision") }.getOrNull()
    }

    private fun entryObject(assets: File, id: Long, root: JsonObject?): JsonObject {
        (root?.get(id.toString()) as? JsonObject)?.let { return it }
        val doc = parseJsonObjectFile(File(assets, "$id/manifest.json"))
        return doc[id.toString()] as? JsonObject ?: doc
    }

    /** Validation for library operations is stricter than the legacy metadata refresh API. */
    internal fun checked(assets: File, id: Long, raw: JsonObject? = null): EntryManifest {
        val doc = raw ?: entryObject(assets, id, File(assets, "manifest.json").takeIf { it.exists() }?.let(::parseJsonObjectFile))
        val recorded = doc["files"] as? JsonArray ?: throw DtException("Missing payload list for $id")
        val local = File(assets, "$id/manifest.json")
        if (local.isFile && File(assets, "manifest.json").isFile) {
            val detail = parseEntryManifest(id, local.readText())
            val index = parseEntryManifest(id, doc.toString())
            if (detail != index) throw DtException("The two manifests disagree for entry $id")
        }
        val names = hashSetOf<String>()
        var game: Game? = null
        for (record in recorded) {
            val item = record as? JsonObject ?: throw DtException("Invalid payload in $id")
            val name = item.string("file").orEmpty()
            val path = item.string("path").orEmpty()
            val identity = saveGame(path, name)
            if (!names.add(name.lowercase()) || game != null && game != identity) {
                throw DtException("Duplicate file or mixed users and games in $id")
            }
            game = identity
            payload(assets, id, name)
        }
        val entry = Metadata.loadManifest(assets, id).second
        entry.files.zip(recorded).forEach { (item, record) ->
            val original = record as JsonObject
            val hash = original.string("sha256")
            if ((hash?.length == 64 && !hash.equals(item.sha256, true)) ||
                ((original["size"] as? JsonPrimitive)?.longOrNull ?: item.size) != item.size
            ) throw DtException("Size or SHA-256 mismatch for ${item.file}")
        }
        return entry
    }

    internal fun saveGame(path: String, name: String): Game {
        val parts = path.removePrefix("/").split('/')
        if (parts.size < 6 || parts[0] != "user" || parts[1] != "home" ||
            !parts[2].matches(Regex("[0-9a-fA-F]{8}")) || parts[3] !in listOf("savedata_prospero", "savedata") ||
            parts.last() != name || !parts.all(::validLeaf)
        ) throw DtException("Invalid save path: $path")
        return Game(parts[2].lowercase(), Metadata.inferTitleId(listOf(path)))
    }

    fun export(assets: File, entryId: Long, filename: String, destinationDir: File): File = locked(assets) {
        val sourceFile = selectedFile(assets, entryId, filename)
        if (!destinationDir.isDirectory) throw DtException("select an existing export directory")
        val target = File(destinationDir, sourceFile.name)
        if (sourceFile.canonicalFile == target.canonicalFile) {
            throw DtException("the export destination is the same as the source file")
        }
        sourceFile.copyTo(target, overwrite = true)
    }

    /** Keep the explicit one-file operation on the same backup and recovery path as multi-select. */
    fun import(assets: File, entryId: Long, filename: String, source: File): LocalEntry = locked(assets) {
        val target = selectedFile(assets, entryId, filename)
        if (!source.isFile || source.length() <= 0) throw DtException("the import image is missing or empty")
        if (source.canonicalFile == target.canonicalFile) {
            throw DtException("the import source and destination are the same file")
        }
        val key = SaveKey(entryId, filename)
        val plan = SaveReplacements.single(assets, key, source)
        SaveReplacements.commit(assets, plan, includeProtected = true)
        inventory(assets).single { it.id == entryId }
    }

    private fun selectedFile(assets: File, id: Long, filename: String): File {
        if (checked(assets, id).files.none { it.file == filename }) {
            throw DtException("save file $filename is not present in entry $id")
        }
        return payload(assets, id, filename)
    }
}

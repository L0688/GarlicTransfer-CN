package com.garlictransfer.core.localsaves

import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.parseJsonObjectFile
import kotlinx.serialization.json.JsonObject
import com.garlictransfer.core.util.toHex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.UUID

/** A batch is independent of console profiles. Its label is for display only. */
data class ImportedSave internal constructor(
    val id: String,
    val name: String,
    val created: Long,
    val bytes: Long,
    val count: Int,
    val titles: String,
    val formats: Set<SaveFormat>,
    internal val checksum: String,
)

/** Only complete batches are visible. The staging directory and library share a private filesystem. */
class SaveImports(private val library: File) {
    private fun directory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        val dir = File(library, id)
        if (Files.isSymbolicLink(dir.toPath())) throw SaveException(SaveIssue.DAMAGED)
        return dir
    }

    fun list(): List<ImportedSave> = library.listFiles().orEmpty().mapNotNull { dir ->
        if (!dir.isDirectory || runCatching { directory(dir.name) }.getOrNull() != dir) return@mapNotNull null
        try {
            val index = File(dir, "import.json")
            if (Files.isSymbolicLink(index.toPath()) || index.length() !in 2..65536) throw SaveException(SaveIssue.DAMAGED)
            val doc = parseJsonObjectFile(index)
            fun field(key: String) = requireNotNull(doc.string(key))
            ImportedSave(dir.name, field("name"), field("created").toLong(), field("bytes").toLong(),
                field("count").toInt(), field("titles"), field("formats").split(',').map { SaveFormat.valueOf(it) }.toSet(),
                field("checksum"))
        } catch (_: Exception) {
            // Keep a damaged batch visible and removable without hiding the other imports.
            ImportedSave(dir.name, dir.name, dir.lastModified(), 0, 0, "", setOf(SaveFormat.INCOMPLETE), "")
        }
    }.sortedByDescending { it.created }

    fun save(inbox: SaveInbox, label: String, check: () -> Unit = {}): ImportedSave =
        publish(inbox, label, requireNotNull(inbox.preview), check)

    private fun publish(inbox: SaveInbox, label: String, inputs: List<IncomingSave>, check: () -> Unit): ImportedSave {
        require(inbox.hashes.isNotEmpty() && inbox.originals.isDirectory)
        val batch = ImportedSave(
            UUID.randomUUID().toString(), label.take(512), System.currentTimeMillis(),
            inbox.hashes.keys.sumOf { File(inbox.originals, it).length() }, inputs.size,
            inputs.mapNotNull { it.title }.distinct().joinToString(limit = 4),
            inputs.map { it.format }.toSet(), checksum(inbox.hashes, inbox.bundle),
        )
        verify(inbox.originals, batch, check)
        val index = buildJsonObject {
            put("name", batch.name)
            put("created", batch.created)
            put("bytes", batch.bytes)
            put("count", batch.count)
            put("titles", batch.titles)
            put("formats", batch.formats.joinToString(",") { it.name })
            put("checksum", batch.checksum)
        }
        File(inbox.bundle, "import.json").writeSynced(index.toString())
        library.mkdirs()
        check()
        Files.move(inbox.bundle.toPath(), directory(batch.id).toPath(), ATOMIC_MOVE)
        return batch
    }

    /** Selected members are independent copies, never the entire ZIP. Only this app creates bindings. */
    fun saveFiles(inputs: List<IncomingSave>, label: String, scratch: File, check: () -> Unit = {}): ImportedSave {
        require(inputs.isNotEmpty())
        return SaveInbox(scratch, check = check).use { box ->
            val bindings = buildJsonObject {
                for ((path, file) in selectedPaths(inputs)) {
                    check()
                    box.addVerified(path, file)
                    put(path, buildJsonObject {
                        put("path", file.relativePath)
                        file.archive?.let { put("archive", it) }
                        file.title?.let { put("title", it) }
                        file.owner?.let { put("owner", it) }
                        file.originProfile?.let { put("profile", it) }
                        file.entryId?.let { put("entry", it) }
                        file.consolePath?.let { put("console", it) }
                        file.time?.let { put("seconds", it.seconds); put("source", it.source.name) }
                        file.workspace?.let { put("workspace", it) }
                        file.imageName?.let { put("imageName", it) }
                    })
                }
            }
            val restored = restoreBindings(box.inspect(), bindings)
            File(box.bundle, "bindings.json").writeSynced(bindings.toString())
            publish(box, label, restored, check)
        }
    }

    private fun restoreBindings(inputs: List<IncomingSave>, bindings: JsonObject): List<IncomingSave> {
        if (inputs.size != bindings.size) throw SaveException(SaveIssue.DAMAGED)
        return inputs.map { file ->
            val record = bindings[file.relativePath] as? JsonObject ?: throw SaveException(SaveIssue.DAMAGED)
            val workspace = record.string("workspace")
            val title = record.string("title")
            if (file.title != null && title != null && file.title != title) throw SaveException(SaveIssue.IDENTITY)
            val time = record.string("seconds")?.let {
                SaveTime(it.toLong(), TimeSource.valueOf(record.string("source")!!))
            }
            file.copy(relativePath = record.string("path")!!, title = title ?: file.title, owner = record.string("owner"),
                archive = record.string("archive"), workspace = workspace, imageName = record.string("imageName") ?: file.imageName,
                originProfile = record.string("profile"),
                entryId = record.string("entry")?.toLong(), consolePath = record.string("console"), time = time ?: file.time,
                format = if (workspace != null && file.readable == null) SaveFormat.INCOMPLETE else file.format)
        }
    }

    /** Re-run the same format, identity and archive checks. Only ZIP expansions require scratch space. */
    fun open(batch: ImportedSave, inbox: SaveInbox, check: () -> Unit = {}): List<IncomingSave> {
        val originals = File(directory(batch.id), "input")
        val files = verify(originals, batch, check)
        val inputs = inbox.inspectStored(originals, files)
        val bindings = File(originals.parentFile, "bindings.json")
        return if (bindings.isFile) restoreBindings(inputs, parseJsonObjectFile(bindings)) else inputs
    }

    fun originals(batch: ImportedSave, check: () -> Unit = {}): File =
        File(directory(batch.id), "input").also { verify(it, batch, check) }

    /** Remove only the selected private copy. A killed process leaves cleanup to scratch recovery. */
    fun remove(batch: ImportedSave, scratch: File) {
        val trash = File(scratch, "removed-${UUID.randomUUID()}")
        Files.move(directory(batch.id).toPath(), trash.toPath(), ATOMIC_MOVE)
        Files.walk(trash.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    // Protect the complete set of relative names and original bytes, including ZIPs and sidecars.
    private fun checksum(hashes: Map<String, String>, bundle: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        for ((name, sha) in hashes.toSortedMap()) {
            hash.update(name.toByteArray())
            hash.update(0.toByte())
            hash.update(sha.toByteArray())
        }
        val bindings = File(bundle, "bindings.json")
        if (Files.isSymbolicLink(bindings.toPath())) throw SaveException(SaveIssue.DAMAGED)
        if (bindings.exists()) {
            if (!bindings.isFile || bindings.length() !in 2L..(32L * 1024 * 1024)) throw SaveException(SaveIssue.DAMAGED)
            hash.update(0.toByte())
            hash.update(Metadata.sha256Hex(bindings).toByteArray())
        }
        return hash.digest().toHex()
    }

    private fun verify(input: File, batch: ImportedSave, check: () -> Unit): Int {
        if (!input.isDirectory || batch.checksum.isEmpty()) throw SaveException(SaveIssue.DAMAGED)
        val hashes = mutableMapOf<String, String>()
        val buffer = ByteArray(128 * 1024)
        var bytes = 0L
        val root = input.toPath()
        Files.walk(root, 16).use { paths ->
            paths.forEach { path ->
                check()
                if (Files.isSymbolicLink(path)) throw SaveException(SaveIssue.DAMAGED)
                val file = path.toFile()
                if (file.isDirectory) {
                    if (path.nameCount - root.nameCount >= 16) throw SaveException(SaveIssue.DAMAGED)
                } else {
                    if (!file.isFile || hashes.size >= 4096) throw SaveException(SaveIssue.DAMAGED)
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { stream ->
                        while (true) {
                            check()
                            val n = stream.read(buffer)
                            if (n < 0) break
                            bytes += n
                            if (bytes > batch.bytes) throw SaveException(SaveIssue.DAMAGED)
                            digest.update(buffer, 0, n)
                        }
                    }
                    hashes[file.relativeTo(input).invariantSeparatorsPath] = digest.digest().toHex()
                }
            }
        }
        if (bytes != batch.bytes || checksum(hashes, input.parentFile!!) != batch.checksum) throw SaveException(SaveIssue.DAMAGED)
        return hashes.size
    }
}

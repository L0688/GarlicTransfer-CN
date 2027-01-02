package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.parseEntryManifest
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.toHex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Stages originals and ZIP expansions separately. Only the originals can be
 * published to the import library. Closing an inbox always discards its scratch data.
 */
class SaveInbox(
    cache: File,
    private val maxBytes: Long = 8L * 1024 * 1024 * 1024,
    private val maxItems: Int = 4096,
    private val check: () -> Unit = {},
) : AutoCloseable {
    private val root = Files.createTempDirectory(cache.toPath(), "incoming-").toFile()
    internal val bundle = File(root, "batch")
    internal val hashes = sortedMapOf<String, String>()
    private var content = File(bundle, "input").apply { mkdirs() }
    private val names = mutableSetOf<String>()
    private var sourceBytes = 0L
    private var unpackedBytes = 0L
    private var count = 0
    private var inspected = false
    internal var preview: List<IncomingSave>? = null
        private set

    // The staged tree is also available for a user-initiated copy of unknown or readable files.
    val originals: File get() = content

    override fun close() { root.deleteRecursively() }

    fun add(path: String, input: InputStream) {
        require(!inspected)
        val file = reserve(content, path, names)
        val digest = MessageDigest.getInstance("SHA-256")
        copy(DigestInputStream(input, digest), file, extracting = false)
        hashes[path] = digest.digest().toHex()
    }

    fun addVerified(path: String, file: IncomingSave) {
        file.source.inputStream().use { add(path, it) }
        if (hashes[path] != file.sha256) throw SaveException(SaveIssue.CHANGED, path)
    }

    private fun reserve(dir: File, name: String, seen: MutableSet<String>): File {
        val parts = name.split('/')
        if (parts.size > 16 || parts.any { !validLeaf(it) } || name.toByteArray().size > 2048) {
            throw SaveException(SaveIssue.ARCHIVE, name)
        }
        if (++count > maxItems) throw SaveException(SaveIssue.LIMIT)
        if (!seen.add(Normalizer.normalize(name, Normalizer.Form.NFC).lowercase())) {
            throw SaveException(SaveIssue.DUPLICATE, name)
        }
        return File(dir, name)
    }

    private fun copy(input: InputStream, file: File, extracting: Boolean): Long {
        check()
        file.parentFile?.mkdirs()
        if (!file.createNewFile()) throw DtException("Duplicate input path: ${file.name}")
        val crc = CRC32()
        file.outputStream().use { output ->
            val buffer = ByteArray(128 * 1024)
            var remaining = 0L
            while (true) {
                check()
                val n = input.read(buffer)
                if (n == -1) break
                if (extracting) unpackedBytes += n else sourceBytes += n
                if (sourceBytes > maxBytes + 16L * 1024 * 1024 || unpackedBytes > maxBytes) {
                    throw SaveException(SaveIssue.LIMIT)
                }
                if (remaining < n) {
                    remaining = root.usableSpace - 1024 * 1024
                    if (remaining < n) throw SaveException(SaveIssue.SPACE)
                }
                remaining -= n
                if (extracting) crc.update(buffer, 0, n)
                output.write(buffer, 0, n)
            }
            if (!extracting) output.fd.sync()
        }
        return crc.value
    }

    /** Already verified, immutable originals. Unzip in this inbox, never in the stored batch. */
    internal fun inspectStored(dir: File, files: Int): List<IncomingSave> {
        require(!inspected && hashes.isEmpty())
        if (files !in 1..maxItems) throw SaveException(SaveIssue.LIMIT)
        content = dir
        count = files
        return inspect()
    }

    fun inspect(): List<IncomingSave> {
        require(!inspected)
        inspected = true
        val result = inspectTree(content, nested = false)
        if (result.isEmpty()) throw DtException("No save files found")
        preview = result
        return result
    }

    private fun inspectTree(dir: File, nested: Boolean): List<IncomingSave> {
        val paths = dir.walkTopDown().filter { it.isFile }.associateBy { it.relativeTo(dir).invariantSeparatorsPath }
        val remaining = LinkedHashMap(paths)
        val found = mutableListOf<IncomingSave>()
        for ((path, index) in paths.filterValues { it.name == INDEX }) {
            val doc = smallJson(index)
            val base = path.removeSuffix(INDEX)
            val expected = (doc["entries"] as? JsonArray)?.map { (it as JsonPrimitive).content }
                ?: throw SaveException(SaveIssue.DAMAGED)
            val present = paths.keys.filter { it.startsWith(base) && it != path }
                .map { it.removePrefix(base).substringBefore('/') }.toSet()
            if (expected.size != present.size || expected.toSet() != present) {
                throw SaveException(SaveIssue.DAMAGED)
            }
            remaining.remove(path)
        }
        for ((path, marker) in paths.filterValues { it.name == INFO }) {
            val base = path.removeSuffix(INFO)
            val manifest = remaining.remove(base + MANIFEST) ?: throw SaveException(SaveIssue.DAMAGED)
            remaining.remove(path)
            val payloads = remaining.filterKeys { it.startsWith(base + PAYLOAD) }
            if (remaining.keys.any { it.startsWith(base) && it !in payloads }) throw SaveException(SaveIssue.DAMAGED)
            val entry = backup(marker, manifest, payloads.mapKeys { it.key.removePrefix(base + PAYLOAD) })
            if (!nested) unpackedBytes += entry.sumOf { it.size }
            found += entry.map { it.copy(member = it.source.relativeTo(dir).invariantSeparatorsPath) }
            remaining.keys.removeAll(payloads.keys)
        }
        if (remaining.values.any { it.name == MANIFEST }) throw SaveException(SaveIssue.DAMAGED)

        val workspaces = remaining.filterKeys { it == "sce_sys/param.sfo" || it.endsWith("/sce_sys/param.sfo") }
            .mapKeys { it.key.removeSuffix("sce_sys/param.sfo") }
        if (workspaces.keys.any { outer -> workspaces.keys.any { inner -> inner != outer && inner.startsWith(outer) } }) {
            throw SaveException(SaveIssue.ARCHIVE)
        }
        for ((base, sfo) in workspaces) {
            val info = SaveInfo.readSfo(sfo) ?: throw DtException("Incomplete or invalid param.sfo")
            val members = remaining.filterKeys { it.startsWith(base) }
            if (members.isEmpty()) throw DtException("Overlapping workspaces")
            val imageName = members[base + "chives.json"]?.takeIf { it.length() in 2L..262144L }?.let {
                runCatching { smallJson(it).string("encrypted_name") }.getOrNull()?.takeIf(::validLeaf)
            }
            val complete = members.any { !it.key.startsWith(base + "sce_sys/") && it.value.length() > 0 }
            for ((path, file) in members) {
                if (isZip(file)) throw SaveException(SaveIssue.ARCHIVE)
                val hinted = titleHint(path)
                if (hinted != null && info.titleId != null && hinted != info.titleId.uppercase()) {
                    throw DtException("Workspace title differs from its folder")
                }
                val format = if (complete) SaveFormat.READABLE else SaveFormat.INCOMPLETE
                found += IncomingSave(file, path, format, file.length(), Metadata.sha256Hex(file),
                    info.titleId ?: hinted, time = info.seconds?.let { SaveTime(it, TimeSource.GAME) }, readable = info,
                    workspace = base, imageName = imageName)
                if (!nested) unpackedBytes += file.length()
                remaining.remove(path)
            }
        }
        for ((path, file) in remaining) {
            check()
            if (isZip(file)) {
                if (nested) throw SaveException(SaveIssue.ARCHIVE)
                val hint = titleHint(path)
                found += expand(file).map { input ->
                    if (hint != null && input.title != null && hint != input.title) throw DtException("Conflicting ZIP title")
                    input.copy(title = input.title ?: hint, archive = path)
                }
            } else {
                if (!nested) unpackedBytes += file.length()
                if (file.extension.lowercase() in listOf("rar", "7z")) throw SaveException(SaveIssue.ARCHIVE)
                val owner = path.split('/').dropLast(1).singleOrNull { it.matches(Regex("[0-9a-fA-F]{8}")) }
                found += IncomingSave.raw(file, path).copy(title = titleHint(path), owner = owner?.lowercase())
            }
        }
        if (unpackedBytes > maxBytes) throw SaveException(SaveIssue.LIMIT)
        return found
    }

    private fun titleHint(path: String): String? {
        val titles = Regex("(?:PPSA|CUSA)[0-9]{5}").findAll(path.uppercase()).map { it.value }.distinct().toList()
        if (titles.size > 1) throw DtException("Conflicting game IDs: $path")
        return titles.singleOrNull()
    }

    private fun isZip(file: File): Boolean {
        if (file.extension.equals("zip", true)) return true
        val magic = ByteArray(4)
        return file.inputStream().use { it.read(magic) == 4 } && magic.contentEquals(byteArrayOf(80, 75, 3, 4))
    }

    private fun expand(archive: File): List<IncomingSave> {
        checkZipDirectory(archive, maxItems - count)
        val dir = Files.createTempDirectory(root.toPath(), "expanded-").toFile()
        val seen = mutableSetOf<String>()
        ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence().map { item ->
                val out = reserve(dir, item.name.removeSuffix("/"), seen)
                if (item.size !in 0..maxBytes || item.isDirectory && item.size != 0L) {
                    throw SaveException(SaveIssue.ARCHIVE)
                }
                item to out
            }.toList()
            val total = entries.sumOf { it.first.size }
            if (unpackedBytes + total > maxBytes) throw SaveException(SaveIssue.LIMIT)
            requireSpace(dir, total + 1024 * 1024)
            for ((item, out) in entries) {
                if (item.isDirectory) continue
                val crc = zip.getInputStream(item).use { copy(it, out, extracting = true) }
                if (crc != item.crc || out.length() != item.size) throw SaveException(SaveIssue.DAMAGED, item.name)
                if (isZip(out)) throw SaveException(SaveIssue.ARCHIVE)
            }
        }
        return inspectTree(dir, nested = true)
    }

    private fun smallJson(file: File): JsonObject {
        if (file.length() !in 2L..16777216L) throw SaveException(SaveIssue.DAMAGED)
        return parseJsonObjectFile(file)
    }

    private fun backup(info: File, manifest: File, payloads: Map<String, File>): List<IncomingSave> {
        val doc = smallJson(info)
        val title = doc.string("title_id")?.uppercase() ?: throw SaveException(SaveIssue.DAMAGED)
        val id = (doc["entry_id"] as? JsonPrimitive)?.longOrNull ?: throw SaveException(SaveIssue.DAMAGED)
        if (payloads.size.toLong() != (doc["file_count"] as? JsonPrimitive)?.longOrNull) {
            throw SaveException(SaveIssue.DAMAGED)
        }
        val entry = parseEntryManifest(id, smallJson(manifest).toString())
        if (entry.files.size != payloads.size || entry.files.map { it.file }.toSet() != payloads.keys) {
            throw SaveException(SaveIssue.DAMAGED)
        }
        val end = Gfp5.parse(entry.finalHeader.hexToBytes())
        if (!end.isFinal || end.fileId != id) throw SaveException(SaveIssue.DAMAGED)
        return entry.files.map { item ->
            check()
            val file = payloads.getValue(item.file)
            val identity = LocalSaves.saveGame(item.path, item.file)
            val header = Gfp5.parse(item.header.hexToBytes())
            if (identity.title != title || (doc.string("owner") ?: identity.owner).lowercase() != identity.owner ||
                header.fileId != id || header.isFinal || header.path != item.path || header.size != item.size ||
                file.length() != item.size || item.size <= 0 || !Metadata.sha256Hex(file).equals(item.sha256, true)
            ) throw SaveException(SaveIssue.DAMAGED, item.file)
            IncomingSave(file, item.file, SaveInfo.format(file), item.size, item.sha256.lowercase(), title, identity.owner,
                id, item.path, item.displayTime(), originProfile = doc.string("profile_key"))
        }
    }
}

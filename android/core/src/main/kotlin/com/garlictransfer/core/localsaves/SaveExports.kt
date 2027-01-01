package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.metadata.toEntryJsonObject
import com.garlictransfer.core.metadata.toJsonText
import com.garlictransfer.core.util.toHex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val INFO = "_export_info.json"
internal const val MANIFEST = "_export_manifest.json"
internal const val INDEX = "_backup_index.json"
internal const val PAYLOAD = "payload/"

internal fun profileKey(assets: File): String = MessageDigest.getInstance("SHA-256")
    .digest(assets.name.lowercase().toByteArray()).toHex()

data class BackupExport(val game: Game, val files: Int, val complete: Boolean, val folder: File)

/** One folder per game. Each entry ZIP is also a stand-alone poc/dt_export_zip.py archive. */
object SaveExports {
    fun export(
        assets: File,
        selection: Set<SaveKey>,
        catalog: List<SaveEntry>,
        destination: File,
        zip: Boolean,
        check: () -> Unit = {},
    ): BackupExport = LocalSaves.locked(assets) {
        val entries = LocalSaves.inventory(assets).filter { e -> e.keys.any { it in selection } }
        val game = entries.map { it.game }.distinct().singleOrNull()
            ?: throw DtException("Export one game and user per folder")
        if (entries.any { !it.complete } || !entries.flatMap { it.keys }.containsAll(selection)) {
            throw DtException("Missing selected files")
        }
        val expected = game.expectedEntries(catalog)
        val complete = expected == entries.map { it.id }.toSet() && entries.all { selection.containsAll(it.keys) }
        val bytes = entries.sumOf { e -> e.files.filter { SaveKey(e.id, it.file) in selection }.sumOf { it.size } }
        if (!destination.mkdirs()) throw DtException("Choose a new backup folder")
        try {
            requireSpace(destination, bytes + 1024 * 1024)
            val names = mutableListOf<String>()
            for (entry in entries) {
                check()
                val id = entry.id
                val original = LocalSaves.checked(assets, id)
                val files = original.files.filter { SaveKey(id, it.file) in selection }
                val marker = buildJsonObject {
                    put("title_id", game.title)
                    put("entry_id", id)
                    put("file_count", files.size)
                    put("owner", game.owner)
                    put("profile_key", profileKey(assets))
                    put("complete_game", complete)
                }.toJsonText()
                val manifest = original.copy(files = files.toMutableList()).toEntryJsonObject().toJsonText()
                val name = if (zip) "${game.title}-$id.zip" else id.toString()
                names += name
                val target = File(destination, name)
                val archive = if (zip) ZipOutputStream(target.outputStream().buffered()).apply {
                    setLevel(Deflater.NO_COMPRESSION)
                } else null

                archive.use { stream ->
                    fun write(path: String, block: (OutputStream) -> Unit) {
                        if (stream != null) {
                            stream.putNextEntry(ZipEntry(path))
                            block(stream)
                            stream.closeEntry()
                        } else {
                            val output = File(target, path)
                            output.parentFile?.mkdirs()
                            output.outputStream().use(block)
                        }
                    }
                    write(INFO) { it.write(marker.toByteArray()) }
                    write(MANIFEST) { it.write(manifest.toByteArray()) }
                    for (item in files) {
                        val file = payload(assets, id, item.file)
                        write(PAYLOAD + item.file) { output ->
                            file.inputStream().use { input ->
                                if (transfer(input, output, check) != item.sha256) throw DtException("Source changed: ${item.file}")
                            }
                        }
                    }
                }
            }
            // Write the index last so an interrupted copy is never advertised as complete.
            File(destination, INDEX).writeSynced(buildJsonObject {
                put("version", 1)
                put("owner", game.owner)
                put("title_id", game.title)
                put("profile_key", profileKey(assets))
                put("complete", complete)
                put("file_count", selection.size)
                put("entries", JsonArray(names.map { JsonPrimitive(it) }))
                put("expected_ids", JsonArray(expected.sorted().map { JsonPrimitive(it) }))
            }.toJsonText())
            BackupExport(game, selection.size, complete, destination)
        } catch (e: Exception) {
            destination.deleteRecursively()
            throw e
        }
    }

    private fun transfer(input: InputStream, output: OutputStream, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) return digest.digest().toHex()
            output.write(buffer, 0, n)
            digest.update(buffer, 0, n)
        }
    }
}

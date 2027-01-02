package com.garlictransfer.core.processing

import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.SaveException
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveIssue
import com.garlictransfer.core.localsaves.copyVerified
import com.garlictransfer.core.localsaves.requireSpace
import com.garlictransfer.core.localsaves.selectedFiles
import com.garlictransfer.core.localsaves.string
import com.garlictransfer.core.localsaves.validLeaf
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.util.toHex
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class SaveOperation { DECRYPT, ENCRYPT }
enum class ProcessingStep { PREPARE, SEND, QUEUED, RUNNING, DOWNLOAD, VERIFY }
enum class ProcessingIssue { AUTH, ADDRESS, IMAGE, WORKSPACE, RESPONSE, FAILED, TIMEOUT, NETWORK }
class ProcessingException(val issue: ProcessingIssue, val status: Int? = null) : Exception(issue.name)

private val ps5Title = Regex("PPSA[0-9]{5}")
private fun incomplete(): Nothing = throw ProcessingException(ProcessingIssue.WORKSPACE)

/** The exact set shown at confirmation. One job is one PS5 image or one complete, unchanged-account workspace. */
class SaveJob private constructor(
    val operation: SaveOperation,
    val files: List<IncomingSave>,
    val label: String,
    private val imageName: String?,
) {
    companion object {
        fun plan(operation: SaveOperation, inputs: List<IncomingSave>, tokens: Set<String>): List<SaveJob> {
            val selected = inputs.selectedFiles(tokens)
            if (operation == SaveOperation.DECRYPT) return selected.map { file ->
                if (!file.canUpload || file.title?.matches(ps5Title) == false || !validLeaf(file.filename)) {
                    throw ProcessingException(ProcessingIssue.IMAGE)
                }
                SaveJob(operation, listOf(file), file.displayPath, file.filename)
            }
            val workspaces = inputs.groupBy { it.archive to it.workspace }
            return selected.map { it.archive to it.workspace }.distinct().map { key ->
                if (key.second == null) incomplete()
                val files = workspaces.getValue(key)
                val name = workspaceName(files)
                val label = listOfNotNull(key.first, key.second?.trimEnd('/')?.ifBlank { null }, name)
                    .joinToString(" › ").ifBlank { files.first().title.orEmpty() }
                SaveJob(operation, files, label, name)
            }
        }

        /** Reject incomplete folders, ambiguous identities and unrelated files returned by a worker. */
        private fun workspaceName(files: List<IncomingSave>): String? {
            val first = files.first()
            val base = first.workspace ?: incomplete()
            val info = first.readable ?: incomplete()
            val title = info.titleId ?: incomplete()
            if (!title.matches(ps5Title) || info.accountInFile == null || files.any {
                    it.format != SaveFormat.READABLE || it.archive != first.archive || it.workspace != base ||
                        it.readable != info || it.title != title || !it.relativePath.startsWith(base) ||
                        it.owner != first.owner || it.entryId != first.entryId || it.consolePath != first.consolePath ||
                        it.originProfile != first.originProfile || it.imageName != first.imageName
                }) incomplete()
            val contents = files.associateBy { it.relativePath.removePrefix(base) }
            if (contents.size != files.size || "sce_sys/param.sfo" !in contents ||
                (contents["sce_sys/keystone"]?.size ?: 0) <= 0 || contents.none { (path, file) ->
                    !path.startsWith("sce_sys/") && path !in setOf("chives.json", "PS5IMAGE", "PS5PARAM", "PS5KEY", "PS5PARAM_SIZE") &&
                        file.size > 0
                }) incomplete()
            val metadata = contents["chives.json"] ?: incomplete()
            if (metadata.size !in 2L..262144L) incomplete()
            val doc = try { parseJsonObjectFile(metadata.source) } catch (_: Exception) { incomplete() }
            if (doc.string("platform") != "PS5" || doc.string("title_id")?.let { it != title } == true) incomplete()
            val name = doc.string("encrypted_name")?.takeIf { it.isNotBlank() } ?: first.imageName
            if (name != null && (!validLeaf(name) || first.imageName != null && name != first.imageName)) {
                throw SaveException(SaveIssue.IDENTITY)
            }
            return name
        }
    }

    /** The caller provides an authenticated client only after explicit confirmation of this batch. */
    fun execute(
        client: GarlicSaves, library: SaveImports, scratch: File, resultLabel: String, check: () -> Unit,
        progress: (ProcessingStep) -> Unit,
    ): ImportedSave {
        check()
        progress(ProcessingStep.PREPARE)
        val temp = Files.createTempDirectory(scratch.toPath(), "process-").toFile()
        try {
            val first = files.first()
            requireSpace(temp, files.sumOf { it.size } + 1024 * 1024)
            val send = when {
                operation == SaveOperation.ENCRYPT -> pack(File(temp, "workspace.zip"), check)
                first.size > 64_000_000 -> pack(File(temp, "image.zip"), check)
                else -> File(temp, first.filename).also { copyVerified(first.source, it, first.sha256, check) }
            }
            check()
            SaveInbox(scratch, check = check).use { result ->
                client.run(operation, first.readable?.accountInFile, send, result, check, progress)
                check()
                progress(ProcessingStep.VERIFY)
                val checked = validate(result.inspect())
                return library.saveFiles(checked, resultLabel, scratch, check)
            }
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun pack(zip: File, check: () -> Unit): File {
        val buffer = ByteArray(128 * 1024)
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (file in files) {
                val name = file.workspace?.let { file.relativePath.removePrefix(it) } ?: file.filename
                if (!name.split('/').all(::validLeaf)) throw SaveException(SaveIssue.ARCHIVE)
                out.putNextEntry(ZipEntry(name))
                val digest = MessageDigest.getInstance("SHA-256")
                file.source.inputStream().use { input ->
                    while (true) {
                        check()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
                out.closeEntry()
                if (digest.digest().toHex() != file.sha256) throw SaveException(SaveIssue.CHANGED)
            }
        }
        return zip
    }

    private fun validate(output: List<IncomingSave>): List<IncomingSave> {
        val source = files.first()
        if (output.any { it.entryId != null || it.originProfile != null ||
                it.title != null && source.title != null && it.title != source.title ||
                it.owner != null && it.owner != source.owner }) throw SaveException(SaveIssue.IDENTITY)
        if (operation == SaveOperation.DECRYPT) {
            val name = workspaceName(output)
            if (name != null && name != source.filename) throw SaveException(SaveIssue.IDENTITY)
        } else {
            val image = output.singleOrNull()?.takeIf { it.canUpload } ?: throw SaveException(SaveIssue.FORMAT)
            if (imageName != null && image.filename != imageName) throw SaveException(SaveIssue.IDENTITY)
        }
        return output.map { file ->
            // Discard service wrappers, keep the source binding even across an edit and a later re-encryption.
            val path = if (operation == SaveOperation.ENCRYPT) file.filename else file.relativePath.removePrefix(file.workspace!!)
            file.copy(relativePath = path, member = path, archive = null,
                workspace = if (operation == SaveOperation.ENCRYPT) null else "", imageName = imageName,
                owner = source.owner, title = source.title ?: file.title, entryId = source.entryId,
                originProfile = source.originProfile, consolePath = source.consolePath, time = file.time ?: source.time)
        }
    }
}

package com.garlictransfer.android.ui.screens

import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.SaveException
import com.garlictransfer.core.localsaves.selectedPaths
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveIssue
import com.topjohnwu.superuser.nio.ExtendedFile
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

internal data class BrowserEntry(val file: File, val directory: Boolean, val size: Long)
internal data class SaveSelection(val items: List<File>, val folder: Boolean)

/** Normal files and authorized, read-only libsu inputs share the same checks. */
internal class SaveDocuments(private val privateDir: File, private val check: () -> Unit = {}) {
    private fun linked(file: File) =
        if (file is ExtendedFile) file.isSymlink else Files.isSymbolicLink(file.toPath())

    private fun checked(file: File) {
        check()
        if (linked(file)) throw SaveException(SaveIssue.ARCHIVE, file.name)
        if (!file.isAbsolute || file.canonicalFile.toPath().startsWith(privateDir.canonicalFile.toPath())) {
            throw AccessDeniedException(file.path)
        }
    }

    /** Never treat a denied directory as an empty directory. */
    fun entries(folder: File): List<BrowserEntry> {
        checked(folder)
        return (folder.listFiles() ?: throw AccessDeniedException(folder.path)).mapNotNull { item ->
            check()
            when {
                linked(item) -> null
                item.isDirectory -> BrowserEntry(item, true, 0)
                item.isFile -> BrowserEntry(item, false, item.length())
                else -> null
            }
        }.sortedWith(compareByDescending<BrowserEntry> { it.directory }.thenBy { it.file.name.lowercase() })
    }

    // Selecting a parent of the private staging directory would recursively copy the import into itself.
    fun canImportFolder(dir: File): Boolean =
        dir.isDirectory && !privateDir.canonicalFile.toPath().startsWith(dir.canonicalFile.toPath())

    fun read(inbox: SaveInbox, selection: SaveSelection) {
        val seen = hashSetOf<String>()
        var count = 0
        fun visit(file: File, path: String, depth: Int) {
            checked(file)
            if (depth > 16 || (depth > 0 && ++count > 4096)) throw SaveException(SaveIssue.LIMIT)
            if (file.isDirectory && selection.folder) {
                if (!seen.add(file.canonicalPath)) throw SaveException(SaveIssue.DUPLICATE, path)
                val children = file.listFiles() ?: throw AccessDeniedException(file.path)
                for (child in children) {
                    visit(child, if (path.isEmpty()) child.name else "$path/${child.name}", depth + 1)
                }
            } else {
                if (!file.isFile) throw AccessDeniedException(file.path)
                val size = file.length()
                val modified = file.lastModified()
                val stream = if (file is ExtendedFile) file.newInputStream()
                    else Files.newInputStream(file.toPath(), NOFOLLOW_LINKS)
                stream.use { inbox.add(path, it) }
                // A disconnected remote pipe can signal EOF instead of throwing.
                if (File(inbox.originals, path).length() != size || size != file.length() || modified != file.lastModified()) {
                    throw SaveException(SaveIssue.CHANGED, path)
                }
            }
        }
        if (selection.folder) {
            val dir = selection.items.single()
            if (!canImportFolder(dir)) throw AccessDeniedException(dir.path)
            val title = Regex("(?i)(?:PPSA|CUSA)[0-9]{5}").find(dir.name)?.value
            val owner = dir.name.takeIf { it.matches(Regex("[0-9a-fA-F]{8}")) }
            visit(dir, title ?: owner.orEmpty(), 0)
        } else {
            for (file in selection.items) visit(file, file.name, 1)
        }
    }

    /** A single selection exports just the file. A set keeps its relative paths under a new folder. */
    fun exportMembers(folder: File, selected: List<IncomingSave>, scratch: File) {
        require(selected.isNotEmpty())
        SaveInbox(scratch, check = check).use { box ->
            val single = selected.singleOrNull()
            if (single != null) {
                box.addVerified(single.filename, single)
                export(folder, File(box.originals, single.filename))
            } else {
                for ((path, file) in selectedPaths(selected)) box.addVerified(path, file)
                export(folder, box.originals, "GarlicTransfer-${System.currentTimeMillis()}")
            }
        }
    }

    /** Export only as the app user, with exclusive creation and no writes into the private library. */
    fun export(folder: File, source: File, label: String = source.name) {
        checked(folder)
        if (folder is ExtendedFile || !folder.isDirectory) throw AccessDeniedException(folder.path)
        val created = mutableListOf<File>()
        fun write(parent: File, input: File, name: String) {
            check()
            if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name || linked(input)) {
                throw SaveException(SaveIssue.ARCHIVE, name)
            }
            val child = File(parent, name)
            if (input.isDirectory) {
                Files.createDirectory(child.toPath())
                created.add(child)
                val files = input.listFiles() ?: throw IOException(input.path)
                files.sortedBy { it.name == "_backup_index.json" }.forEach { write(child, it, it.name) }
            } else {
                Files.newOutputStream(child.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
                    created.add(child)
                    input.inputStream().use { stream ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            check()
                            val n = stream.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
        }
        try {
            write(folder.canonicalFile, source, label)
        } catch (e: Exception) {
            created.asReversed().forEach { it.delete() }
            throw e
        }
    }
}

package com.garlictransfer.android.ui.screens

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import com.garlictransfer.android.R
import com.garlictransfer.core.localsaves.SaveInbox
import java.io.File

/** SAF never exposes a path to the save library. Every export creates a new document. */
internal class SaveDocuments(private val context: Context, private val check: () -> Unit) {
    private val resolver: ContentResolver = context.contentResolver

    private fun readFailure(): Nothing = error(context.getString(R.string.library_import_read_failed))
    private fun writeFailure(): Nothing = error(context.getString(R.string.library_export_write_failed))

    private fun name(uri: Uri): String =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: readFailure()

    private fun leaf(value: String): String {
        if (value.isBlank() || value == "." || value == ".." || '/' in value || '\\' in value) readFailure()
        return value
    }

    private fun add(inbox: SaveInbox, uri: Uri, path: String) {
        check()
        resolver.openInputStream(uri)?.use { inbox.add(path, it) } ?: readFailure()
    }

    fun documents(inbox: SaveInbox, files: List<Uri>) {
        files.forEach { add(inbox, it, leaf(name(it))) }
    }

    fun folder(inbox: SaveInbox, tree: Uri) {
        val visited = hashSetOf<String>()
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        fun visit(id: String, prefix: String, depth: Int) {
            check()
            if (depth > 16 || !visited.add(id) || visited.size > 4096) readFailure()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            resolver.query(children, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val child = cursor.getString(0) ?: readFailure()
                    val path = prefix + leaf(cursor.getString(1) ?: readFailure())
                    if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                        visit(child, "$path/", depth + 1)
                    } else {
                        add(inbox, DocumentsContract.buildDocumentUriUsingTree(tree, child), path)
                    }
                }
            } ?: readFailure()
        }
        val root = DocumentsContract.getTreeDocumentId(tree)
        // Preserve a game ID on the selected folder itself, even for a plain tree of images.
        val title = Regex("(?i)(?:PPSA|CUSA)[0-9]{5}").find(name(parent(tree)))?.value
        visit(root, title?.let { "$it/" }.orEmpty(), 0)
    }

    private fun parent(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    fun export(tree: Uri, source: File, label: String = source.name) {
        write(parent(tree), source, label, topLevel = true)
    }

    private fun write(parent: Uri, source: File, label: String, topLevel: Boolean) {
        check()
        val type = when {
            source.isDirectory -> Document.MIME_TYPE_DIR
            source.extension.equals("zip", true) -> "application/zip"
            else -> "application/octet-stream"
        }
        val created = DocumentsContract.createDocument(resolver, parent, type, label)
            ?: error(context.getString(R.string.library_export_create_failed))
        try {
            // Providers may append an extension or disambiguator. A changed inner name breaks the index.
            if (!topLevel && name(created) != label) writeFailure()
            if (source.isDirectory) {
                val files = source.listFiles() ?: writeFailure()
                files.sortedBy { it.name == "_backup_index.json" }.forEach {
                    write(created, it, it.name, topLevel = false)
                }
            } else {
                resolver.openOutputStream(created)?.use { output ->
                    source.inputStream().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            check()
                            val n = input.read(buffer)
                            if (n == -1) break
                            output.write(buffer, 0, n)
                        }
                    }
                } ?: writeFailure()
            }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw e
        }
    }
}

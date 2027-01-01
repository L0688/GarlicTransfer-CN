package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.SqlDbFactory
import com.garlictransfer.core.metadata.parseEntryManifest
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.toJson
import java.io.File
import java.nio.file.Files

/** All paths used by a transfer live in this private directory until the server stops. */
class UploadSnapshot private constructor(val assets: File) : AutoCloseable {
    val metadata = File(assets, "metadata.db")
    val manifest = File(assets, "manifest.json")

    override fun close() { assets.deleteRecursively() }

    fun verify(dbFactory: SqlDbFactory, owner: String, ids: Set<Long>) {
        if (!metadata.isFile || parseJsonObjectFile(manifest).keys != ids.map { it.toString() }.toSet()) {
            throw DtException("Snapshot manifest does not match the requested entries")
        }
        dbFactory.open(metadata).use { db ->
            val entries = Metadata.readInventory(db, ids).first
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
        ): UploadSnapshot = LocalSaves.locked(profile) {
            val source = File(profile, "metadata.db")
            if (!source.isFile || entryIds.isEmpty() || entryIds.distinct().size != entryIds.size) {
                throw DtException("Missing metadata or invalid upload selection")
            }
            val entries = entryIds.map { LocalSaves.checked(profile, it) }
            cache.mkdirs()
            requireSpace(cache, source.length() + entries.sumOf { e -> e.files.sumOf { it.size } } + 1024 * 1024)
            val snapshot = UploadSnapshot(Files.createTempDirectory(cache.toPath(), "send-").toFile())
            try {
                for (entry in entries) {
                    val dir = File(snapshot.assets, entry.entryId.toString())
                    for (item in entry.files) {
                        val from = payload(profile, entry.entryId, item.file)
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
    }
}

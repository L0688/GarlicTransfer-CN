package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.metadata.EXTERNAL_SAVE_ENTRY_ID
import com.garlictransfer.core.metadata.JdbcSqlDb
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.sourceDb
import com.garlictransfer.core.metadata.withDb
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class UploadSnapshotTest {
    @TempDir lateinit var root: File

    private fun library(): File {
        val assets = fixture(File(root, "profile"))
        fixture(assets, 22, listOf("second"))
        val dbFile = sourceDb(root, OWNER).copyTo(File(assets, "metadata.db"))
        withDb(dbFile) { db ->
            db.exec("DELETE FROM dir_entry_info_tbl")
            for (id in listOf(15, 22)) {
                db.update("INSERT INTO dir_entry_info_tbl VALUES (?, ?, 1, 3, 0, '', '', 4, 4, 4, 0)",
                    id, "/user/home/$OWNER/savedata_prospero/$GTA/")
            }
        }
        return assets
    }

    private val imports get() = SaveImports(File(root, "save-imports"))
    private fun imported(vararg names: String, title: String = GTA): ImportedSave = SaveInbox(root).use { box ->
        for ((n, name) in names.withIndex()) box.add("$title/$name", image(93 + n, 8192).inputStream())
        box.inspect()
        imports.save(box, "batch")
    }

    private fun selected(batch: ImportedSave, vararg names: String): Map<ImportedSave, Set<String>> = SaveInbox(root).use {
        val files = imports.open(batch, it)
        mapOf(batch to files.filter { file -> file.filename in names }.map { file -> file.token }.toSet())
    }

    @Test fun `a game known only in the savedata table is not a new game`() {
        val profile = File(root, "profile").apply { mkdir() }
        val source = sourceDb(root, OWNER).copyTo(File(profile, "metadata.db"))
        withDb(source) { db ->
            db.exec("DELETE FROM dir_entry_info_tbl")
            db.exec("DELETE FROM users_savedata_tbl")
            db.update("INSERT INTO users_savedata_tbl VALUES (?, ?, ?, 8192, 0, 1, 1, 0, 1700000000)",
                OWNER.toLong(16), GTA, GTA)
        }
        val selection = selected(imported(slots[1]), slots[1])
        val error = assertThrows(SaveException::class.java) {
            UploadSnapshot.prepareImported(JdbcSqlDb.Factory, profile, OWNER, "tester", GTA, imports, selection, root, true)
        }
        assertEquals(SaveIssue.MISSING, error.issue)
    }

    @Test fun `a newer save in the console directory blocks merging an older download of equal size`() {
        val assets = library()
        val source = File(assets, "metadata.db")
        val game = Game(OWNER, GTA)
        val revision = withDb(source) { db ->
            db.exec("DELETE FROM users_savedata_tbl")
            db.update("INSERT INTO users_savedata_tbl VALUES (?, ?, ?, 8192, 0, 1, 1, 0, 1700000000)",
                OWNER.toLong(16), GTA, GTA)
            Game.revisions(db).getValue(game)
        }
        val manifest = File(assets, "15/manifest.json")
        manifest.writeText(manifest.readText().replaceFirst("{", "{\"downloaded_revision\":\"$revision\","))
        assertEquals(revision, LocalSaves.inventory(assets).single { it.id == 15L }.downloadedRevision)
        val selection = selected(imported(slots[1]), slots[1])
        fun prepare() = UploadSnapshot.prepareImported(JdbcSqlDb.Factory, assets, OWNER, "tester", GTA, imports, selection, root, false)
        prepare().use { assertFalse(it.manifest.readText().contains("downloaded_revision")) }
        withDb(source) { it.update("UPDATE users_savedata_tbl SET last_modified_time = 1700000001") }
        assertEquals(SaveIssue.CHANGED, assertThrows(SaveException::class.java) { prepare() }.issue)
        assertThrows(SaveException::class.java) {
            UploadSnapshot.prepare(JdbcSqlDb.Factory, assets, OWNER, "tester", listOf(15L), root)
        }
    }

    @Test fun `snapshot rejects an account change even if the local ID is reused`() {
        val assets = library()
        val source = File(assets, "metadata.db")
        val target = withDb(source) { db ->
            db.update("UPDATE user_info_tbl SET uuid = 'aaaaaaaaaaaaaaaa'")
            Metadata.readUsers(db).single()
        }
        UploadSnapshot.prepare(JdbcSqlDb.Factory, assets, OWNER, target.name, listOf(15L), root).use { snapshot ->
            snapshot.checkDestination(JdbcSqlDb.Factory, assets, target)
            withDb(source) { it.update("UPDATE user_info_tbl SET uuid = 'bbbbbbbbbbbbbbbb'") }
            assertThrows(SaveException::class.java) { snapshot.checkDestination(JdbcSqlDb.Factory, assets, target) }
            val next = withDb(source) { Metadata.readUsers(it).single() }
            assertThrows(SaveException::class.java) { snapshot.checkDestination(JdbcSqlDb.Factory, assets, next) }
        }
    }

    @Test fun `file checks work before preparing metadata and detect damaged downloads`() {
        val assets = fixture(File(root, "standalone"))
        val files = SaveChecks.downloaded(assets, setOf(15L))
        assertEquals(18, files.size)
        assertEquals(64, files.first().sha256.length)
        assertFalse(File(assets, "metadata.db").exists())
        File(assets, "15/${slots.first()}").writeBytes(image(97))
        assertThrows(DtException::class.java) { SaveChecks.downloaded(assets, setOf(15L)) }
    }

    @Test fun `import selection merges one slot only in a complete independent upload snapshot`() {
        val assets = library()
        val original = File(assets, "manifest.json").readBytes()
        val selected = selected(imported(slots[1], slots[3], slots[17]), slots[3])
        UploadSnapshot.prepareImported(JdbcSqlDb.Factory, assets, OWNER, "tester", GTA, imports, selected, root, false).use {
            assertEquals(setOf(15L, 22L), it.entryIds)
            assertEquals(19, it.fileCount)
            it.verify(JdbcSqlDb.Factory, OWNER, it.entryIds)
            slots.forEachIndexed { i, name ->
                assertArrayEquals(if (i == 3) image(94, 8192) else image(i), File(it.assets, "15/$name").readBytes())
                assertArrayEquals(image(i), File(assets, "15/$name").readBytes())
            }
            assertArrayEquals(image(0), File(it.assets, "22/second").readBytes())
        }
        assertArrayEquals(original, File(assets, "manifest.json").readBytes())
        assertTrue(SaveReplacements.backups(assets, Game(OWNER, GTA)).isEmpty())
    }

    @Test fun `external image upload works without a download and includes only checked members`() {
        val batch = imported(slots[0], slots[1], slots[2])
        val selected = selected(batch, slots[1])
        val profile = File(root, "empty").apply { mkdir() }
        val metadata = sourceDb(root, OWNER).copyTo(File(profile, "metadata.db"))
        withDb(metadata) { it.exec("DELETE FROM dir_entry_info_tbl") }
        for (host in listOf(profile, null)) {
            UploadSnapshot.prepareImported(JdbcSqlDb.Factory, host, OWNER, "tester", GTA, imports, selected, root, true).use {
                assertEquals(setOf(EXTERNAL_SAVE_ENTRY_ID), it.entryIds)
                assertEquals(1, it.fileCount)
                assertEquals(slots[1], LocalSaves.checked(it.assets, EXTERNAL_SAVE_ENTRY_ID).files.single().file)
                assertArrayEquals(image(94, 8192), File(it.assets, "$EXTERNAL_SAVE_ENTRY_ID/${slots[1]}").readBytes())
                it.verify(JdbcSqlDb.Factory, OWNER, it.entryIds)
            }
        }
        assertFalse(File(profile, "manifest.json").exists())
    }

    @Test fun `missing console entries wrong identities protected slots and stale selections fail closed`() {
        val assets = library()
        val batch = imported(slots[3], slots[16])
        val selected = selected(batch, slots[3])
        val protected = selected(batch, slots[16])
        fun snapshot(
            source: File?, files: Map<ImportedSave, Set<String>>, allow: Boolean = false, title: String = GTA,
        ) = UploadSnapshot.prepareImported(JdbcSqlDb.Factory, source, OWNER, "tester", title, imports, files, root, allow)
        assertThrows(SaveException::class.java) { snapshot(null, selected) }
        assertThrows(SaveException::class.java) { snapshot(assets, protected) }
        assertThrows(SaveException::class.java) { snapshot(assets, selected, true, "PPSA12345") }
        assertThrows(SaveException::class.java) { snapshot(null, mapOf(batch to setOf("stale")), true) }
        assertThrows(SaveException::class.java) { snapshot(null, protected, true) }
        File(assets, "22/second").delete()
        assertThrows(SaveException::class.java) { snapshot(assets, selected, true) }
        assertFalse(root.list().orEmpty().any { it.startsWith("send-") })
    }

    @Test fun `snapshot freezes every selected entry including unchanged slots and metadata`() {
        val assets = library()
        val originalDb = File(assets, "metadata.db").readBytes()
        val source = File(root, "slot").apply { writeBytes(image(90, 8192)) }
        LocalSaves.import(assets, 15, slots[3], source)
        val snapshot = UploadSnapshot.prepare(JdbcSqlDb.Factory, assets, OWNER, "tester", listOf(15, 22), root)
        snapshot.use {
            assertEquals(setOf("15", "22"), parseJsonObjectFile(it.manifest).keys)
            assertArrayEquals(originalDb, File(assets, "metadata.db").readBytes())
            File(assets, "15/${slots[3]}").writeBytes(image(9))
            File(assets, "manifest.json").writeText("{}")
            it.verify(JdbcSqlDb.Factory, OWNER, setOf(15L, 22L))
            val entry = LocalSaves.checked(it.assets, 15)
            assertEquals(18, entry.files.size)
            entry.files.forEachIndexed { index, item ->
                val expected = if (index == 3) image(90, 8192) else image(index)
                assertArrayEquals(expected, File(it.assets, "15/${item.file}").readBytes())
            }
            assertArrayEquals(image(0), File(it.assets, "22/second").readBytes())
            File(it.assets, "22/second").writeBytes(image(3))
            assertThrows(DtException::class.java) { snapshot.verify(JdbcSqlDb.Factory, OWNER, setOf(15L, 22L)) }
        }
        assertFalse(snapshot.assets.exists())
    }

    @Test fun `replace a downloaded slot from a previously imported file then verify offline`() {
        val imports = SaveImports(File(root, "imports"))
        val saved = SaveInbox(root).use { box ->
            box.add("new-slot", image(96).inputStream())
            box.inspect()
            imports.save(box, "new-slot")
        }
        val assets = library()
        SaveInbox(root).use { box ->
            val input = imports.open(saved, box).single()
            val plan = SaveReplacements.single(assets, SaveKey(15, slots[3]), input)
            SaveReplacements.commit(assets, plan)
        }
        UploadSnapshot.prepare(JdbcSqlDb.Factory, assets, OWNER, "tester", listOf(15), root).use {
            it.verify(JdbcSqlDb.Factory, OWNER, setOf(15L))
            slots.forEachIndexed { i, name ->
                assertArrayEquals(image(if (i == 3) 96 else i), File(it.assets, "15/$name").readBytes())
            }
        }
        assertArrayEquals(image(96), File(imports.originals(saved), "new-slot").readBytes())
    }

    @Test fun `database mismatch fails preflight and leaves no snapshot behind`() {
        val assets = library()
        withDb(File(assets, "metadata.db")) { it.exec("DELETE FROM dir_entry_info_tbl WHERE id = 15") }
        assertThrows(DtException::class.java) {
            UploadSnapshot.prepare(JdbcSqlDb.Factory, assets, OWNER, "tester", listOf(15L), root)
        }
        assertTrue(root.list().orEmpty().none { it.startsWith("send-") })
    }

    @Test fun `offline multi image generation uses one entry and refuses name collisions and reuse`() {
        val images = slots.mapIndexed { i, name -> File(root, name).apply { writeBytes(image(i)) } }
        val assets = File(root, "external")
        val dbFile = File(assets, "metadata.db")
        fun build(list: List<File>) = Metadata.createExternalSaves(
            JdbcSqlDb.Factory, dbFile, OWNER, GTA, list, assets, "tester", File(assets, "manifest.json"),
        )
        assertThrows(DtException::class.java) { build(listOf(images[0], images[0])) }
        build(images)
        assertThrows(DtException::class.java) { build(listOf(images[1])) }
        val entry = LocalSaves.checked(assets, EXTERNAL_SAVE_ENTRY_ID)
        assertEquals(slots, entry.files.map { it.file })
        assertTrue(entry.files.none { it.displayTime() != null })
        withDb(dbFile) { db ->
            assertEquals(4096L * 18L, db.queryOne("SELECT size FROM users_savedata_tbl") { it.getLong(0) })
        }
    }
}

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

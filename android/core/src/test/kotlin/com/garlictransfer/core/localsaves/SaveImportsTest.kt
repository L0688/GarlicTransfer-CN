package com.garlictransfer.core.localsaves

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveImportsTest {
    @TempDir lateinit var root: File
    private val storage get() = File(root, "imports")
    private val scratch get() = File(root, "scratch").apply { mkdirs() }
    private val library get() = SaveImports(storage)

    private fun store(name: String = slots[3], bytes: ByteArray = image(95)) = SaveInbox(scratch).use {
        it.add(name, bytes.inputStream())
        it.inspect()
        library.save(it, name)
    }

    @Test fun `no profile needed and scratch cleanup leaves ZIP bytes intact for later use`() {
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            listOf(3, 16, 17).forEach { i ->
                zip.putNextEntry(ZipEntry("$GTA/${slots[i]}"))
                zip.write(image(i + 90))
                zip.closeEntry()
            }
        }
        val saved = store("备份.ZIP", archive.toByteArray())
        assertTrue(scratch.deleteRecursively())
        assertEquals(saved, library.list().single())
        assertEquals(3, saved.count)
        assertEquals(GTA, saved.titles)
        assertEquals(setOf(SaveFormat.ENCRYPTED), saved.formats)
        assertEquals(listOf("备份.ZIP"), library.originals(saved).list()!!.toList())
        assertFalse(root.walk().any { it.name == "metadata.db" || it.name.startsWith("expanded-") })
        val assets = fixture(File(root, "later-download"))
        SaveInbox(scratch).use { inbox ->
            val files = library.open(saved, inbox)
            val plan = SaveReplacements.preview(assets, LocalSaves.inventory(assets).single().keys.toSet(), files, true).single()
            assertEquals(17, plan.retained(false))
            assertEquals(1, plan.selected(false).size)
            SaveReplacements.commit(assets, plan)
            slots.forEachIndexed { i, name ->
                assertArrayEquals(image(if (i == 3) 93 else i), File(assets, "15/$name").readBytes())
            }
        }
        assertTrue(scratch.list().orEmpty().isEmpty())
        assertArrayEquals(archive.toByteArray(), File(library.originals(saved), saved.name).readBytes())
    }

    @Test fun `imported folder preserves identity and mixed files can be viewed independently`() {
        val saved = SaveInbox(scratch).use { box ->
            box.add("$OWNER/$GTA/${slots[2]}", image(88).inputStream())
            box.add("other/note", "unknown".byteInputStream())
            box.inspect()
            library.save(box, "我的存档")
        }
        assertEquals(setOf(SaveFormat.ENCRYPTED, SaveFormat.UNKNOWN), library.list().single().formats)
        SaveInbox(scratch).use { box ->
            val files = library.open(saved, box)
            val input = files.single { it.format == SaveFormat.ENCRYPTED }
            assertEquals(OWNER, input.owner)
            assertEquals("$OWNER/$GTA/${slots[2]}", input.relativePath)
            assertEquals("unknown", files.single { it.format == SaveFormat.UNKNOWN }.source.readText())
            assertThrows(SaveException::class.java) {
                SaveReplacements.single(fixture(File(root, "other"), user = "11223344"), SaveKey(15, slots[2]), input)
            }
        }
    }

    @Test fun `cancellation or mutation between preview and save cannot publish a partial batch`() {
        SaveInbox(scratch).use { box ->
            box.add("slot", image(70).inputStream())
            assertThrows(IllegalArgumentException::class.java) { library.save(box, "no preview") }
            box.inspect()
            assertThrows(CancellationException::class.java) { library.save(box, "cancel") { throw CancellationException() } }
            File(box.originals, "slot").writeBytes(image(71))
            assertThrows(SaveException::class.java) { library.save(box, "changed") }
        }
        assertTrue(library.list().isEmpty())
        assertTrue(scratch.list().orEmpty().isEmpty())
    }

    @Test fun `same name imports stay separate and removal never follows a link or touches another copy`() {
        val first = store()
        val second = store()
        assertNotEquals(first.id, second.id)
        assertEquals(2, library.list().size)
        val outside = File(root, "outside").apply { mkdirs() }
        File(outside, "existing").writeText("keep")
        val folder = library.originals(first)
        Files.createSymbolicLink(File(folder, "link").toPath(), outside.toPath())
        assertThrows(SaveException::class.java) { library.originals(first) }
        assertThrows(IllegalArgumentException::class.java) { library.remove(first.copy(id = "../outside"), scratch) }
        library.remove(first, scratch)
        assertEquals("keep", File(outside, "existing").readText())
        assertEquals(second, library.list().single())
        assertArrayEquals(image(95), File(library.originals(second), second.name).readBytes())
    }

    @Test fun `renames additions and same-size corruption block re-opening and export`() {
        val saved = store()
        val dir = library.originals(saved)
        val original = File(dir, saved.name)
        val other = File(dir, "other")
        assertTrue(original.renameTo(other))
        assertThrows(SaveException::class.java) { library.originals(saved) }
        assertTrue(other.renameTo(original))
        other.writeText("")
        assertThrows(SaveException::class.java) { library.originals(saved) }
        other.delete()
        original.writeBytes(image(70))
        SaveInbox(scratch).use { box ->
            assertThrows(SaveException::class.java) { library.open(saved, box) }
        }
        assertThrows(SaveException::class.java) { library.originals(saved) }
    }
}

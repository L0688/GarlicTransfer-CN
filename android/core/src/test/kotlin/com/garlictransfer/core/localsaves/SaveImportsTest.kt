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

    @Test fun `check one member with no console including an unknown format without making it uploadable`() {
        val saved = store("readme.txt", "Notes".toByteArray())
        val token = SaveInbox(scratch).use { library.open(saved, it).single().token }
        val selected = mapOf(saved to setOf(token))
        val result = SaveChecks.imported(library, selected, scratch).single()
        assertEquals(SaveFormat.UNKNOWN, result.format)
        assertEquals("readme.txt", result.path)
        assertEquals(64, result.sha256.length)
        assertThrows(SaveException::class.java) { SaveChecks.imported(library, mapOf(saved to setOf("gone")), scratch) }
        assertThrows(CancellationException::class.java) {
            SaveChecks.imported(library, selected, scratch) { throw CancellationException() }
        }
        File(library.originals(saved), saved.name).writeText("Edits")
        assertThrows(SaveException::class.java) { SaveChecks.imported(library, selected, scratch) }
        assertTrue(scratch.list().orEmpty().isEmpty())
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

    @Test fun `one member can be selected even with identical names and payloads in two ZIPs`() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            out.putNextEntry(ZipEntry(slots[1]))
            out.write(image(93))
            out.closeEntry()
        }
        val batch = SaveInbox(scratch).use { box ->
            for (name in listOf("a-$GTA.zip", "b-$GTA.zip")) box.add(name, bytes.toByteArray().inputStream())
            box.inspect()
            library.save(box, "both")
        }
        val pick = SaveInbox(scratch).use { box -> library.open(batch, box).single { it.archive!!.startsWith("b-") }.token }
        val checked = SaveChecks.imported(library, mapOf(batch to setOf(pick)), scratch)
        assertEquals(SaveFormat.ENCRYPTED, checked.single().format)
        assertTrue(checked.single().path.startsWith("b-"))
        assertTrue(scratch.list().orEmpty().isEmpty())
        val subset = SaveInbox(scratch).use { box ->
            val saved = library.open(batch, box).selectedFiles(setOf(pick))
            assertTrue(saved.single().displayPath.startsWith("b-"))
            library.saveFiles(saved, "one", scratch)
        }
        assertEquals(1, subset.count)
        assertEquals(1, library.originals(subset).walk().count { it.isFile })
        SaveInbox(scratch).use {
            val only = library.open(subset, it).single()
            assertEquals(GTA, only.title)
            assertArrayEquals(image(93), only.source.readBytes())
        }
    }

    @Test fun `replace one imported file by name with a new copy and keep siblings and originals`() {
        val batch = SaveInbox(scratch).use { box ->
            box.add("$GTA/${slots[0]}", image(10).inputStream())
            box.add("$GTA/${slots[1]}", image(11).inputStream())
            box.add("$GTA/${slots[17]}", image(17).inputStream())
            box.inspect()
            library.save(box, "original")
        }
        val other = IncomingSave.raw(File(root, "picked").apply { writeBytes(image(70)) })
        val copy = SaveInbox(scratch).use { box ->
            val inputs = library.open(batch, box)
            val chosen = inputs.single { it.filename == slots[1] }
            val settings = inputs.single { it.filename == slots[17] }
            assertThrows(SaveException::class.java) { replaceImport(inputs, settings.token, other, false) }
            assertThrows(SaveException::class.java) { replaceImport(inputs, chosen.token, other.copy(title = "PPSA99999"), false) }
            val next = replaceImport(inputs, chosen.token, other, false)
            library.saveFiles(next, "replacement", scratch)
        }
        for ((current, expected) in listOf(batch to 11, copy to 70)) SaveInbox(scratch).use { box ->
            val inputs = library.open(current, box).associateBy { it.filename }
            assertArrayEquals(image(10), inputs.getValue(slots[0]).source.readBytes())
            assertArrayEquals(image(expected), inputs.getValue(slots[1]).source.readBytes())
            assertArrayEquals(image(17), inputs.getValue(slots[17]).source.readBytes())
        }
    }
}

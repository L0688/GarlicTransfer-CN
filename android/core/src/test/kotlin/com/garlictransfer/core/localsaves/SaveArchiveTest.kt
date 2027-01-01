package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.sha256Hex
import com.garlictransfer.core.util.leReader
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class SaveArchiveTest {
    @TempDir lateinit var root: File
    private val assets by lazy { fixture(File(root, "console")) }
    private val catalog = listOf(SaveEntry(15, GTA, EntryKind.SAVE, OWNER, slots.size * 4096L, true))
    private val keys = slots.map { SaveKey(15, it) }.toSet()

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { stream ->
            for ((name, bytes) in files) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(bytes)
                stream.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun SaveInbox.addFolder(source: File) {
        source.walkTopDown().filter { it.isFile }.forEach { file ->
            file.inputStream().use { add(file.relativeTo(source).invariantSeparatorsPath, it) }
        }
    }

    @Test fun `one desktop ZIP per entry and a complete game index round trip`() {
        fixture(assets, 22, listOf("second"))
        File(assets, "pairing-prefix.bin").writeText("never export")
        val target = File(root, "whole")
        val all = keys + SaveKey(22, "second")
        val expected = catalog + catalog.first().copy(id = 22)
        val result = SaveExports.export(assets, all, expected, target, zip = true)
        assertTrue(result.complete)
        assertEquals(19, result.files)
        assertEquals(setOf(INDEX, "$GTA-15.zip", "$GTA-22.zip"), target.list()!!.toSet())
        ZipFile(File(target, "$GTA-15.zip")).use { zip ->
            assertEquals(listOf(INFO, MANIFEST) + slots.map { "payload/$it" }, zip.entries().asSequence().map { it.name }.toList())
        }
        SaveInbox(root).use { inbox ->
            inbox.addFolder(target)
            val restored = inbox.inspect()
            assertEquals(all, restored.map { SaveKey(it.entryId!!, it.filename) }.toSet())
            restored.filter { it.entryId == 15L }.forEach {
                val index = slots.indexOf(it.filename)
                assertEquals(sha256Hex(image(index)), it.sha256)
                assertEquals(SECONDS + index, it.time!!.seconds)
                assertEquals(OWNER, it.owner)
            }
        }
        File(target, "$GTA-22.zip").delete()
        SaveInbox(root).use { inbox ->
            inbox.addFolder(target)
            assertThrows(DtException::class.java) { inbox.inspect() }
        }
    }

    @Test fun `selected folder export is partial and catches changed backup data`() {
        val destination = File(root, "selected")
        val result = SaveExports.export(assets, keys.take(2).toSet(), catalog, destination, false)
        assertFalse(result.complete)
        assertEquals("false", parseJsonObjectFile(File(destination, INDEX)).string("complete"))
        SaveInbox(root).use { inbox ->
            inbox.addFolder(destination)
            assertEquals(2, inbox.inspect().size)
        }
        File(destination, "15/payload/${slots[0]}").writeBytes(image(88))
        SaveInbox(root).use { inbox ->
            inbox.addFolder(destination)
            assertThrows(DtException::class.java) { inbox.inspect() }
        }
        assertFalse(SaveExports.export(assets, keys, catalog + catalog.first().copy(id = 88), File(root, "missing"), true).complete)
        assertFalse(SaveExports.export(assets, keys, emptyList(), File(root, "unknown"), true).complete)
    }

    @Test fun `ordinary ZIP retains identity hints and only merges changed selected files`() {
        val bytes = zip("$GTA/${slots[3]}" to image(99), "$GTA/${slots[0]}" to image(0))
        SaveInbox(root).use { inbox ->
            inbox.add("sample.zip", bytes.inputStream())
            val sources = inbox.inspect()
            assertTrue(sources.all { it.title == GTA })
            assertEquals(setOf("$GTA/${slots[3]}", "$GTA/${slots[0]}"), sources.map { it.relativePath }.toSet())
            for (order in listOf(sources, sources.reversed())) {
                val plan = SaveReplacements.preview(assets, keys, order, merge = true).single()
                assertEquals(1, plan.changes.size)
                assertEquals(slots[3], plan.changes.single().key.file)
            }
        }
    }

    @Test fun `unsafe paths collisions links nesting and excessive data are rejected`() {
        val bytes = image(3)
        val link = zip("link" to bytes)
        val central = (0..link.size - 46).single { leReader(link).getInt(it) == 0x02014b50 }
        leReader(link).putShort(central + 40, 0xa1ff.toShort())
        val invalid = listOf(
            zip("../outside" to bytes), zip("/absolute" to bytes), zip("C:\\escape" to bytes),
            zip("a/B" to bytes, "a/b" to bytes), zip("a/../b" to bytes),
            zip("nested.zip" to zip("data" to bytes)), link, zip("a/".repeat(18) + "data" to bytes),
        )
        for (archive in invalid) SaveInbox(root).use { inbox ->
            inbox.add("bad.zip", archive.inputStream())
            assertThrows(DtException::class.java) { inbox.inspect() }
        }
        SaveInbox(root, maxBytes = 1024).use { inbox ->
            inbox.add("big.zip", zip("file" to bytes).inputStream())
            assertThrows(DtException::class.java) { inbox.inspect() }
        }
        SaveInbox(root, maxItems = 1).use { inbox ->
            inbox.add("one", bytes.inputStream())
            assertThrows(DtException::class.java) { inbox.add("two", bytes.inputStream()) }
        }
        assertFalse(File(root, "outside").exists())
    }

    private fun sfo(): ByteArray {
        val data = ByteArray(320)
        val buffer = leReader(data)
        buffer.putInt(0x46535000).putInt(0x101).putInt(68).putInt(112).putInt(3)
        var p = 68
        fun field(name: String, offset: Int, length: Int) {
            buffer.putShort((p - 68).toShort()).putShort(0x204).putInt(length).putInt(length).putInt(offset)
            name.toByteArray().copyInto(data, p)
            p += name.length + 1
        }
        field("TITLE_ID", 0, 12)
        field("SUBTITLE", 12, 32)
        field("PARAMS", 44, 112)
        GTA.toByteArray().copyInto(data, 112)
        "A mission".toByteArray().copyInto(data, 124)
        buffer.putLong(156 + 0x68, SECONDS)
        return data
    }

    @Test fun `readable workspaces are preview only and missing fields cannot invent dates`() {
        SaveInbox(root).use { inbox ->
            inbox.add("save/sce_sys/param.sfo", sfo().inputStream())
            inbox.add("save/data", image(2).inputStream())
            val sources = inbox.inspect()
            assertTrue(sources.all { it.format == SaveFormat.READABLE })
            assertEquals("A mission", sources.first().readable!!.subtitle)
            assertEquals(SaveTime(SECONDS, TimeSource.GAME), sources.first().time)
            assertThrows(DtException::class.java) { SaveReplacements.preview(assets, keys, sources) }
        }
        val file = File(root, "param.sfo")
        file.writeBytes(sfo().apply { leReader(this).putInt(16, Int.MAX_VALUE) })
        assertNull(SaveInfo.readSfo(file))
        file.writeBytes(sfo().apply { leReader(this).putLong(156 + 0x68, 0) })
        assertNull(SaveInfo.readSfo(file)!!.seconds)
        SaveInbox(root).use { inbox ->
            inbox.add("sce_sys/param.sfo", sfo().inputStream())
            assertEquals(SaveFormat.INCOMPLETE, inbox.inspect().single().format)
        }
    }

    @Test fun `desktop Python and Android ZIPs restore one another without changing payloads`() {
        val project = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }.firstOrNull {
            File(it, "poc/dt_export_zip.py").isFile
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(project != null, "Desktop source is not in this checkout")
        val export = SaveExports.export(assets, keys, catalog, File(root, "android"), true)
        val zip = File(export.folder, "$GTA-15.zip")
        val unpacked = File(root, "unpacked")
        val desktop = File(root, "desktop.zip")
        val script = """
            import sys
            from poc.dt_export_zip import extract_for_upload, export_entry
            android, unpacked, library, desktop = sys.argv[1:]
            assert extract_for_upload(android, unpacked) == "PPSA01547"
            assert export_entry(library, 15, desktop)[-1] == 18
        """.trimIndent()
        val process = try {
            ProcessBuilder("python3", "-B", "-c", script, zip.path, unpacked.path, assets.path, desktop.path)
                .directory(project).redirectErrorStream(true).start()
        } catch (missing: java.io.IOException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Python 3 is unavailable")
            return
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
        slots.forEachIndexed { index, name -> assertArrayEquals(image(index), File(unpacked, name).readBytes()) }
        SaveInbox(root).use { inbox ->
            desktop.inputStream().use { inbox.add(desktop.name, it) }
            val imported = inbox.inspect()
            assertEquals(18, imported.size)
            imported.forEach { assertEquals(sha256Hex(image(slots.indexOf(it.filename))), it.sha256) }
        }
    }
}

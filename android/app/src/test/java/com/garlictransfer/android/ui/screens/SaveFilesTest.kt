package com.garlictransfer.android.ui.screens

import com.garlictransfer.core.localsaves.SaveException
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app by lazy { temporary.newFolder("app") }
    private val browser by lazy { SaveDocuments(app) }

    @Test fun listAndSelectMultipleFilesIncludingAnUppercaseZip() {
        val root = temporary.newFolder("data")
        val games = File(root, "games").apply { mkdir() }
        val single = File(root, "玩家的存档 ' 1").apply { writeText("one") }
        val archive = File(root, "two.ZIP")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("PPSA01547/slot"))
            it.write("two".toByteArray())
            it.closeEntry()
        }
        val entries = browser.entries(root)
        assertEquals(games, entries.first().file)
        assertEquals(setOf(single, archive), entries.filterNot { it.directory }.map { it.file }.toSet())
        SaveInbox(app).use { box ->
            browser.read(box, SaveSelection(listOf(archive, single), false))
            val inputs = box.inspect().associateBy { it.filename }
            assertEquals("one", inputs.getValue(single.name).source.readText())
            assertEquals("two", inputs.getValue("slot").source.readText())
            assertEquals("PPSA01547", inputs.getValue("slot").title)
        }
    }

    @Test fun folderImportKeepsNestedPathsAndExportsOnlyOriginalFiles() {
        val game = temporary.newFolder("PPSA01547")
        val file = File(game, "138c0dbf/slot").apply { parentFile!!.mkdirs(); writeText("my data") }
        val imports = SaveImports(File(app, "imports"))
        val saved = SaveInbox(app).use { box ->
            browser.read(box, SaveSelection(listOf(game), true))
            val input = box.inspect().single()
            assertEquals("PPSA01547/138c0dbf/slot", input.relativePath)
            assertEquals("138c0dbf", input.owner)
            imports.save(box, game.name)
        }
        val export = temporary.newFolder("export")
        browser.export(export, imports.originals(saved), "copy")
        assertEquals(file.readText(), File(export, "copy/PPSA01547/138c0dbf/slot").readText())
        assertEquals(1, export.walk().count { it.isFile })
    }

    @Test fun anOwnerFolderRetainsItsIdentityAndOpeningAShortReadCannotImportIt() {
        val folder = temporary.newFolder("138C0DBF")
        val file = File(folder, "slot").apply { writeText("saved") }
        SaveInbox(app).use { box ->
            browser.read(box, SaveSelection(listOf(folder), true))
            assertEquals("138c0dbf", box.inspect().single().owner)
        }
        val shortRead = object : File(file.path) {
            override fun length(): Long = super.length() + 10
        }
        SaveInbox(app).use { box ->
            assertThrows(SaveException::class.java) { browser.read(box, SaveSelection(listOf(shortRead), false)) }
        }
    }

    @Test fun selectedMembersExportOriginalBytesWithoutTheArchiveOrOtherSlots() {
        val zip = temporary.newFile("three.ZIP")
        ZipOutputStream(zip.outputStream()).use { stream ->
            for (member in listOf("a/slot", "b/slot", "other")) {
                stream.putNextEntry(ZipEntry(member))
                stream.write(member.toByteArray())
                stream.closeEntry()
            }
        }
        val out = temporary.newFolder("out")
        SaveInbox(app).use { box ->
            browser.read(box, SaveSelection(listOf(zip), false))
            val files = box.inspect().sortedBy { it.relativePath }
            browser.exportMembers(out, listOf(files[1]), app)
            assertEquals(listOf("slot"), out.list()!!.toList())
            assertEquals("b/slot", File(out, "slot").readText())
            browser.exportMembers(out, files.take(2), app)
            val group = out.listFiles()!!.single { it.isDirectory }
            assertEquals(listOf("a/slot", "b/slot"), group.walk().filter { it.isFile }.map { it.readText() }.sorted().toList())
            files.last().source.writeText("changed")
            assertThrows(SaveException::class.java) { browser.exportMembers(out, listOf(files.last()), app) }
            assertFalse(File(out, "other").exists())
        }
    }

    @Test fun linksAndThePrivateStoreAreNeverRecursedInto() {
        val root = temporary.newFolder("inputs")
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        assertTrue(browser.entries(root).isEmpty())
        assertFalse(browser.canImportFolder(temporary.root))
        assertTrue(browser.canImportFolder(root))
        SaveInbox(app).use { box ->
            assertThrows(SaveException::class.java) { browser.read(box, SaveSelection(listOf(root), true)) }
            assertThrows(AccessDeniedException::class.java) { browser.read(box, SaveSelection(listOf(temporary.root), true)) }
        }
        assertThrows(AccessDeniedException::class.java) { browser.entries(app) }
        assertThrows(AccessDeniedException::class.java) { browser.entries(File(root, "missing")) }
        assertThrows(AccessDeniedException::class.java) { browser.export(app, root) }
    }

    @Test fun failedExportKeepsExistingFilesAndCleansOnlyItsOwnPartialCopy() {
        val out = temporary.newFolder("out")
        val data = File(app, "slot").apply { writeBytes(ByteArray(256 * 1024)) }
        val existing = File(out, "slot").apply { writeText("keep") }
        assertThrows(FileAlreadyExistsException::class.java) { browser.export(out, data) }
        var checks = 0
        val cancelled = SaveDocuments(app) { if (++checks == 5) throw CancellationException() }
        assertThrows(CancellationException::class.java) { cancelled.export(out, app, "new") }
        assertEquals("keep", existing.readText())
        assertEquals(listOf("slot"), out.list()!!.toList())
        assertThrows(SaveException::class.java) { browser.export(out, data, "../escape") }
        assertFalse(File(temporary.root, "escape").exists())
    }
}

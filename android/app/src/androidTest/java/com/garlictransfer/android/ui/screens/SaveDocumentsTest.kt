package com.garlictransfer.android.ui.screens

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.garlictransfer.android.R
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import com.topjohnwu.superuser.nio.FileSystemManager
import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SaveDocumentsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun localizedSlotAndReviewLabels() {
        fun strings(locale: Locale) = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(locale)
        })
        val en = strings(Locale.US)
        val zh = strings(Locale.SIMPLIFIED_CHINESE)
        assertEquals("Manual save 0003", en.getString(R.string.library_manual, "0003"))
        assertEquals("手动存档 0003", zh.getString(R.string.library_manual, "0003"))
        assertTrue(zh.getString(R.string.library_change_count, 1, 17).contains("保留 17"))
        assertTrue(en.getString(R.string.library_change_count, 1, 17).contains("Keep 17"))
        assertEquals("导入存档库", zh.getString(R.string.library_save_import))
        assertEquals("Import to library", en.getString(R.string.library_save_import))
        assertTrue(zh.getString(R.string.browser_restricted).contains("/data/"))
        assertTrue(en.getString(R.string.browser_restricted).contains("/data/"))
    }

    /** Exercise both file backends with app-owned test files. No su prompt or system picker. */
    @Test fun localAndLibsuReadersKeepNamesAndBytes() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "browser-").toFile()
        try {
            val scratch = File(root, "private").apply { mkdir() }
            val data = ByteArray(4096).apply { "pfsSKKey".toByteArray().copyInto(this, 0x800) }
            val dir = File(root, "PPSA01547").apply { mkdir() }
            val name = "sdimg_SAVEDATASARC0003"
            File(dir, name).writeBytes(data)
            val browser = SaveDocuments(scratch)
            val imports = SaveImports(File(scratch, "imports"))
            for (folder in listOf(dir, FileSystemManager.getLocal().getFile(dir.path))) {
                val child = browser.entries(folder).single().file
                for (tree in listOf(false, true)) SaveInbox(scratch).use { inbox ->
                    browser.read(inbox, SaveSelection(listOf(if (tree) folder else child), tree))
                    val save = inbox.inspect().single()
                    assertEquals(name, save.filename)
                    assertEquals(if (tree) "PPSA01547" else null, save.title)
                    assertEquals(SaveFormat.ENCRYPTED, save.format)
                    assertArrayEquals(data, save.source.readBytes())
                    val saved = imports.save(inbox, folder.name)
                    val target = File(root, saved.id).apply { mkdir() }
                    browser.export(target, imports.originals(saved), "copy")
                    assertArrayEquals(data, File(target, "copy/${save.relativePath}").readBytes())
                    imports.remove(saved, scratch)
                }
            }
            assertTrue(imports.list().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}

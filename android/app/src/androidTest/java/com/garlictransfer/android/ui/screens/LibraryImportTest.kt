package com.garlictransfer.android.ui.screens

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.garlictransfer.android.R
import com.garlictransfer.core.localsaves.SaveImports
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryImportTest {
    @get:Rule val compose = createComposeRule()

    @Test fun importFromTheBrowserWithoutDownloadingAnything() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = Files.createTempDirectory(context.cacheDir.toPath(), "import-test-").toFile()
        val source = Files.createTempDirectory(requireNotNull(context.getExternalFilesDir(null)).toPath(), "input-").toFile()
        val app = object : Application() {
            init { attachBaseContext(context.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = isolated
            override fun getNoBackupFilesDir(): File = isolated
        }
        try {
            val zip = File(source, "sample.ZIP")
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("PPSA01547/slot"))
                it.write(byteArrayOf(1, 2, 3))
                it.closeEntry()
            }
            val vm = LibraryViewModel(app)
            compose.setContent { LibraryScreen(vm) }
            compose.waitUntil(10_000) { vm.ui.loaded && !vm.ui.busy }
            assertTrue(vm.ui.profiles.isEmpty())
            compose.onNodeWithText(context.getString(R.string.library_inspect)).performClick()
            compose.onNodeWithText("/data/").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).performTextReplacement(source.path)
            compose.onNodeWithText(context.getString(R.string.browser_go)).performClick()
            compose.waitUntil(10_000) { compose.onNodeWithText(zip.name).isDisplayed() }
            compose.onNodeWithText(zip.name).performClick()
            compose.onNodeWithText(context.getString(R.string.browser_files, 1)).performClick()
            compose.waitUntil(10_000) { vm.ui.review != null && !vm.ui.busy }
            compose.onNodeWithText(context.getString(R.string.library_save_import)).assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { vm.ui.imports.isNotEmpty() && !vm.ui.busy }
            compose.onNodeWithText(context.getString(R.string.library_close)).performClick()
            compose.onNodeWithText(context.getString(R.string.library_imports, 1)).assertIsDisplayed()
            val stored = SaveImports(File(isolated, "save-imports"))
            assertArrayEquals(zip.readBytes(), File(stored.originals(stored.list().single()), zip.name).readBytes())
            assertTrue(vm.ui.entries.isEmpty() && vm.ui.profiles.isEmpty())
        } finally {
            isolated.deleteRecursively()
            source.deleteRecursively()
        }
    }
}

package com.garlictransfer.android.ui.screens

import android.app.Application
import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.garlictransfer.android.R
import com.garlictransfer.android.ui.LocalSnackbarHostState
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

    @Test fun pickOneOfTwoImagesInAZipThenFindItOnUploadWithoutAConsole() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = Files.createTempDirectory(context.cacheDir.toPath(), "selection-test-").toFile()
        val source = Files.createTempDirectory(requireNotNull(context.getExternalFilesDir(null)).toPath(), "zip-").toFile()
        val app = object : Application() {
            init { attachBaseContext(context.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = isolated
            override fun getNoBackupFilesDir(): File = isolated
        }
        try {
            val first = "sdimg_SAVEDATASARC0001"
            val second = "sdimg_SAVEDATASARC0002"
            val zip = File(source, "saves.ZIP")
            ZipOutputStream(zip.outputStream()).use { out ->
                for (name in listOf(first, second)) {
                    out.putNextEntry(ZipEntry("PPSA01547/$name"))
                    out.write(ByteArray(4096).apply { "pfsSKKey".toByteArray().copyInto(this, 0x800) })
                    out.closeEntry()
                }
            }
            val library = LibraryViewModel(app)
            val upload = UploadViewModel(app)
            val openUpload = mutableStateOf(false)
            val snackbar = SnackbarHostState()
            compose.setContent {
                CompositionLocalProvider(LocalSnackbarHostState provides snackbar) {
                    if (openUpload.value) UploadScreen(upload) { _, _ -> } else LibraryScreen(library)
                }
            }
            compose.waitUntil(10_000) { library.ui.loaded && !library.ui.busy }
            compose.runOnIdle { library.preview(InputTarget(), SaveSelection(listOf(zip), false)) }
            compose.waitUntil(10_000) { library.ui.review != null && !library.ui.busy }
            compose.onNodeWithText(context.getString(R.string.library_import_all, 2)).assertIsDisplayed()
            compose.runOnIdle { library.selectInput(library.ui.review!!.inputs.single { it.filename == second }) }
            compose.onNodeWithText(context.getString(R.string.library_import_selected, 1)).performClick()
            compose.waitUntil(10_000) { library.ui.imports.size == 1 && !library.ui.busy }
            assertTrue(library.ui.imports.single().count == 1)
            compose.onNodeWithText(context.getString(R.string.library_close)).performClick()
            compose.runOnIdle { openUpload.value = true }
            compose.waitUntil(10_000) { upload.ui.imports.size == 1 && !upload.ui.loading }
            val pick = context.getString(R.string.upload_pick_members)
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(pick))
            compose.onNodeWithText(pick).performClick()
            compose.waitUntil(10_000) { upload.ui.members.isNotEmpty() && !upload.ui.loading }
            val only = upload.ui.members.values.single().single()
            assertTrue(only.eligible && only.path.endsWith(second))
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(only.path))
            compose.onNodeWithText(only.path).performClick()
            fun tap(resource: Int) {
                val text = context.getString(resource)
                if (!compose.onNodeWithText(text).isDisplayed()) {
                    compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
                }
                compose.onNodeWithText(text).assertIsEnabled().performClick()
            }
            compose.runOnIdle {
                assertTrue(upload.ui.selectedMembers.single() == only)
                assertTrue(upload.ui.profiles.isEmpty())
            }
            tap(R.string.upload_check_files)
            compose.waitUntil(20_000) { upload.ui.validation != null && !upload.ui.checking }
            assertTrue(upload.ui.validation!!.contains("SHA-256"))
            assertTrue(upload.ui.validation!!.contains(second))
            tap(R.string.library_close)
            // Missing local user: both actions must give a precise reason and never start a server.
            for (action in listOf(R.string.upload_snapshot_check, R.string.upload_start)) {
                tap(action)
                compose.onNodeWithText(context.getString(R.string.upload_needs_attention)).assertIsDisplayed()
                assertTrue(upload.ui.problems.first().field == UploadField.HOST)
                tap(R.string.upload_go_to)
                compose.waitForIdle()
                compose.onNodeWithText(context.getString(R.string.upload_fetch_users)).assertIsDisplayed()
            }
            tap(R.string.upload_manual_open)
            compose.runOnIdle {
                upload.owner("12345678")
                upload.userName("Local")
            }
            tap(R.string.upload_snapshot_check)
            assertTrue(upload.ui.problems.single().field == UploadField.NEW_GAME)
            tap(R.string.upload_go_to)
            tap(R.string.upload_new_check)
            compose.runOnIdle {
                assertTrue(upload.ui.ready)
                upload.refresh()
            }
            compose.waitUntil(10_000) { !upload.ui.loading }
            assertTrue(upload.ui.ready && upload.ui.allowNew)
            tap(R.string.upload_snapshot_check)
            compose.waitUntil(20_000) { upload.ui.validation != null && !upload.ui.checking }
            assertTrue(upload.ui.validation!!.contains(second))
            assertTrue(!upload.ui.validation!!.contains(first))
        } finally {
            isolated.deleteRecursively()
            source.deleteRecursively()
        }
    }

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

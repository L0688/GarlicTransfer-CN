package com.garlictransfer.android.ui.screens

import com.garlictransfer.android.R
import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveKey
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportSelectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val title = "PPSA01547"
    private val owner = "12345678"
    private val slot = "sdimg_SAVEDATASARC0003"
    private val image = ByteArray(4096).apply { "pfsSKKey".toByteArray().copyInto(this, 0x800) }

    private fun batch(vararg names: String): Pair<ImportedSave, List<UploadMember>> {
        val imports = SaveImports(File(temporary.root, "imports"))
        return SaveInbox(temporary.root).use { box ->
            for (name in names) box.add(name, (if (name.endsWith(".txt")) "notes".toByteArray() else image).inputStream())
            val members = box.inspect().map { UploadMember(it) }
            imports.save(box, "test") to members
        }
    }

    @Test fun selectionWorksWithoutProfilesAndOnlySingleTargetsUseRadioSelection() {
        SaveInbox(temporary.root).use { box ->
            box.add("first/$slot", image.inputStream())
            box.add("second/$slot", image.inputStream())
            val files = box.inspect()
            val initial = LibraryReview(files)
            assertTrue(initial.selected.isEmpty())
            val multi = initial.toggle(files[0]).toggle(files[1])
            assertEquals(2, multi.picked.size)
            assertEquals(files[1], multi.toggle(files[0]).picked.single())
            val single = initial.copy(target = InputTarget(setOf(SaveKey(1, slot)), single = true))
            assertEquals(files[1], single.toggle(files[0]).toggle(files[1]).picked.single())
        }
    }

    @Test fun aNewGameNeedsTheLocalConsoleUserAndExplicitConsent() {
        val (batch, files) = batch(slot, "readme.txt")
        val valid = files.single { it.eligible }.token
        val invalid = files.single { !it.eligible }.token
        val state = UploadUiState(imports = listOf(batch), members = mapOf(batch to files))
        assertEquals(state, state.toggleImports(batch, setOf(invalid)))
        val selected = state.toggleImports(batch, setOf(valid))
        assertFalse(selected.ready)
        assertEquals(R.string.upload_title_hint, selected.problem)
        val game = selected.copy(manualTitle = title)
        assertEquals(R.string.upload_choose_owner, game.problem)
        val target = game.copy(manualOwner = owner, manualName = "User")
        assertEquals(R.string.upload_new_hint, target.problem)
        assertTrue(target.copy(allowNew = true).ready)
        assertFalse(target.copy(allowNew = true, manualOwner = "123").ready)
        assertFalse(target.copy(allowNew = true).toggleImports(batch, setOf(valid)).ready)
    }

    @Test fun downloadedTargetsPreserveOtherSlotsAndRejectForeignOwnersAndMixedTitles() {
        val (batch, files) = batch("$owner/$title/$slot", "$owner/$title/sdimg_SAVEDATAPlayer", "PPSA11111/other")
        val initial = UploadUiState(
            selectedProfile = "console", selectedUser = owner, users = listOf(ConsoleUser(owner, "Me")),
            selectedSaves = setOf(15), members = mapOf(batch to files),
            catalog = listOf(SaveEntry(15, title, EntryKind.SAVE, owner, 8192L, true)),
        )
        val selected = initial.toggleImports(batch, setOf(files.single { it.path.endsWith(slot) }.token))
        assertTrue(selected.selectedSaves.isEmpty())
        assertEquals(title, selected.gameId)
        assertFalse(selected.newGame)
        assertTrue(selected.ready)
        assertFalse(selected.copy(loading = true).ready)
        assertFalse(selected.copy(checking = true).ready)
        val foreign = selected.copy(selectedUser = "87654321", users = listOf(ConsoleUser("87654321", "Other")))
        assertEquals(R.string.library_issue_identity, foreign.problem)
        val protected = selected.toggleImports(batch, setOf(files.single { it.path.endsWith("Player") }.token))
        assertFalse(protected.ready)
        assertTrue(protected.copy(includeProtected = true).ready)
        val mixed = protected.copy(includeProtected = true).toggleImports(batch, setOf(files.single { it.path.endsWith("other") }.token))
        assertFalse(mixed.includeProtected)
        assertEquals(R.string.upload_one_game, mixed.problem)
        assertEquals(R.string.library_issue_changed, selected.copy(members = emptyMap()).problem)
    }
}

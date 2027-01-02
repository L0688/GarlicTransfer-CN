package com.garlictransfer.android.ui.screens

import com.garlictransfer.android.R
import com.garlictransfer.android.settings.ListenerMode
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
        val checkOnly = state.toggleImports(batch, setOf(invalid))
        assertNull(checkOnly.fileIssue)
        assertEquals(R.string.upload_need_image, checkOnly.problem)
        assertFalse(checkOnly.ready)
        assertEquals(state, state.toggleImports(batch, setOf("not-a-token")))
        val selected = state.toggleImports(batch, setOf(valid))
        assertFalse(selected.ready)
        assertEquals(R.string.upload_title_hint, selected.problem)
        val game = selected.copy(manualTitle = title)
        assertEquals(R.string.upload_choose_owner, game.problem)
        val manual = game.copy(manual = true)
        assertEquals(UploadField.LOCAL_ID, manual.identityIssue?.field)
        assertEquals(UploadField.NAME, manual.copy(manualOwner = owner).identityIssue?.field)
        val target = manual.copy(manualOwner = owner, manualName = "User")
        assertEquals(UploadField.NEW_GAME, target.issues.single().field)
        assertTrue(target.fields.contains(UploadField.NEW_GAME))
        assertFalse(target.copy(manual = false, allowNew = true).ready)
        assertEquals(R.string.upload_new_hint, target.problem)
        assertTrue(target.copy(allowNew = true).ready)
        val offline = target.copy(allowNew = true, listener = ListenerMode.HIGH)
        assertTrue(offline.ready)
        assertNull(offline.fileIssue)
        assertEquals(UploadField.HOST, offline.transferIssue?.field)
        assertFalse(target.copy(allowNew = true, manualOwner = "123").ready)
        assertFalse(target.copy(allowNew = true).toggleImports(batch, setOf(valid)).ready)
    }

    @Test fun downloadedTargetsPreserveOtherSlotsAndRejectForeignOwnersAndMixedTitles() {
        val (batch, files) = batch("$owner/$title/$slot", "$owner/$title/sdimg_SAVEDATAPlayer", "PPSA11111/other")
        val initial = UploadUiState(
            selectedProfile = "console", selectedUser = owner, users = listOf(ConsoleUser(owner, "Me")),
            selectedSaves = setOf(15), members = mapOf(batch to files),
            catalog = listOf(SaveEntry(15, title, EntryKind.SAVE, owner, 8192L, true)),
            saves = listOf(SaveEntry(15, title, EntryKind.SAVE, owner, 8192L, true)),
        )
        val selected = initial.toggleImports(batch, setOf(files.single { it.path.endsWith(slot) }.token))
        assertTrue(selected.selectedSaves.isEmpty())
        assertEquals(title, selected.gameId)
        assertFalse(selected.newGame)
        assertTrue(selected.ready)
        val incomplete = selected.copy(saves = emptyList(), allowNew = true)
        assertEquals(R.string.upload_complete_download, incomplete.problem)
        assertFalse(incomplete.showNewCheck)
        assertFalse(incomplete.ready)
        val stale = selected.copy(staleDownloads = setOf(15L))
        assertEquals(R.string.upload_stale, stale.problem)
        assertNull(stale.fileIssue)
        val missing = selected.copy(catalog = emptyList(), saves = emptyList(), knownGames = setOf(selected.targetGame))
        assertEquals(R.string.upload_complete_download, missing.problem)
        assertFalse(missing.newGame)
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

    @Test fun psnMatchingIsUniqueAndScopedToTheSelectedConsole() {
        val first = ConsoleUser("01020304", "Local A", "0011223344556677")
        val second = ConsoleUser("11223344", "Local B", "abcdef0011223344")
        val state = UploadUiState(profiles = listOf("A", "B"), selectedProfile = "A", users = listOf(first, second))
        assertNull(state.resolveUser().targetUser)
        val selected = state.withAccount("d2ZVRDMiEQA=")
        assertEquals(first, selected.targetUser)
        assertEquals(first, selected.withAccount("4822678189205111").targetUser)
        assertEquals(second, selected.withAccount("ABCDEF0011223344").targetUser)
        assertNull(selected.withAccount("aaa").targetUser)
        assertEquals(UploadField.ACCOUNT, selected.withAccount("broken").identityIssue?.field)
        assertEquals(R.string.upload_psn_mismatch, selected.withAccount("77").identityIssue?.message)
        val changed = selected.copy(allowNew = true, includeProtected = true).withProfile("B")
        assertNull(changed.targetUser)
        assertFalse(changed.allowNew || changed.includeProtected)
        val onOther = first.copy(id = "aabbccdd")
        assertEquals(onOther, changed.copy(users = listOf(onOther)).resolveUser().targetUser)
    }

    @Test fun ambiguousAndMissingAccountMetadataRequireAnExplicitChoice() {
        val first = ConsoleUser("01020304", "Local A", "0011223344556677")
        val second = first.copy(id = "87654321", name = "Local B")
        val state = UploadUiState(selectedProfile = "host", users = listOf(first, second), selectedUser = first.id)
            .withAccount("d2ZVRDMiEQA=")
        assertNull(state.targetUser)
        assertEquals(R.string.upload_ambiguous_psn, state.identityIssue?.message)
        assertEquals(second, state.copy(selectedUser = second.id).targetUser)
        val legacy = state.copy(users = listOf(first.copy(psnHex = null))).resolveUser()
        assertNull(legacy.targetUser)
        assertEquals(R.string.upload_psn_unavailable, legacy.identityIssue?.message)
        assertEquals(first.id, legacy.withAccount("").targetUser?.id)
        val wrong = state.copy(profiles = listOf("A", "B"), selectedProfile = null)
        assertEquals(UploadField.HOST, wrong.identityIssue?.field)
    }

    @Test fun settingsRefreshPreservesChecksOnlyForAnUnchangedSelectionAndDestination() {
        val (batch, files) = batch("$title/sdimg_SAVEDATAPlayer", "$title/$slot")
        val first = ConsoleUser(owner, "Local", "0011223344556677")
        val state = UploadUiState(selectedProfile = "host", users = listOf(first), members = mapOf(batch to files))
            .withAccount("d2ZVRDMiEQA=").toggleImports(batch, files.map { it.token }.toSet())
        assertNull(state.fileIssue)
        assertEquals(listOf(UploadField.PROTECTED, UploadField.NEW_GAME), state.issues.map { it.field })
        assertTrue(state.issues.all { it.field in state.fields })
        val accepted = state.copy(includeProtected = true, allowNew = true)
        assertTrue(accepted.ready)
        assertFalse(accepted.garlicConfigured)
        val afterSettings = accepted.refreshed(accepted.copy(garlicConfigured = true))
        assertTrue(afterSettings.ready && afterSettings.allowNew && afterSettings.includeProtected)
        assertTrue(afterSettings.withAccount("0x0011223344556677").ready)
        assertFalse(afterSettings.withAccount("123").allowNew)
        assertFalse(accepted.refreshed(accepted.copy(users = listOf(first.copy(name = "Changed")))).includeProtected)
        assertFalse(accepted.refreshed(accepted.copy(chosen = emptyMap())).allowNew)
        assertFalse(accepted.refreshed(accepted.copy(catalog = listOf(
            SaveEntry(11, title, EntryKind.SAVE, owner, 99, false),
        ))).allowNew)
        val save = SaveEntry(11, title, EntryKind.SAVE, owner, 99, true)
        val merge = accepted.copy(catalog = listOf(save), saves = listOf(save), versions = mapOf(11L to listOf("one")))
        assertTrue(merge.refreshed(merge).ready)
        assertFalse(merge.refreshed(merge.copy(versions = mapOf(11L to listOf("two")))).includeProtected)
    }

    @Test fun reuseConsoleDirectoryKeepsTheRequestedUploadAccount() {
        val existing = ConsoleUiState(phase = ConsolePhase.Browsing, accountId = "77")
        assertTrue(existing.sessionActive)
        assertEquals("77", existing.accountForUpload)
        val request = existing.copy(requestedAccount = "d2ZVRDMiEQA=")
        assertEquals("d2ZVRDMiEQA=", request.accountForUpload)
        assertEquals("77", request.accountId)
        assertTrue(request.sessionActive)
    }

    @Test fun fileCheckNeedsOnlyFilesAndEachMissingItemHasANavigationTarget() {
        val (batch, files) = batch(slot)
        val blank = UploadUiState(members = mapOf(batch to files))
        assertEquals(UploadField.FILES, blank.fileIssue?.field)
        val selected = blank.toggleImports(batch, setOf(files.single().token))
        assertNull(selected.fileIssue)
        assertEquals(listOf(UploadField.TITLE, UploadField.HOST), selected.issues.map { it.field })
        assertTrue(selected.issues.all { it.field in selected.fields })
        val manual = selected.copy(manual = true, manualTitle = title)
        assertEquals(UploadField.LOCAL_ID, manual.issues.first().field)
        assertFalse(manual.copy(manualOwner = "d2ZVRDMiEQA=", manualName = "Name", allowNew = true).ready)
        assertEquals(UploadField.NAME, manual.copy(manualOwner = owner).issues.first().field)
    }
}

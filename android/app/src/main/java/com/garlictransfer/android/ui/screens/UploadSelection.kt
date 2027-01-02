package com.garlictransfer.android.ui.screens

import com.garlictransfer.android.R
import com.garlictransfer.android.session.AccountIds
import com.garlictransfer.android.settings.ListenerMode
import com.garlictransfer.core.ddp.LanRoute
import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.localsaves.Game
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveInfo
import com.garlictransfer.core.localsaves.SlotKind

enum class UploadField { OVERVIEW, HOST, ACCOUNT, USER, LOCAL_ID, NAME, TITLE, PROTECTED, NEW_GAME, FILES, SETTINGS }
data class UploadIssue(val field: UploadField, val message: Int)

data class UploadUiState(
    val profiles: List<String> = emptyList(),
    val selectedProfile: String? = null,
    val listener: ListenerMode = ListenerMode.STANDARD,
    val knownTargets: Map<String, String> = emptyMap(),
    val targetOverride: String? = null,
    val users: List<ConsoleUser> = emptyList(),
    val saves: List<SaveEntry> = emptyList(),
    val selectedUser: String? = null,
    val selectedSaves: Set<Long> = emptySet(),
    val catalog: List<SaveEntry> = emptyList(),
    val imports: List<ImportedSave> = emptyList(),
    val expanded: Set<String> = emptySet(),
    val members: Map<ImportedSave, List<UploadMember>> = emptyMap(),
    val chosen: Map<ImportedSave, Set<String>> = emptyMap(),
    val manualTitle: String = "",
    val manualOwner: String = "",
    val manualName: String = "",
    val allowNew: Boolean = false,
    val includeProtected: Boolean = false,
    val loading: Boolean = false,
    val confirmation: String? = null,
    val validation: String? = null,
    val accountId: String = "",
    val manual: Boolean = false,
    val profileError: String? = null,
    val knownGames: Set<Game> = emptySet(),
    val staleDownloads: Set<Long> = emptySet(),
    val versions: Map<Long, List<String>> = emptyMap(),
    val useRemoteOracle: Boolean = true,
    val garlicConfigured: Boolean = false,
    val problems: List<UploadIssue> = emptyList(),
    val showRootDialog: Boolean = false,
    val checking: Boolean = false,
    val cancellable: Boolean = false,
    val message: String? = null,
)

/** Retain no paths to temporary extracted files. */
data class UploadMember(
    val token: String, val path: String, val title: String?, val owner: String?,
    val format: SaveFormat, val size: Long, val eligible: Boolean,
) {
    constructor(file: IncomingSave) : this(file.token, file.displayPath, file.title, file.owner,
        file.format, file.size, file.canUpload && file.title?.startsWith("PPSA") != false)
    fun isProtected(title: String) =
        SaveInfo.slot(title, path.substringAfterLast(" › ").substringAfterLast('/')) in setOf(SlotKind.PLAYER, SlotKind.SETTINGS)
}

internal val UploadUiState.selectedMembers get() = chosen.flatMap { (batch, tokens) ->
    members[batch].orEmpty().filter { it.token in tokens }
}

internal val UploadUiState.psn get() = AccountIds.parse(accountId)
internal val UploadUiState.targetIp: String get() =
    targetOverride ?: selectedProfile?.let { knownTargets[it.uppercase()] }.orEmpty()

internal val UploadUiState.expectedHost: String? get() =
    selectedProfile ?: knownTargets.entries.singleOrNull { it.value == targetIp }?.key

internal val UploadUiState.transferIssue: UploadIssue? get() {
    if (listener != ListenerMode.HIGH) return null
    val peer = LanRoute.ipv4(targetIp)
    return if (peer == null || !peer.isSiteLocalAddress && !peer.isLinkLocalAddress)
        UploadIssue(UploadField.HOST, R.string.lan_invalid_ip) else null
}
internal val UploadUiState.manualMode get() = manual && profiles.isEmpty() && selectedProfile == null

internal val UploadUiState.matchingUsers: List<ConsoleUser> get() {
    if (accountId.isBlank()) return users
    val account = psn ?: return emptyList()
    return users.filter { it.psnHex == account.hex }
}

internal val UploadUiState.targetUser: ConsoleUser? get() {
    if (accountId.isNotBlank() && psn == null) return null
    if (selectedProfile != null) return matchingUsers.singleOrNull { it.id == selectedUser }
    if (!manualMode || !manualOwner.matches(Regex("[a-f0-9]{8}")) || manualName.isBlank() || '\u0000' in manualName) return null
    return ConsoleUser(id = manualOwner, name = manualName.trim())
}

internal val UploadUiState.gameId get() = selectedMembers.mapNotNull { it.title }.distinct().singleOrNull() ?: manualTitle
internal val UploadUiState.targetGame get() = Game(targetUser?.id.orEmpty(), gameId)
internal val UploadUiState.newGame get() = targetGame.expectedEntries(catalog).isEmpty() && targetGame !in knownGames
internal val UploadUiState.needsProtected get() = selectedMembers.any { it.isProtected(gameId) }
internal val UploadUiState.showNewCheck get() = chosen.isNotEmpty() && targetUser != null &&
    gameId.matches(Regex("PPSA[0-9]{5}")) && newGame && selectedMembers.all { it.eligible }

/** Only the selection is relevant to the local file check. Identity and service checks come later. */
internal val UploadUiState.fileIssue: UploadIssue? get() {
    val missing = when {
        chosen.isNotEmpty() -> selectedMembers.size != chosen.values.sumOf { it.size } || selectedMembers.isEmpty()
        selectedSaves.isNotEmpty() -> !saves.map { it.id }.containsAll(selectedSaves)
        else -> return UploadIssue(UploadField.FILES, R.string.upload_select_any)
    }
    return if (missing) UploadIssue(UploadField.FILES, R.string.library_issue_changed) else null
}

internal val UploadUiState.identityIssue: UploadIssue? get() {
    if (accountId.isNotBlank() && psn == null) return UploadIssue(UploadField.ACCOUNT, R.string.console_account_invalid)
    if (manualMode) return when {
        !manualOwner.matches(Regex("[a-f0-9]{8}")) -> UploadIssue(UploadField.LOCAL_ID, R.string.upload_local_invalid)
        manualName.isBlank() || '\u0000' in manualName -> UploadIssue(UploadField.NAME, R.string.upload_name_missing)
        else -> null
    }
    return when {
        selectedProfile == null && profiles.isNotEmpty() -> UploadIssue(UploadField.HOST, R.string.upload_pick_host)
        selectedProfile == null -> UploadIssue(UploadField.HOST, R.string.upload_choose_owner)
        profileError != null -> UploadIssue(UploadField.HOST, R.string.upload_profile_unreadable)
        users.isEmpty() -> UploadIssue(UploadField.HOST, R.string.upload_no_users)
        targetUser != null -> null
        accountId.isNotBlank() && matchingUsers.isEmpty() -> UploadIssue(UploadField.ACCOUNT,
            if (users.any { it.psnHex == null }) R.string.upload_psn_unavailable else R.string.upload_psn_mismatch)
        accountId.isNotBlank() -> UploadIssue(UploadField.USER, R.string.upload_ambiguous_psn)
        else -> UploadIssue(UploadField.USER, R.string.upload_pick_user)
    }
}

internal val UploadUiState.issues: List<UploadIssue> get() = buildList {
    val fileProblem = fileIssue
    fileProblem?.let(::add)
    if (chosen.isNotEmpty() && fileProblem == null) {
        val files = selectedMembers
        if (files.any { !it.eligible }) {
            add(UploadIssue(UploadField.FILES, R.string.upload_need_image))
        }
        val mixed = files.mapNotNull { it.title }.distinct().size > 1 || files.mapNotNull { it.owner }.distinct().size > 1
        if (mixed) add(UploadIssue(UploadField.FILES, R.string.upload_one_game))
        else if (!gameId.matches(Regex("PPSA[0-9]{5}"))) {
            add(if (files.none { it.title != null }) UploadIssue(UploadField.TITLE, R.string.upload_title_hint)
                else UploadIssue(UploadField.FILES, R.string.upload_not_ps5))
        }
    }
    identityIssue?.let(::add)
    val user = targetUser ?: return@buildList
    if (chosen.isEmpty()) {
        if (selectedSaves.any { it in staleDownloads }) add(UploadIssue(UploadField.HOST, R.string.upload_stale))
        if (selectedSaves.isNotEmpty() && saves.any { it.id in selectedSaves && !it.owner.equals(user.id, true) }) {
            add(UploadIssue(UploadField.USER, R.string.library_issue_identity))
        }
        return@buildList
    }
    if (isNotEmpty()) return@buildList
    if (selectedMembers.any { it.owner != null && !user.id.equals(it.owner, true) }) {
        add(UploadIssue(if (manualMode) UploadField.LOCAL_ID else UploadField.USER, R.string.library_issue_identity))
        return@buildList
    }
    if (!newGame) {
        val expected = targetGame.expectedEntries(catalog)
        if (expected.any { it in staleDownloads }) {
            add(UploadIssue(UploadField.HOST, R.string.upload_stale))
        } else if (expected.isEmpty() || expected != targetGame.expectedEntries(saves)) {
            add(UploadIssue(UploadField.HOST, R.string.upload_complete_download))
        }
    }
    if (needsProtected && !includeProtected) add(UploadIssue(UploadField.PROTECTED, R.string.library_preserve))
    if (newGame && !allowNew) add(UploadIssue(UploadField.NEW_GAME, R.string.upload_new_hint))
}

internal val UploadUiState.problem get() = issues.firstOrNull()?.message
internal val UploadUiState.ready get() = !checking && !loading && issues.isEmpty()

internal fun UploadUiState.resetApprovals() = copy(allowNew = false, includeProtected = false, problems = emptyList())

/** Preserve a previous explicit choice among matches, but never silently switch to a different account. */
internal fun UploadUiState.resolveUser(): UploadUiState {
    val matches = matchingUsers
    val match = matches.singleOrNull { it.id == selectedUser } ?: matches.singleOrNull()
    return copy(selectedUser = match?.id, selectedSaves = selectedSaves.filterTo(mutableSetOf()) { id ->
        saves.any { it.id == id && it.owner.equals(match?.id, true) }
    })
}

internal fun UploadUiState.withAccount(value: String): UploadUiState {
    val changed = value.isNotBlank() && AccountIds.parse(value) != psn
    val next = copy(accountId = value.trim(), selectedUser = if (changed) null else selectedUser).resolveUser()
    return if (next.psn == psn && next.targetUser == targetUser) next else next.resetApprovals()
}

internal fun UploadUiState.withProfile(host: String?, account: String = accountId): UploadUiState {
    if (host == selectedProfile) return withAccount(account)
    return copy(selectedProfile = host, selectedUser = null, selectedSaves = emptySet(), accountId = account, targetOverride = null,
        users = emptyList(), catalog = emptyList(), saves = emptyList(), manual = false,
        knownGames = emptySet(), staleDownloads = emptySet(), versions = emptyMap(), profileError = null).resetApprovals()
}

/** A settings visit must not revoke consent. A changed file, game, host or console user must. */
internal fun UploadUiState.refreshed(next: UploadUiState): UploadUiState {
    val updated = next.resolveUser()
    val game = targetGame
    val ids = game.expectedEntries(catalog)
    val unchanged = selectedProfile == updated.selectedProfile && expectedHost == updated.expectedHost && targetUser == updated.targetUser &&
        psn == updated.psn && game == updated.targetGame && chosen == updated.chosen &&
        selectedSaves == updated.selectedSaves && selectedMembers == updated.selectedMembers &&
        newGame == updated.newGame && ids == game.expectedEntries(updated.catalog) &&
        ids.all { versions[it] == updated.versions[it] && (it in staleDownloads) == (it in updated.staleDownloads) }
    return if (unchanged) updated else updated.resetApprovals()
}

internal fun UploadUiState.toggleImports(batch: ImportedSave, tokens: Set<String>): UploadUiState {
    val valid = members[batch].orEmpty().map { it.token }.toSet()
    if (tokens.isEmpty() || !valid.containsAll(tokens)) return this
    val old = chosen[batch].orEmpty()
    val next = if (old.containsAll(tokens)) old - tokens else old + tokens
    val changed = if (next.isEmpty()) chosen - batch else chosen + (batch to next)
    return copy(chosen = changed, selectedSaves = emptySet(),
        manualTitle = if (changed.isEmpty()) "" else manualTitle).resetApprovals()
}

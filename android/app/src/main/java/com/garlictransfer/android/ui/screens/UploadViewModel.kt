package com.garlictransfer.android.ui.screens

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garlictransfer.android.R
import com.garlictransfer.android.db.AndroidSqlDbFactory
import com.garlictransfer.android.root.PortLease
import com.garlictransfer.android.root.RootHelper
import com.garlictransfer.android.session.ConsoleLan
import com.garlictransfer.android.session.Profiles
import com.garlictransfer.android.settings.AppSettings
import com.garlictransfer.android.settings.ListenerMode
import com.garlictransfer.android.settings.TransferMode
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.android.upload.UploadController
import com.garlictransfer.android.upload.UploadService
import com.garlictransfer.android.upload.UploadState
import com.garlictransfer.android.upload.isActive
import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.DiscoveredConsole
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.localsaves.CheckedFile
import com.garlictransfer.core.localsaves.Game
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.LocalEntry
import com.garlictransfer.core.localsaves.LocalSaves
import com.garlictransfer.core.localsaves.SaveChecks
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.UploadSnapshot
import com.garlictransfer.core.metadata.Metadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UploadViewModel(application: Application) : AndroidViewModel(application) {
    var ui by mutableStateOf(UploadUiState())
        private set

    // Changes come from the main thread and from IO work: one lock for all.
    private val lock = Any()
    private var loading: Job? = null
    private var preparing: Job? = null
    @Volatile private var prepared: UploadController.Prepared? = null
    private fun update(change: (UploadUiState) -> UploadUiState) {
        synchronized(lock) { ui = change(ui) }
    }

    // Reads the profile's metadata.db and manifests: off the main thread.
    fun refresh() {
        if (ui.checking) return
        loading?.cancel()
        update { it.copy(loading = true) }
        loading = viewModelScope.launch(Dispatchers.IO) {
            try {
                load { ensureActive() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                update { it.copy(loading = false, message = explainSaveError(getApplication(), failure)) }
            }
        }
    }

    private fun load(check: () -> Unit) {
        val context = getApplication<Application>()
        val settings = AppSettings.load(context)
        val listener = settings.transferMode.listener()
        val knownTargets = KnownConsoles.identities(context)
        val batches = Profiles.imports(context).list()
        val profiles = Profiles.available(context)
        val previous = ui.selectedProfile
        // Multiple PS5s must be disambiguated by the user. Never fall back to the first in a list.
        val selected = if (previous == null) profiles.singleOrNull() else previous.takeIf { it in profiles }
        var catalog = emptyList<SaveEntry>()
        var users = emptyList<ConsoleUser>()
        var local = emptyList<LocalEntry>()
        var revisions = emptyMap<Game, String>()
        var error: String? = null
        if (selected != null) {
            try {
                val dir = Profiles.dir(context, selected)
                LocalSaves.locked(dir) {
                    val inventory = AndroidSqlDbFactory.open(Profiles.metadata(context, selected)).use { db ->
                        revisions = Game.revisions(db)
                        Metadata.readInventory(db, emptySet())
                    }
                    catalog = inventory.first
                    users = inventory.second
                    // The first browse gives us users even when no game has ever been downloaded.
                    local = LocalSaves.inventory(dir, allowEmpty = true)
                }
            } catch (failure: Exception) {
                error = explainSaveError(context, failure)
            }
        }
        val stale = local.filter { it.downloadedRevision != null && it.downloadedRevision != revisions[it.game] }
            .map { it.id }.toSet()
        val complete = local.filter { it.complete }.associateBy { it.id }
        val saves = catalog.filter { it.kind == EntryKind.SAVE }.mapNotNull { row ->
            val entry = complete[row.id] ?: return@mapNotNull null
            if (!row.owner.equals(entry.owner, true) || !row.title.equals(entry.title, true)) return@mapNotNull null
            row.copy(downloaded = true, size = entry.files.sumOf { it.size })
        }
        val ids = batches.map { it.id }.toSet()
        val versions = local.associate { entry -> entry.id to entry.files.map { it.path + "/" + it.sha256 } }
        update { current ->
            check()
            val next = current.withProfile(selected).copy(
                loading = false, profiles = profiles, users = users, saves = saves, catalog = catalog,
                listener = listener, knownTargets = knownTargets,
                knownGames = local.map { it.game }.toSet() + revisions.keys, staleDownloads = stale,
                versions = versions, profileError = error,
                imports = batches, members = current.members.filterKeys { it in batches },
                expanded = current.expanded.intersect(ids), chosen = current.chosen.filterKeys { it in batches },
                useRemoteOracle = settings.useRemoteOracle, garlicConfigured = settings.workerKey.isNotBlank(),
            )
            current.refreshed(next)
        }
    }

    fun selectProfile(hostId: String) {
        if (ui.checking || ui.loading || hostId == ui.selectedProfile || hostId !in ui.profiles) return
        update { it.withProfile(hostId) }
        refresh()
    }

    /** The upload screen reloads this exact profile on re-entry. */
    fun useConsole(console: DiscoveredConsole, accountId: String) {
        if (ui.checking) return
        update { it.withProfile(console.hostId, accountId).copy(manual = false, problems = emptyList(), targetOverride = console.host) }
    }

    fun targetIp(value: String) = update { current ->
        val host = value.replace(',', '.').filterNot(Char::isWhitespace).take(32)
        if (current.checking || current.targetIp == host) current
        else current.copy(targetOverride = host).resetApprovals()
    }

    fun account(value: String) = update { it.withAccount(value) }
    fun manual(value: Boolean) = update {
        if (it.manual == value || it.profiles.isNotEmpty()) it else it.copy(manual = value).resetApprovals()
    }

    fun selectUser(id: String) = update { state ->
        if (id == state.selectedUser || state.matchingUsers.none { it.id == id }) state
        else state.copy(selectedUser = id, selectedSaves = emptySet()).resetApprovals()
    }

    fun toggleSave(id: Long) = update { state ->
        if (state.saves.none { it.id == id && it.owner.equals(state.targetUser?.id, true) }) state
        else state.copy(chosen = emptyMap(), selectedSaves = if (id in state.selectedSaves) state.selectedSaves - id
            else state.selectedSaves + id).resetApprovals()
    }

    fun expand(batch: ImportedSave) {
        if (ui.checking || ui.loading) return
        if (batch in ui.members) {
            update { it.copy(expanded = if (batch.id in it.expanded) it.expanded - batch.id else it.expanded + batch.id) }
            return
        }
        val context = getApplication<Application>()
        update { it.copy(loading = true) }
        loading = viewModelScope.launch(Dispatchers.IO) {
            try {
                val files = SaveInbox(Profiles.scratch(context), check = { ensureActive() }).use { box ->
                    Profiles.imports(context).open(batch, box) { ensureActive() }.map { UploadMember(it) }
                }
                update { it.copy(members = it.members + (batch to files), expanded = it.expanded + batch.id) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                update { it.copy(message = explainSaveError(context, error)) }
            } finally {
                update { it.copy(loading = false) }
            }
        }
    }

    fun selectImport(batch: ImportedSave, tokens: Set<String>) = update { it.toggleImports(batch, tokens) }
    fun clearImports() = update { it.copy(chosen = emptyMap(), manualTitle = "").resetApprovals() }
    fun title(value: String) = update {
        val next = value.trim().uppercase()
        if (it.manualTitle == next) it else it.copy(manualTitle = next).resetApprovals()
    }
    fun owner(value: String) = update {
        val next = value.trim().lowercase()
        if (it.manualOwner == next) it else it.copy(manualOwner = next).resetApprovals()
    }
    fun userName(value: String) = update {
        if (it.manualName == value) it else it.copy(manualName = value).resetApprovals()
    }
    fun allowNew(value: Boolean) = update { it.copy(allowNew = value) }
    fun allowProtected(value: Boolean) = update { it.copy(includeProtected = value) }

    fun checkFiles() = validate(filesOnly = true, forTransfer = false)
    fun prepare(forTransfer: Boolean) = validate(filesOnly = false, forTransfer = forTransfer)

    private fun validate(filesOnly: Boolean, forTransfer: Boolean) {
        val state = ui
        if (state.checking || state.loading || UploadController.state.value.isActive()) return
        val problems = when {
            filesOnly -> listOfNotNull(state.fileIssue)
            forTransfer -> state.issues + listOfNotNull(state.transferIssue)
            else -> state.issues
        }
        if (problems.isNotEmpty()) {
            update { it.copy(problems = problems) }
            return
        }
        val context = getApplication<Application>()
        val profile = state.selectedProfile?.let { Profiles.dir(context, it) }
        update { it.copy(checking = true, cancellable = true, message = null, problems = emptyList()) }
        preparing = viewModelScope.launch(Dispatchers.IO) {
            var snapshot: UploadSnapshot? = null
            try {
                val cache = Profiles.scratch(context)
                if (filesOnly) {
                    val checked = if (state.chosen.isNotEmpty()) {
                        SaveChecks.imported(Profiles.imports(context), state.chosen, cache) { ensureActive() }
                    } else SaveChecks.downloaded(requireNotNull(profile), state.selectedSaves) { ensureActive() }
                    ensureActive()
                    val result = fileSummary(context, checked)
                    update { it.copy(validation = result) }
                    return@launch
                }
                val user = requireNotNull(state.targetUser)
                if (forTransfer && missingService(AppSettings.load(context))) return@launch
                snapshot = if (state.chosen.isNotEmpty()) {
                    UploadSnapshot.prepareImported(AndroidSqlDbFactory, profile, user.id, user.name, state.gameId,
                        Profiles.imports(context), state.chosen, cache, state.allowNew, state.includeProtected) { ensureActive() }
                } else {
                    UploadSnapshot.prepare(AndroidSqlDbFactory, requireNotNull(profile), user.id, user.name,
                        state.selectedSaves.sorted(), cache) { ensureActive() }
                }
                snapshot.checkDestination(AndroidSqlDbFactory, profile, user)
                val summary = state.summary(context, snapshot)
                ensureActive()
                if (forTransfer) {
                    val target = if (state.listener == ListenerMode.HIGH) {
                        ConsoleLan.verify(context, state.targetIp, state.expectedHost).console
                    } else null
                    ensureActive()
                    if (target != null) KnownConsoles.remember(context, listOf(target))
                    val destination = if (target == null) context.getString(state.listener.label) else
                        context.getString(R.string.lan_confirm, target.host, target.hostId)
                    prepared = UploadController.Prepared(snapshot, user, state.listener, target)
                    snapshot = null
                    update { it.copy(confirmation = "$destination\n\n$summary", cancellable = false) }
                } else update { it.copy(validation = context.getString(R.string.upload_verified, summary)) }
            } catch (_: CancellationException) {
                update { it.copy(message = context.getString(R.string.library_cancelled)) }
            } catch (failure: Exception) {
                update { it.copy(validation = context.getString(R.string.library_error, explainSaveError(context, failure))) }
            } finally {
                snapshot?.close()
            }
        }.apply { invokeOnCompletion { if (prepared == null) update { it.copy(checking = false, cancellable = false) } } }
    }

    private fun fileSummary(context: Context, files: List<CheckedFile>): String = buildString {
        append(context.getString(R.string.upload_files_checked, files.size, formatBytes(files.sumOf { it.size })))
        for (file in files.take(60)) {
            append("\n\n").append(file.path).append("\n")
            append(context.getString(file.format.label())).append(" · ").append(formatBytes(file.size))
            append("\nSHA-256  ").append(file.sha256)
        }
        if (files.size > 60) append("\n").append(context.getString(R.string.upload_check_more, files.size - 60))
    }

    private fun missingService(settings: AppSettings): Boolean {
        val missing = settings.useRemoteOracle && settings.workerKey.isBlank()
        if (missing) update {
            it.copy(garlicConfigured = false, useRemoteOracle = true,
                problems = listOf(UploadIssue(UploadField.SETTINGS, R.string.garlic_key_missing)))
        }
        return missing
    }

    fun dismissProblems() = update { it.copy(problems = emptyList()) }
    fun dismissValidation() = update { it.copy(validation = null) }
    fun cancelPreparation() { preparing?.cancel() }

    private fun discard() {
        val old = prepared
        prepared = null
        update { it.copy(confirmation = null, checking = false, showRootDialog = false) }
        if (old != null) viewModelScope.launch(Dispatchers.IO) { old.snapshot.close() }
    }

    override fun onCleared() {
        prepared?.snapshot?.close()
        super.onCleared()
    }

    fun onStartClicked() {
        val item = prepared ?: return
        val state = ui
        if (state.confirmation == null) return
        update { it.copy(confirmation = null) }
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                val settings = withContext(Dispatchers.IO) {
                    val profile = state.selectedProfile?.let { Profiles.dir(context, it) }
                    item.snapshot.checkDestination(AndroidSqlDbFactory, profile, item.user)
                    AppSettings.load(context)
                }
                if (missingService(settings)) discard() else startConfirmed(settings, item.listener)
            } catch (failure: Exception) {
                discard()
                update { it.copy(validation = context.getString(R.string.library_error, explainSaveError(context, failure))) }
            }
        }
    }

    private fun startConfirmed(settings: AppSettings, mode: ListenerMode) {
        if (mode != ListenerMode.ROOT) {
            startWithoutRoot()
        } else if (settings.transferMode != TransferMode.ROOT) {
            discard()
            refresh()
        } else if (settings.rootNoticeHidden && settings.uploadWithRoot) {
            onDialogRoot(false)
        } else {
            update { it.copy(showRootDialog = true) }
        }
    }

    private fun startWithoutRoot() {
        if (!PortLease.reserve(UploadService.PORT_HOLDER)) {
            discard()
            update { it.copy(message = getApplication<Application>().getString(R.string.ports_busy)) }
            return
        }
        UploadController.reset()
        launchService()
    }

    fun onDialogRoot(dontShowAgain: Boolean) {
        if (prepared?.listener != ListenerMode.ROOT) return
        update { it.copy(showRootDialog = false) }
        // The log starts here: what root answers stays readable in it.
        UploadController.reset()
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            if (dontShowAgain) runCatching { persistRootNotice() }
            if (!PortLease.reserve(UploadService.PORT_HOLDER)) {
                discard()
                update { it.copy(message = context.getString(R.string.ports_busy)) }
                return@launch
            }
            if (!RootHelper.isRootAvailable()) {
                PortLease.free(UploadService.PORT_HOLDER)
                RootHelper.diagnostics(context).forEach(UploadController::appendLog)
                discard()
                update { it.copy(message = rootRefusedMessage(context)) }
                return@launch
            }
            // The stock ports when the kernel allows it, else iptables (older kernels).
            val mode = PortLease.open(context, UploadController::appendLog)
            if (mode == null) {
                PortLease.free(UploadService.PORT_HOLDER)
                discard()
                update { it.copy(message = context.getString(R.string.root_open_failed)) }
                return@launch
            }
            UploadController.portMode = mode
            launchService()
        }
    }

    fun onDialogCancel() = discard()

    fun stopTransfer() {
        getApplication<Application>().startService(UploadService.stopIntent(getApplication()))
    }

    fun consumeMessage() {
        update { it.copy(message = null) }
    }

    private fun persistRootNotice() {
        val context = getApplication<Application>()
        val settings = AppSettings.load(context)
        AppSettings.save(context, settings.copy(rootNoticeHidden = true, uploadWithRoot = true))
    }

    private fun launchService() {
        val context = getApplication<Application>()
        val item = prepared
        prepared = null
        val started = item != null && runCatching {
            val ticket = UploadController.offer(item)
            try {
                UploadController.setState(UploadState.Preparing)
                checkNotNull(context.startForegroundService(UploadService.startIntent(context, ticket)))
            } catch (failure: Exception) {
                UploadController.take(ticket)?.snapshot?.close()
                throw failure
            }
        }.onFailure { UploadController.setState(UploadState.Error(it.message ?: it.javaClass.simpleName)) }.isSuccess
        update { it.copy(checking = false) }
        // Nothing hosts the upload: the ports must not stay open.
        if (!started) {
            UploadController.takePortMode()?.let { mode -> PortLease.close(context, mode) }
            PortLease.free(UploadService.PORT_HOLDER)
        }
    }
}

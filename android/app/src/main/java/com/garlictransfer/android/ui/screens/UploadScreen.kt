package com.garlictransfer.android.ui.screens

import android.content.Context
import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garlictransfer.android.R
import com.garlictransfer.android.db.AndroidSqlDbFactory
import com.garlictransfer.android.root.PortLease
import com.garlictransfer.android.root.Ports
import com.garlictransfer.android.root.RootHelper
import com.garlictransfer.android.root.RootManager
import com.garlictransfer.android.root.RootState
import com.garlictransfer.android.session.Profiles
import com.garlictransfer.android.settings.AppSettings
import com.garlictransfer.android.ui.LocalSnackbarHostState
import com.garlictransfer.android.ui.components.CopyLogButton
import com.garlictransfer.android.ui.components.EmptyState
import com.garlictransfer.android.ui.components.LogView
import com.garlictransfer.android.ui.components.RootNoticeDialog
import com.garlictransfer.android.ui.components.SectionCard
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.android.upload.UploadController
import com.garlictransfer.android.upload.UploadService
import com.garlictransfer.android.upload.UploadState
import com.garlictransfer.android.upload.isActive
import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.EntryKind
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.LocalSaves
import com.garlictransfer.core.localsaves.UploadSnapshot
import com.garlictransfer.core.metadata.Metadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

data class UploadUiState(
    val profiles: List<String> = emptyList(),
    val selectedProfile: String? = null,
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
    val lowPortsBlocked: Boolean = true,
    val rootState: RootState = RootState.NONE,
    val requestingRoot: Boolean = false,
    val showRootDialog: Boolean = false,
    val checking: Boolean = false,
    val message: String? = null,
)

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
        val batches = Profiles.imports(context).list()
        // Publish imports before hashing the downloaded profile. A broken profile must not hide them.
        check()
        val ids = batches.map { it.id }.toSet()
        update { it.copy(imports = batches, members = it.members.filterKeys { batch -> batch.id in ids && batch in batches },
            expanded = it.expanded.intersect(ids), chosen = it.chosen.filterKeys { batch -> batch in batches }) }
        val profiles = Profiles.available(context)
        val selected = ui.selectedProfile?.takeIf { it in profiles } ?: profiles.firstOrNull()
        var catalog = emptyList<SaveEntry>()
        var users = emptyList<ConsoleUser>()
        var saves = emptyList<SaveEntry>()
        if (selected != null) {
            runCatching {
                val dir = Profiles.dir(context, selected)
                LocalSaves.locked(dir) {
                    AndroidSqlDbFactory.open(Profiles.metadata(context, selected)).use { db ->
                        val inventory = Metadata.readInventory(db, emptySet())
                        catalog = inventory.first
                        users = inventory.second
                        val local = LocalSaves.inventory(dir).filter { it.complete }.associateBy { it.id }
                        saves = catalog.filter { it.kind == EntryKind.SAVE && it.id in local }
                            .map { row ->
                                val entry = local.getValue(row.id)
                                row.copy(downloaded = true, title = entry.title, owner = entry.owner, size = entry.files.sumOf { it.size })
                            }
                    }
                }
            }
        }
        val blocked = Ports.lowPortsBlocked()
        val root = RootHelper.state(getApplication())
        check()
        update { current ->
            val sameProfile = selected == current.selectedProfile
            val user = current.selectedUser?.takeIf { id -> sameProfile && users.any { it.id == id } } ?: users.singleOrNull()?.id
            current.copy(
                profiles = profiles, catalog = catalog, loading = false,
                allowNew = false, includeProtected = false,
                selectedProfile = selected,
                users = users,
                saves = saves,
                selectedUser = user,
                selectedSaves = current.selectedSaves.filter { id ->
                    sameProfile && saves.any { it.id == id && it.owner.equals(user, true) }
                }.toSet(),
                lowPortsBlocked = blocked,
                rootState = root,
            )
        }
    }

    /** Shows the Magisk / KernelSU / APatch prompt now, before the upload. */
    fun grantRoot() {
        if (ui.requestingRoot) return
        update { it.copy(requestingRoot = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val granted = RootHelper.requestRoot()
            val context = getApplication<Application>()
            if (granted) PortLease.cleanUp(context)
            if (!granted) RootHelper.diagnostics(context).forEach(UploadController::appendLog)
            update {
                it.copy(
                    requestingRoot = false,
                    rootState = if (granted) RootState.GRANTED else RootHelper.state(context),
                    message = if (granted) context.getString(R.string.root_granted) else rootRefusedMessage(context),
                )
            }
        }
    }

    fun selectProfile(hostId: String) {
        if (ui.checking || ui.loading) return
        update { it.copy(selectedProfile = hostId, selectedUser = null, selectedSaves = emptySet(),
            users = emptyList(), catalog = emptyList(), saves = emptyList(), allowNew = false, includeProtected = false) }
        refresh()
    }

    fun selectUser(id: String) {
        if (id != ui.selectedUser) update {
            it.copy(selectedUser = id, selectedSaves = emptySet(), allowNew = false, includeProtected = false)
        }
    }

    fun toggleSave(id: Long) {
        update { it.copy(chosen = emptyMap(), selectedSaves = if (id in it.selectedSaves) it.selectedSaves - id else it.selectedSaves + id) }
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
    fun clearImports() = update { it.copy(chosen = emptyMap(), manualTitle = "", allowNew = false, includeProtected = false) }
    fun title(value: String) = update { it.copy(manualTitle = value.trim().uppercase().take(32), allowNew = false, includeProtected = false) }
    fun owner(value: String) = update { it.copy(manualOwner = value.trim().lowercase().take(32), allowNew = false) }
    fun userName(value: String) = update { it.copy(manualName = value.take(64)) }
    fun allowNew(value: Boolean) = update { it.copy(allowNew = value) }
    fun allowProtected(value: Boolean) = update { it.copy(includeProtected = value) }

    fun prepare(forTransfer: Boolean) {
        val state = ui
        val context = getApplication<Application>()
        if (!state.ready || UploadController.state.value.isActive()) return
        val user = state.targetUser ?: return
        val profile = state.selectedProfile?.let { Profiles.dir(context, it) }
        update { it.copy(checking = true, message = null) }
        preparing = viewModelScope.launch(Dispatchers.IO) {
            var snapshot: UploadSnapshot? = null
            try {
                val cache = Profiles.scratch(context)
                snapshot = if (state.chosen.isNotEmpty()) {
                    UploadSnapshot.prepareImported(AndroidSqlDbFactory, profile, user.id, user.name, state.gameId,
                        Profiles.imports(context), state.chosen, cache, state.allowNew, state.includeProtected) { ensureActive() }
                } else {
                    UploadSnapshot.prepare(AndroidSqlDbFactory, requireNotNull(profile), user.id, user.name,
                        state.selectedSaves.sorted(), cache) { ensureActive() }
                }
                val summary = state.summary(context, snapshot)
                ensureActive()
                if (forTransfer) {
                    prepared = UploadController.Prepared(snapshot, user)
                    snapshot = null
                    update { it.copy(confirmation = summary) }
                } else update { it.copy(validation = context.getString(R.string.upload_verified, summary)) }
            } catch (_: CancellationException) {
                update { it.copy(message = context.getString(R.string.library_cancelled)) }
            } catch (failure: Exception) {
                update { it.copy(validation = context.getString(R.string.library_error, explainSaveError(context, failure))) }
            } finally {
                snapshot?.close()
            }
        }.apply { invokeOnCompletion { if (prepared == null) update { it.copy(checking = false) } } }
    }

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
        if (prepared == null || ui.confirmation == null) return
        update { it.copy(confirmation = null) }
        val settings = AppSettings.load(getApplication())
        // Volunteer workers need the GarlicSaves key: say so before anything.
        if (settings.useRemoteOracle && settings.workerKey.isBlank()) {
            discard()
            update { it.copy(message = getApplication<Application>().getString(R.string.garlic_key_missing)) }
            return
        }
        val blocked = Ports.lowPortsBlocked()
        update { it.copy(lowPortsBlocked = blocked) }
        if (blocked && settings.rootNoticeHidden && settings.uploadWithRoot && RootHelper.state(getApplication()) != RootState.NONE) {
            onDialogRoot(false)
        } else if (blocked && settings.rootNoticeHidden && !settings.uploadWithRoot) {
            onDialogTryWithoutRoot(false)
        } else if (blocked) {
            update { it.copy(showRootDialog = true) }
        } else {
            // The phone lets apps use these ports: no root needed.
            startWithoutRoot()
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
        persistRootNotice(dontShowAgain, withRoot = true)
        update { it.copy(showRootDialog = false) }
        // The log starts here: what root answers stays readable in it.
        UploadController.reset()
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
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
            update { it.copy(rootState = RootState.GRANTED, lowPortsBlocked = false) }
            launchService()
        }
    }

    fun onDialogTryWithoutRoot(dontShowAgain: Boolean) {
        persistRootNotice(dontShowAgain, withRoot = false)
        update { it.copy(showRootDialog = false) }
        startWithoutRoot()
    }

    fun onDialogCancel() = discard()

    fun stopTransfer() {
        getApplication<Application>().startService(UploadService.stopIntent(getApplication()))
    }

    fun consumeMessage() {
        update { it.copy(message = null) }
    }

    private fun persistRootNotice(hidden: Boolean, withRoot: Boolean) {
        if (!hidden) return
        val context = getApplication<Application>()
        val settings = AppSettings.load(context)
        AppSettings.save(context, settings.copy(rootNoticeHidden = true, uploadWithRoot = withRoot))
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

@Composable
fun UploadScreen(vm: UploadViewModel = viewModel(), onOpenLibrary: (String?, ImportedSave?) -> Unit) {
    val ui = vm.ui
    val uploadState by UploadController.state.collectAsState()
    val uploadLog by UploadController.log.collectAsState()
    val snackbar = LocalSnackbarHostState.current
    val context = LocalContext.current
    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    val enabled = !uploadState.isActive() && !ui.checking && !ui.loading
    ui.validation?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissValidation,
            title = { Text(stringResource(R.string.library_result)) },
            text = { Text(message, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = vm::dismissValidation) { Text(stringResource(R.string.library_close)) }
            },
        )
    }
    ui.confirmation?.let { summary ->
        AlertDialog(
            onDismissRequest = vm::onDialogCancel,
            title = { Text(stringResource(R.string.upload_confirm_title)) },
            text = {
                Text(summary + "\n\n" + stringResource(R.string.upload_confirm_risk), modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { Button(onClick = vm::onStartClicked) { Text(stringResource(R.string.upload_start)) } },
            dismissButton = { TextButton(onClick = vm::onDialogCancel) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (ui.showRootDialog) {
        RootNoticeDialog(
            onContinueWithRoot = vm::onDialogRoot,
            onTryWithoutRoot = vm::onDialogTryWithoutRoot,
            onCancel = vm::onDialogCancel,
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (uploadState.isActive()) {
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.SportsEsports, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.upload_instructions),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        item {
            SectionCard {
                if (ui.profiles.isNotEmpty()) ProfilePicker(
                    profiles = ui.profiles,
                    selected = ui.selectedProfile,
                    onSelect = { if (enabled) vm.selectProfile(it) },
                )
                OutlinedButton(
                    onClick = { onOpenLibrary(ui.selectedProfile, null) },
                    enabled = enabled, modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.upload_import_local)) }
                Text(stringResource(R.string.upload_import_hint), style = MaterialTheme.typography.bodySmall)
            }
        }

        if (ui.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (ui.selectedProfile != null && ui.users.isEmpty()) {
            item { Text(stringResource(R.string.upload_no_users), color = MaterialTheme.colorScheme.error) }
        }
        if (ui.imports.isNotEmpty()) {
            item { Text(stringResource(R.string.library_imports, ui.imports.size), style = MaterialTheme.typography.titleMedium) }
            importedUploadRows(ui, vm, enabled) { onOpenLibrary(ui.selectedProfile, it) }
        }

        if (ui.users.isNotEmpty()) {
            item {
                SectionCard {
                    Text(stringResource(R.string.upload_pick_user), style = MaterialTheme.typography.titleSmall)
                    ui.users.forEach { user ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = ui.selectedUser == user.id,
                                    enabled = enabled,
                                    onClick = { vm.selectUser(user.id) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = ui.selectedUser == user.id,
                                onClick = { vm.selectUser(user.id) },
                                enabled = enabled,
                            )
                            // Name above the ID: a long PSN name never pushes the ID off screen.
                            Column(modifier = Modifier.weight(1f)) {
                                Text(user.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    user.id,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (ui.chosen.isNotEmpty()) item { ImportDestination(ui, vm, enabled) }
        if (ui.saves.isNotEmpty()) {
            item {
                SectionCard {
                    Text(stringResource(R.string.upload_pick_saves), style = MaterialTheme.typography.titleSmall)
                    ui.saves.forEach { save ->
                        val selectable = enabled && save.owner.equals(ui.selectedUser, true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = save.id in ui.selectedSaves,
                                    enabled = selectable,
                                    onClick = { vm.toggleSave(save.id) },
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = save.id in ui.selectedSaves,
                                onCheckedChange = { vm.toggleSave(save.id) },
                                enabled = selectable,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(save.title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${formatBytes(save.size)} · ${ownerName(ui.users, save.owner)}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        } else if (ui.imports.isEmpty() && !ui.loading) {
            item { EmptyState(Icons.Outlined.CloudUpload, stringResource(R.string.upload_empty)) }
        }

        if (ui.lowPortsBlocked) {
            item { RootBanner(ui.rootState, ui.requestingRoot, onGrant = vm::grantRoot) }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val ready = enabled && ui.ready
                OutlinedButton(onClick = { vm.prepare(false) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (ui.checking) R.string.library_working else R.string.upload_snapshot_check))
                }
                Button(
                    onClick = { vm.prepare(true) },
                    enabled = ready,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.upload_start))
                }
                if (ui.checking && ui.confirmation == null && !ui.showRootDialog) {
                    TextButton(onClick = vm::cancelPreparation) { Text(stringResource(R.string.cancel)) }
                }
                if (uploadState.isActive()) {
                    OutlinedButton(onClick = vm::stopTransfer, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.upload_stop))
                    }
                }
            }
        }

        if (uploadState !is UploadState.Idle || uploadLog.isNotEmpty()) {
            item {
                SectionCard {
                    Text(uploadStateLabel(uploadState), style = MaterialTheme.typography.titleSmall)
                    if (uploadState is UploadState.Done || uploadState is UploadState.Error) {
                        Text(
                            uploadStateMessage(uploadState),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uploadState is UploadState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (uploadState.isActive()) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (uploadState is UploadState.PowerRequired) {
                        Text(
                            stringResource(R.string.upload_power_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = { UploadController.signalPower(context) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.upload_send_power))
                        }
                    }
                    LogView(uploadLog)
                    CopyLogButton(uploadLog)
                }
            }
        }
    }
}

@Composable
private fun uploadStateLabel(state: UploadState): String = when (state) {
    is UploadState.Idle -> stringResource(R.string.upload_state_idle)
    is UploadState.Preparing -> stringResource(R.string.upload_state_preparing)
    is UploadState.Hosting -> stringResource(R.string.upload_state_hosting)
    is UploadState.PowerRequired -> stringResource(R.string.upload_state_power)
    is UploadState.Transferring -> stringResource(R.string.upload_state_transfer)
    is UploadState.WaitingDisconnect -> stringResource(R.string.upload_state_disconnect)
    is UploadState.RebootRequested -> stringResource(R.string.upload_state_reboot)
    is UploadState.Done -> stringResource(R.string.upload_state_done)
    is UploadState.Error -> stringResource(R.string.upload_state_error)
}

private fun uploadStateMessage(state: UploadState): String = when (state) {
    is UploadState.Done -> state.message
    is UploadState.Error -> state.message
    else -> ""
}

/**
 * Ports 1004–1006 are closed to the app. The banner says what to do for each case:
 * no root at all, root present but not granted to the app yet, or root granted.
 */
@Composable
private fun RootBanner(state: RootState, requesting: Boolean, onGrant: () -> Unit) {
    val granted = state == RootState.GRANTED
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (granted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        val onColor = if (granted) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onErrorContainer
        androidx.compose.foundation.layout.Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Shield, contentDescription = null, tint = onColor)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(
                        when (state) {
                            RootState.GRANTED -> R.string.upload_banner_root_granted
                            RootState.NOT_GRANTED -> R.string.upload_banner_root_found
                            RootState.NONE -> R.string.upload_banner
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = onColor,
                    modifier = Modifier.weight(1f),
                )
            }
            if (!granted) {
                Spacer(Modifier.height(10.dp))
                androidx.compose.material3.Button(
                    onClick = onGrant,
                    enabled = !requesting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (requesting) R.string.root_requesting else R.string.root_grant))
                }
            }
        }
    }
}

/** Where to allow root, by root manager: KernelSU and APatch never show a popup. */
internal fun rootRefusedMessage(context: Context): String = when (val manager = RootManager.installed(context)) {
    RootManager.MAGISK -> context.getString(R.string.root_denied_magisk)
    null -> context.getString(R.string.root_not_available)
    else -> context.getString(R.string.root_denied_manual, manager.label)
}

package com.garlictransfer.android.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garlictransfer.android.R
import com.garlictransfer.android.root.RootManager
import com.garlictransfer.android.ui.LocalSnackbarHostState
import com.garlictransfer.android.ui.components.CopyLogButton
import com.garlictransfer.android.ui.components.EmptyState
import com.garlictransfer.android.ui.components.LogView
import com.garlictransfer.android.ui.components.RootNoticeDialog
import com.garlictransfer.android.ui.components.SectionCard
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.android.upload.UploadController
import com.garlictransfer.android.upload.UploadState
import com.garlictransfer.android.upload.isActive
import com.garlictransfer.core.localsaves.ImportedSave
import kotlinx.coroutines.launch

@Composable
fun UploadScreen(
    vm: UploadViewModel = viewModel(),
    onGetUsers: () -> Unit = {},
    onSettings: () -> Unit = {},
    onOpenLibrary: (String?, ImportedSave?) -> Unit,
) {
    val ui = vm.ui
    val uploadState by UploadController.state.collectAsState()
    val uploadLog by UploadController.log.collectAsState()
    val active = uploadState.isActive()
    val snackbar = LocalSnackbarHostState.current
    val context = LocalContext.current
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val fields = ui.fields
    val enabled = !active && !ui.checking && !ui.loading
    val goTo: (UploadField) -> Unit = { field ->
        vm.dismissProblems()
        if (field == UploadField.SETTINGS) onSettings()
        else scope.launch { list.scrollToItem(fields.indexOf(field).coerceAtLeast(0)) }
    }

    LaunchedEffect(active) {
        if (active) list.scrollToItem(0) else vm.refresh()
    }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    if (ui.problems.isNotEmpty()) {
        val first = ui.problems.first()
        AlertDialog(
            onDismissRequest = vm::dismissProblems,
            title = { Text(stringResource(R.string.upload_needs_attention)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ui.problems.forEach { problem ->
                        Text(stringResource(problem.message))
                    }
                }
            },
            confirmButton = {
                Button(onClick = { goTo(first.field) }) {
                    Text(stringResource(if (first.field == UploadField.SETTINGS) R.string.nav_settings else R.string.upload_go_to))
                }
            },
            dismissButton = { TextButton(onClick = vm::dismissProblems) { Text(stringResource(R.string.cancel)) } },
        )
    }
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
            onCancel = vm::onDialogCancel,
        )
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // On short screens and with the keyboard open the actions scroll with the form.
        val pinned = maxHeight >= 400.dp
        Column(Modifier.fillMaxSize()) {
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (active) {
                    item {
                        SectionCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.SportsEsports, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.upload_instructions), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                } else {
                    items(fields, key = { it.name }) { field ->
                        UploadFormItem(field, ui, vm, enabled, goTo, onGetUsers) { onOpenLibrary(ui.selectedProfile, null) }
                    }
                    importedUploadRows(ui, vm, enabled) { onOpenLibrary(ui.selectedProfile, it) }
                    if (ui.saves.isNotEmpty()) {
                        item {
                            SectionCard {
                                Text(stringResource(R.string.upload_pick_saves), style = MaterialTheme.typography.titleSmall)
                                ui.saves.forEach { save ->
                                    val selectable = enabled && save.owner.equals(ui.targetUser?.id, true)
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
                                            if (save.id in ui.staleDownloads) Text(stringResource(R.string.upload_stale),
                                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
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
                }
                if (!pinned) item { UploadActions(ui, vm, active, enabled) }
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
            if (pinned) Surface(shadowElevation = 4.dp) { UploadActions(ui, vm, active, enabled) }
        }
    }
}

@Composable
internal fun UploadActions(ui: UploadUiState, vm: UploadViewModel, active: Boolean, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // With Compose compiler 1.5.10, returning from this inline Column closes one group too many.
        if (active) {
            OutlinedButton(onClick = vm::stopTransfer, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.upload_stop))
            }
        } else {
            if (ui.loading || ui.checking) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(if (ui.loading) R.string.upload_reading else R.string.library_working),
                        modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (ui.cancellable) TextButton(onClick = vm::cancelPreparation) { Text(stringResource(R.string.cancel)) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::checkFiles, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.upload_check_files))
                }
                OutlinedButton(onClick = { vm.prepare(false) }, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.upload_snapshot_check))
                }
            }
            Button(onClick = { vm.prepare(true) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.upload_start))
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

/** Where to allow root, by root manager: KernelSU and APatch never show a popup. */
internal fun rootRefusedMessage(context: Context): String = when (val manager = RootManager.installed(context)) {
    RootManager.MAGISK -> context.getString(R.string.root_denied_magisk)
    null -> context.getString(R.string.root_not_available)
    else -> context.getString(R.string.root_denied_manual, manager.label)
}

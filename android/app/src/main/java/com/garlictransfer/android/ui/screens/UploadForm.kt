package com.garlictransfer.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.garlictransfer.android.R
import com.garlictransfer.android.settings.ListenerMode
import com.garlictransfer.android.ui.components.SectionCard

/** A field always corresponds to one lazy list item, even when only some fields are visible. */
internal val UploadUiState.fields: List<UploadField> get() = buildList {
    add(UploadField.OVERVIEW)
    add(UploadField.ACCOUNT)
    add(UploadField.HOST)
    if (users.isNotEmpty()) add(UploadField.USER)
    if (manualMode) {
        add(UploadField.LOCAL_ID)
        add(UploadField.NAME)
    }
    if (chosen.isNotEmpty()) add(UploadField.TITLE)
    if (needsProtected) add(UploadField.PROTECTED)
    if (showNewCheck) add(UploadField.NEW_GAME)
    add(UploadField.FILES)
}

@Composable
internal fun UploadFormItem(
    field: UploadField, ui: UploadUiState, vm: UploadViewModel, enabled: Boolean,
    goTo: (UploadField) -> Unit, getUsers: () -> Unit, openLibrary: () -> Unit,
) {
    when (field) {
        UploadField.OVERVIEW -> UploadOverview(ui, enabled, goTo)
        UploadField.ACCOUNT -> SectionCard {
            Text(stringResource(R.string.upload_account_hint), style = MaterialTheme.typography.bodySmall)
            PsnAccountField(ui.accountId, vm::account, enabled)
            if (ui.accountId.isNotEmpty()) {
                if (ui.identityIssue?.field == UploadField.ACCOUNT && ui.psn != null) {
                    Text(stringResource(checkNotNull(ui.identityIssue).message), color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { vm.account("") }, enabled = enabled) {
                    Text(stringResource(R.string.upload_clear_psn))
                }
            }
        }
        UploadField.HOST -> SectionCard {
            if (ui.profiles.isNotEmpty()) ProfilePicker(ui.profiles, ui.selectedProfile) { if (enabled) vm.selectProfile(it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(ui.listener.label), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { goTo(UploadField.SETTINGS) }, enabled = enabled) {
                    Text(stringResource(R.string.mode_title))
                }
            }
            if (ui.listener == ListenerMode.HIGH) {
                UploadAddress(ui, enabled, vm::targetIp)
            }
            OutlinedButton(onClick = getUsers, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.upload_fetch_users))
            }
            Text(stringResource(R.string.upload_local_explain), style = MaterialTheme.typography.bodySmall)
            ui.profileError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (ui.profiles.isEmpty() && !ui.loading) {
                TextButton(onClick = { vm.manual(!ui.manualMode) }, enabled = enabled) {
                    Text(stringResource(if (ui.manualMode) R.string.upload_manual_close else R.string.upload_manual_open))
                }
            }
        }
        UploadField.USER -> ConsoleUsers(ui, vm, enabled)
        UploadField.LOCAL_ID -> SectionCard {
            Text(stringResource(R.string.upload_manual_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(ui.manualOwner, vm::owner, singleLine = true, enabled = enabled,
                isError = ui.manualOwner.isNotBlank() && ui.identityIssue?.field == UploadField.LOCAL_ID,
                label = { Text(stringResource(R.string.upload_owner_id)) }, modifier = Modifier.fillMaxWidth())
        }
        UploadField.NAME -> OutlinedTextField(ui.manualName, vm::userName, singleLine = true, enabled = enabled,
            label = { Text(stringResource(R.string.upload_owner_name)) }, modifier = Modifier.fillMaxWidth())
        UploadField.TITLE -> SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.upload_import_target), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = vm::clearImports, enabled = enabled) { Text(stringResource(R.string.library_clear)) }
            }
            val titles = ui.selectedMembers.mapNotNull { it.title }.distinct()
            if (titles.isEmpty()) {
                OutlinedTextField(ui.manualTitle, vm::title, singleLine = true, enabled = enabled,
                    label = { Text(stringResource(R.string.upload_title)) }, modifier = Modifier.fillMaxWidth())
            } else Text(titles.joinToString())
            if (ui.targetUser != null && ui.issues.isEmpty()) {
                Caption(stringResource(if (ui.newGame) R.string.upload_new_ready else R.string.upload_merge_ready))
            }
        }
        UploadField.PROTECTED -> SectionCard {
            Caption(stringResource(R.string.library_preserve))
            UploadCheck(ui.includeProtected, enabled, R.string.library_confirm_protected, vm::allowProtected)
        }
        UploadField.NEW_GAME -> SectionCard {
            Caption(stringResource(R.string.upload_new_hint))
            UploadCheck(ui.allowNew, enabled, R.string.upload_new_check, vm::allowNew)
        }
        UploadField.FILES -> SectionCard {
            OutlinedButton(onClick = openLibrary, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.upload_import_local))
            }
            Caption(stringResource(R.string.upload_import_hint))
            if (ui.imports.isNotEmpty()) Text(stringResource(R.string.library_imports, ui.imports.size),
                style = MaterialTheme.typography.titleMedium)
        }
        UploadField.SETTINGS -> Unit // opens a separate screen
    }
}

@Composable
internal fun UploadAddress(ui: UploadUiState, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = ui.targetIp, onValueChange = onChange, modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.lan_target)) }, enabled = enabled,
        isError = ui.targetIp.isNotEmpty() && ui.transferIssue != null, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
    for ((id, host) in ui.knownTargets) {
        if ((ui.profiles.isEmpty() || id.equals(ui.selectedProfile, true)) && host != ui.targetIp) {
            TextButton(enabled = enabled, onClick = { onChange(host) }) {
                Text("$host · $id")
            }
        }
    }
}

@Composable
private fun ConsoleUsers(ui: UploadUiState, vm: UploadViewModel, enabled: Boolean) {
    SectionCard {
        Text(stringResource(R.string.upload_pick_user), style = MaterialTheme.typography.titleMedium)
        if (ui.psn != null && ui.targetUser != null) Caption(stringResource(R.string.upload_psn_found))
        val matches = ui.matchingUsers
        for (user in ui.users) {
            val selectable = enabled && user in matches
            val selected = ui.targetUser == user
            Row(Modifier.fillMaxWidth().selectable(selected, enabled = selectable, onClick = { vm.selectUser(user.id) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected, onClick = null, enabled = selectable)
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    Text(user.name, style = MaterialTheme.typography.bodyMedium)
                    Caption(listOfNotNull(user.id, user.psnHex?.let { "PSN  0x$it" }).joinToString(" · "))
                }
            }
        }
    }
}

@Composable
private fun UploadOverview(ui: UploadUiState, enabled: Boolean, goTo: (UploadField) -> Unit) {
    val user = ui.targetUser
    val issues = ui.issues
    val titles = if (ui.chosen.isEmpty()) ui.saves.filter { it.id in ui.selectedSaves }.map { it.title }
        else listOf(ui.gameId).filter { it.isNotBlank() }
    val psn = ui.psn?.hex ?: user?.psnHex
    val missing = stringResource(R.string.upload_pending)
    SectionCard {
        Text(stringResource(R.string.upload_overview), style = MaterialTheme.typography.titleMedium)
        Column {
            StatusRow(R.string.upload_files_label, stringResource(R.string.library_selected,
                ui.selectedMembers.size + ui.selectedSaves.size), enabled) { goTo(UploadField.FILES) }
            StatusRow(R.string.upload_host_label, ui.selectedProfile ?:
                if (ui.manualMode) stringResource(R.string.upload_manual_target) else missing, enabled) { goTo(UploadField.HOST) }
            StatusRow(R.string.console_identity_account, when {
                ui.accountId.isNotBlank() && ui.psn == null -> stringResource(R.string.upload_invalid)
                psn != null -> "0x$psn"
                else -> stringResource(R.string.upload_optional)
            }, enabled) { goTo(UploadField.ACCOUNT) }
            StatusRow(R.string.upload_user_label, user?.let { "${it.name} · ${it.id}" } ?: missing, enabled) {
                goTo(ui.identityIssue?.field ?: if (ui.manualMode) UploadField.LOCAL_ID else UploadField.USER)
            }
            StatusRow(R.string.upload_game_label, titles.distinct().joinToString(limit = 3).ifBlank { missing }, enabled) {
                goTo(if (ui.chosen.isEmpty()) UploadField.FILES else UploadField.TITLE)
            }
            StatusRow(R.string.upload_garlic_label, stringResource(when {
                !ui.useRemoteOracle -> R.string.upload_service_local
                ui.garlicConfigured -> R.string.upload_service_saved
                else -> R.string.upload_service_missing
            }), enabled) { goTo(UploadField.SETTINGS) }
        }
        if (!ui.loading) {
            if (issues.isEmpty()) Text(stringResource(R.string.upload_form_ready), color = MaterialTheme.colorScheme.primary)
            for (issue in issues) {
                Text(stringResource(issue.message), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { goTo(issue.field) })
            }
        }
        Caption(stringResource(R.string.upload_offline_hint))
    }
}

@Composable
private fun StatusRow(title: Int, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(0.43f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.57f),
            color = MaterialTheme.colorScheme.primary)
    }
}

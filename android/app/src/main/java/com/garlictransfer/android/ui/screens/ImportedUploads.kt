package com.garlictransfer.android.ui.screens

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.garlictransfer.android.R
import com.garlictransfer.android.ui.components.SectionCard
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.core.ConsoleUser
import com.garlictransfer.core.localsaves.Game
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveInfo
import com.garlictransfer.core.localsaves.SlotKind
import com.garlictransfer.core.localsaves.UploadSnapshot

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

internal val UploadUiState.targetUser: ConsoleUser? get() {
    if (selectedProfile != null) return users.singleOrNull { it.id == selectedUser }
    if (chosen.isEmpty() || !manualOwner.matches(Regex("[a-f0-9]{8}")) || manualName.isBlank()) return null
    return ConsoleUser(id = manualOwner, name = manualName.trim())
}

internal val UploadUiState.gameId get() = selectedMembers.mapNotNull { it.title }.distinct().singleOrNull() ?: manualTitle
internal val UploadUiState.newGame get() = Game(targetUser?.id.orEmpty(), gameId).expectedEntries(catalog).isEmpty()
internal val UploadUiState.problem: Int? get() {
    if (chosen.isEmpty()) return null
    val files = selectedMembers
    if (files.isEmpty() || files.size != chosen.values.sumOf { it.size }) return R.string.library_issue_changed
    if (files.any { !it.eligible }) return R.string.library_issue_format
    if (files.mapNotNull { it.title }.distinct().size > 1 || files.mapNotNull { it.owner }.distinct().size > 1) {
        return R.string.upload_one_game
    }
    if (!gameId.matches(Regex("PPSA[0-9]{5}"))) return R.string.upload_title_hint
    val user = targetUser ?: return R.string.upload_choose_owner
    if (files.any { it.owner != null && !user.id.equals(it.owner, true) }) return R.string.library_issue_identity
    if (!includeProtected && files.any { it.isProtected(gameId) }) return R.string.library_preserve
    if (newGame && !allowNew) return R.string.upload_new_hint
    return null
}
internal val UploadUiState.ready get() = !checking && !loading && targetUser != null &&
    if (chosen.isNotEmpty()) problem == null
    else selectedSaves.isNotEmpty() && selectedSaves.all { id -> saves.any { it.id == id && it.owner.equals(selectedUser, true) } }

internal fun UploadUiState.toggleImports(batch: ImportedSave, tokens: Set<String>): UploadUiState {
    val valid = members[batch].orEmpty().filter { it.eligible }.map { it.token }.toSet()
    if (tokens.isEmpty() || !valid.containsAll(tokens)) return this
    val old = chosen[batch].orEmpty()
    val next = if (old.containsAll(tokens)) old - tokens else old + tokens
    val changed = if (next.isEmpty()) chosen - batch else chosen + (batch to next)
    return copy(chosen = changed, selectedSaves = emptySet(), includeProtected = false, allowNew = false,
        manualTitle = if (changed.isEmpty()) "" else manualTitle)
}

internal fun UploadUiState.summary(context: Context, snapshot: UploadSnapshot): String {
    val user = checkNotNull(targetUser)
    val header = context.getString(R.string.upload_ready_summary, user.name, user.id, snapshot.entryIds.size, snapshot.fileCount)
    if (chosen.isEmpty()) return header + "\n" + saves.filter { it.id in selectedSaves }.joinToString { it.title }
    val selected = selectedMembers
    return header + "\n" + context.getString(R.string.upload_import_summary, gameId, selected.size,
        snapshot.fileCount - selected.size) + "\n" + selected.joinToString("\n") { it.path }
}

internal fun LazyListScope.importedUploadRows(
    ui: UploadUiState, vm: UploadViewModel, enabled: Boolean, open: (ImportedSave) -> Unit,
) {
    ui.imports.forEach { batch ->
        val expanded = batch.id in ui.expanded
        val files = ui.members[batch].orEmpty()
        val chosen = ui.chosen[batch].orEmpty()
        item(key = batch.id) {
            SectionCard {
                Text(batch.name, style = MaterialTheme.typography.titleMedium)
                Text(listOf(batch.titles, formatBytes(batch.bytes), stringResource(R.string.library_selected, chosen.size))
                    .filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { vm.expand(batch) }, enabled = enabled, modifier = Modifier.weight(1f)) {
                        Text(stringResource(if (expanded) R.string.upload_collapse else R.string.upload_pick_members))
                    }
                    TextButton(onClick = { open(batch) }, enabled = enabled) {
                        Text(stringResource(R.string.upload_manage_import))
                    }
                }
                if (expanded) {
                    val images = files.filter { it.eligible }.map { it.token }.toSet()
                    if (images.size > 1) TextButton(enabled = enabled, onClick = { vm.selectImport(batch, images) }) {
                        Text(stringResource(if (chosen.containsAll(images)) R.string.library_clear else R.string.upload_all_images))
                    }
                    if (files.any { !it.eligible }) Text(stringResource(R.string.upload_ineligible),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (expanded) items(files, key = { "${batch.id}/${it.token}" }) { file ->
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled && file.eligible) {
                vm.selectImport(batch, setOf(file.token))
            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(file.token in chosen, null, enabled = enabled && file.eligible)
                Column(Modifier.weight(1f)) {
                    Text(file.path, style = MaterialTheme.typography.bodyMedium)
                    Text(listOfNotNull(file.title, file.owner, stringResource(file.format.label()), formatBytes(file.size))
                        .joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
internal fun ImportDestination(ui: UploadUiState, vm: UploadViewModel, enabled: Boolean) {
    SectionCard {
        val files = ui.selectedMembers
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.upload_import_target), style = MaterialTheme.typography.titleMedium)
                Caption(stringResource(R.string.library_selected, files.size))
            }
            TextButton(onClick = vm::clearImports, enabled = enabled) { Text(stringResource(R.string.library_clear)) }
        }
        if (files.none { it.title != null }) {
            OutlinedTextField(ui.manualTitle, vm::title, singleLine = true, enabled = enabled,
                label = { Text(stringResource(R.string.upload_title)) }, modifier = Modifier.fillMaxWidth())
        } else Text(files.mapNotNull { it.title }.distinct().joinToString())
        if (ui.selectedProfile == null) {
            Text(stringResource(R.string.upload_manual_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(ui.manualOwner, vm::owner, singleLine = true, enabled = enabled,
                label = { Text(stringResource(R.string.upload_owner_id)) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(ui.manualName, vm::userName, singleLine = true, enabled = enabled,
                label = { Text(stringResource(R.string.upload_owner_name)) }, modifier = Modifier.fillMaxWidth())
        }
        if (files.any { it.isProtected(ui.gameId) }) {
            UploadCheck(ui.includeProtected, enabled, R.string.library_confirm_protected, vm::allowProtected)
        }
        if (ui.newGame && ui.gameId.isNotBlank() && ui.targetUser != null) {
            UploadCheck(ui.allowNew, enabled, R.string.upload_new_check, vm::allowNew)
        }
        val problem = ui.problem
        Text(stringResource(problem ?: if (ui.newGame) R.string.upload_new_ready else R.string.upload_merge_ready),
            style = MaterialTheme.typography.bodySmall, color = if (problem != null) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UploadCheck(value: Boolean, enabled: Boolean, label: Int, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { update(!value) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(value, null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

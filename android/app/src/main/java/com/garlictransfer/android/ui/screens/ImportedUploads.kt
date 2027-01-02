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
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.UploadSnapshot

internal fun UploadUiState.summary(context: Context, snapshot: UploadSnapshot): String {
    val user = checkNotNull(targetUser)
    val host = selectedProfile ?: context.getString(R.string.upload_manual_target)
    val header = context.getString(R.string.upload_host_summary, host) + "\n" +
        context.getString(R.string.upload_ready_summary, user.name, user.id, snapshot.entryIds.size, snapshot.fileCount)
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
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                vm.selectImport(batch, setOf(file.token))
            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(file.token in chosen, null, enabled = enabled)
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
internal fun UploadCheck(value: Boolean, enabled: Boolean, label: Int, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { update(!value) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(value, null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

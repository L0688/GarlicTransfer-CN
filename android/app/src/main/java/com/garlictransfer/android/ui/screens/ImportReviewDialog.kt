package com.garlictransfer.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.garlictransfer.android.R
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.editable
import com.garlictransfer.core.processing.SaveOperation
import kotlinx.coroutines.launch

@Composable
internal fun ImportSourceDialog(
    batches: List<ImportedSave>, dismiss: () -> Unit, browse: () -> Unit, open: (ImportedSave) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.library_replace_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Button(onClick = browse, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.library_browse_source))
                    }
                    if (batches.isNotEmpty()) Text(stringResource(R.string.library_imports, batches.size),
                        modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                }
                items(batches, key = { it.id }) { batch ->
                    Column(Modifier.fillMaxWidth().clickable { open(batch) }.padding(vertical = 6.dp)) {
                        Text(batch.name, color = MaterialTheme.colorScheme.primary)
                        Caption(listOf(batch.titles, formatBytes(batch.bytes),
                            stringResource(R.string.library_files, batch.count)).filter { it.isNotBlank() }.joinToString(" · "))
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { CancelButton(dismiss) },
    )
}

@Composable
internal fun ImportReviewDialog(
    review: LibraryReview, vm: LibraryViewModel, hasTargets: Boolean,
    export: (OutputTarget) -> Unit, choose: (List<IncomingSave>) -> Unit, edit: (IncomingSave) -> Unit,
) {
    val target = review.target
    val single = target?.single == true
    val picked = review.picked
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val actionsOffscreen by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val groups = remember(review.inputs) { review.inputs.groupBy { it.archive to it.workspace } }
    val stored = review.batch != null
    val importing = !stored && !review.downloaded
    val canTarget = hasTargets && picked.isNotEmpty() && picked.all {
        it.size > 0 && (it.canUpload || it.format == SaveFormat.UNKNOWN)
    }
    var confirmEdit by remember { mutableStateOf(false) }
    val editing = target?.edit
    if (confirmEdit && editing != null && picked.size == 1) {
        ConfirmMemberEdit(editing, picked.single(), { confirmEdit = false }, vm::replaceMember)
        return
    }
    Dialog(onDismissRequest = vm::dismissReview, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.padding(12.dp)
            .widthIn(max = 580.dp).fillMaxWidth().fillMaxHeight(0.94f)) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Text(stringResource(if (target == null) R.string.library_review else R.string.library_replace_title),
                    style = MaterialTheme.typography.titleLarge)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.library_selected, picked.size), modifier = Modifier.weight(1f))
                    if (actionsOffscreen && target == null) {
                        TextButton(onClick = { scope.launch { list.scrollToItem(0) } }) {
                            Text(stringResource(R.string.library_actions))
                        }
                    }
                    if (!single) TextButton(onClick = vm::selectAllInputs) {
                        Text(stringResource(if (review.selected.size == review.inputs.size) R.string.library_clear
                        else R.string.library_select_all))
                    }
                }
                HorizontalDivider()
                LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        Text(review.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                        Caption(stringResource(when {
                            single -> R.string.library_one_required
                            target?.merge == true -> R.string.library_merge_hint
                            target != null -> R.string.library_selection_hint
                            review.downloaded -> R.string.saves_downloaded_hint
                            importing -> R.string.library_no_target
                            else -> R.string.library_stored_hint
                        }))
                        if (editing != null) Text(stringResource(R.string.library_editing, editing.before.displayPath))
                        if (target == null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { vm.prepareProcessing(SaveOperation.DECRYPT) },
                                    enabled = picked.isNotEmpty(), modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.saves_decrypt))
                                }
                                OutlinedButton(onClick = { vm.prepareProcessing(SaveOperation.ENCRYPT) },
                                    enabled = picked.isNotEmpty(), modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.saves_encrypt))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton(onClick = { export(OutputTarget(emptySet(), OutputMode.MEMBERS, members = picked)) },
                                    enabled = picked.isNotEmpty()) { Text(stringResource(R.string.library_export_selected)) }
                                if (!review.downloaded) TextButton(onClick = {
                                    export(OutputTarget(emptySet(), OutputMode.COPY, review.batch))
                                }) { Text(stringResource(R.string.library_save_copy)) }
                            }
                            if (stored || review.downloaded) {
                                TextButton(onClick = vm::importReview, enabled = picked.isNotEmpty()) {
                                    Text(stringResource(R.string.library_keep_selected))
                                }
                            }
                            if (!hasTargets && stored) Caption(stringResource(R.string.library_download_later))
                            if (review.inputs.any { it.format == SaveFormat.READABLE }) {
                                Caption(stringResource(R.string.saves_readable_hint))
                            }
                            if (importing && canTarget) TextButton(onClick = { choose(picked) }) {
                                Text(stringResource(R.string.library_choose_target, picked.size))
                            }
                        }
                    }
                    groups.forEach { (group, files) ->
                        val workspace = group.second
                        if (workspace != null && !single) item {
                            val label = listOfNotNull(group.first, workspace.trimEnd('/').ifBlank { review.label }).joinToString(" › ")
                            Row(Modifier.fillMaxWidth().clickable { vm.selectWorkspace(files) },
                                verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(files.all { it.token in review.selected }, null)
                                Text(stringResource(R.string.library_workspace, label), style = MaterialTheme.typography.titleSmall)
                            }
                        }
                        items(files, key = { it.token }) { file ->
                            MemberRow(file, file.token in review.selected, single, { vm.selectInput(file) },
                                if (stored && target == null && file.editable) ({ edit(file) }) else null)
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CancelButton(vm::dismissReview)
                    when {
                        target != null -> Button(
                            onClick = { if (editing != null) confirmEdit = true else vm.targetImport(target) },
                            enabled = picked.isNotEmpty(), modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.library_preview_replace)) }
                        importing -> Button(onClick = vm::importReview, modifier = Modifier.weight(1f)) {
                            Text(when {
                                review.inputs.size == 1 -> stringResource(R.string.library_save_import)
                                picked.isEmpty() || picked.size == review.inputs.size ->
                                    stringResource(R.string.library_import_all, review.inputs.size)
                                else -> stringResource(R.string.library_import_selected, picked.size)
                            })
                        }
                        canTarget && !review.downloaded -> Button(
                            onClick = { choose(picked) }, modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.library_choose_target, picked.size)) }
                        stored && picked.singleOrNull()?.editable == true -> Button(
                            onClick = { edit(picked.single()) }, modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.library_replace_selected)) }
                        else -> Button(onClick = vm::dismissReview, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.library_close))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemberRow(file: IncomingSave, checked: Boolean, single: Boolean, toggle: () -> Unit, edit: (() -> Unit)?) {
    var details by remember(file.token) { mutableStateOf(false) }
    HorizontalDivider()
    Column {
        Row(Modifier.fillMaxWidth().clickable(onClick = toggle).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (single) RadioButton(checked, null) else Checkbox(checked, null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                file.readable?.subtitle?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                Text(file.displayPath, style = MaterialTheme.typography.bodyMedium)
                Caption(listOfNotNull(file.title, file.owner, file.entryId?.let { "#$it" }, stringResource(file.format.label()),
                    formatBytes(file.size)).joinToString(" · "))
                if (file.time != null) Caption(timeText(file.time))
            }
        }
        Row {
            if (edit != null) TextButton(onClick = edit) { Text(stringResource(R.string.library_replace_file)) }
            TextButton(onClick = { details = !details }) { Text("SHA-256") }
        }
        if (details) SelectionContainer { Caption(file.sha256) }
    }
}

@Composable
private fun ConfirmMemberEdit(edit: ImportedEdit, file: IncomingSave, dismiss: () -> Unit, confirm: (Boolean) -> Unit) {
    val old = edit.before
    val protected = old.protectedFor(old.title ?: file.title.orEmpty())
    var allowProtected by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.library_replace_file)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(edit.batch.name)
                Text(old.displayPath + " · " + formatBytes(old.size))
                Text("↓ " + file.displayPath + " · " + formatBytes(file.size))
                Caption("SHA-256  ${old.sha256.take(12)} → ${file.sha256.take(12)}")
                Text(stringResource(R.string.library_edit_hint, edit.batch.count - 1))
                if (protected) Row(Modifier.fillMaxWidth().clickable { allowProtected = !allowProtected },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(allowProtected, null)
                    Text(stringResource(R.string.library_confirm_protected))
                }
            }
        },
        confirmButton = {
            Button(onClick = { confirm(allowProtected) }, enabled = !protected || allowProtected) {
                Text(stringResource(R.string.library_save_edited))
            }
        },
        dismissButton = { CancelButton(dismiss) },
    )
}

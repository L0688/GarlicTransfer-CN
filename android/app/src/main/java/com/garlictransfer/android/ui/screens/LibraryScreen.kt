package com.garlictransfer.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garlictransfer.android.R
import com.garlictransfer.android.ui.components.EmptyState
import com.garlictransfer.android.ui.components.SectionCard
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.core.localsaves.Game
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.LocalEntry
import com.garlictransfer.core.localsaves.LocalFile
import com.garlictransfer.core.localsaves.RecoveryCopy
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveKey
import com.garlictransfer.core.localsaves.SaveTime
import com.garlictransfer.core.localsaves.SlotKind
import com.garlictransfer.core.localsaves.TimeSource
import java.text.DateFormat
import java.util.Date

@Composable
fun LibraryScreen(vm: LibraryViewModel = viewModel()) {
    val ui = vm.ui
    LaunchedEffect(Unit) { vm.refresh() }

    // Keep the reader bound while staging a selection. A successful preview closes the browser.
    var input by remember(ui.review) { mutableStateOf<InputTarget?>(null) }
    var output by remember { mutableStateOf<OutputTarget?>(null) }
    var removing by remember { mutableStateOf<ImportedSave?>(null) }
    var choosing by remember(ui.review) { mutableStateOf<List<IncomingSave>?>(null) }
    var showImports by remember(ui.imports.size) { mutableStateOf(true) }
    var exporting by remember { mutableStateOf<Set<SaveKey>?>(null) }
    var editing by remember { mutableStateOf<SaveKey?>(null) }
    var history by remember { mutableStateOf<Game?>(null) }

    fun startOutput(keys: Set<SaveKey>, mode: OutputMode) {
        exporting = null
        output = OutputTarget(keys, mode)
    }

    Column(Modifier.fillMaxSize()) {
        if (ui.selection.isNotEmpty()) {
            Surface(tonalElevation = 4.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.library_selected, ui.selection.size), modifier = Modifier.weight(1f))
                        TextButton(onClick = vm::clearSelection) { Text(stringResource(R.string.library_clear)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { exporting = ui.selection }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.library_batch_export))
                        }
                        OutlinedButton(onClick = { input = InputTarget(ui.selection) }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.library_batch_replace))
                        }
                    }
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard {
                    Button(onClick = { input = InputTarget(emptySet()) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.library_inspect))
                    }
                    Caption(stringResource(R.string.library_guidance))
                    if (ui.profiles.isNotEmpty()) ProfilePicker(ui.profiles, ui.profile, vm::selectProfile)
                }
            }
            if (ui.imports.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth().clickable { showImports = !showImports }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.library_imports, ui.imports.size),
                            style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null,
                            modifier = Modifier.rotate(if (showImports) 180f else 0f))
                    }
                }
                if (showImports) items(ui.imports, key = { it.id }) { batch ->
                    ImportCard(batch, open = { vm.openImport(batch) }, remove = { removing = batch },
                        export = { output = OutputTarget(emptySet(), OutputMode.COPY, batch) })
                }
            }
            if (ui.entries.isNotEmpty()) item {
                Text(stringResource(R.string.library_title), style = MaterialTheme.typography.titleMedium)
            }
            if (ui.loaded && ui.entries.isEmpty() && ui.imports.isEmpty()) {
                item { EmptyState(Icons.Outlined.FolderOff, stringResource(R.string.library_empty)) }
            }
            ui.entries.groupBy { it.game }.forEach { (game, entries) ->
                val keys = entries.filter { it.complete }.flatMap { it.keys }.toSet()
                val backups = ui.backups[game].orEmpty()
                item(key = "${game.title}-${game.owner}") {
                    GameCard(
                        game, entries, ui,
                        onOpen = { vm.toggle(game) },
                        onSelect = { vm.select(keys) },
                        onExport = { exporting = keys },
                        onMerge = { input = InputTarget(keys, merge = true) },
                        onBackups = if (backups.isEmpty()) null else ({ history = game }),
                    )
                }
                if (game in ui.expanded) entries.forEach { entry ->
                    item(key = "entry-${entry.id}") {
                        Text(stringResource(R.string.library_entry_id, entry.id), style = MaterialTheme.typography.titleSmall)
                    }
                    itemsIndexed(entry.files, key = { n, _ -> "${entry.id}/$n" }) { _, file ->
                        val key = SaveKey(entry.id, file.file)
                        SaveCard(file, ui.notes[key], key in ui.selection, entry.complete,
                            onSelect = { vm.select(setOf(key)) },
                            onNote = { editing = key },
                            onExport = { startOutput(setOf(key), OutputMode.SINGLE) },
                            onReplace = { input = InputTarget(setOf(key), single = true) },
                        )
                    }
                }
            }
        }
    }

    input?.let { target ->
        SaveFileBrowser(
            title = stringResource(if (target.keys.isEmpty()) R.string.library_inspect else R.string.library_replace_title),
            hint = stringResource(when {
                target.keys.isEmpty() -> R.string.library_inspect_hint
                target.single -> R.string.library_one_required
                target.merge -> R.string.library_merge_hint
                else -> R.string.library_selection_hint
            }),
            output = false, single = target.single, dismiss = { input = null },
            choose = { vm.preview(target, it) },
        )
    }
    output?.let { target ->
        SaveFileBrowser(
            title = stringResource(R.string.library_export), hint = stringResource(R.string.browser_export_hint),
            output = true, single = false, dismiss = { output = null },
            choose = { output = null; vm.export(target, it.items.single()) },
        )
    }
    removing?.let { batch ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.library_remove)) },
            text = { Text(stringResource(R.string.library_remove_hint, batch.name)) },
            confirmButton = {
                TextButton(onClick = { removing = null; vm.removeImport(batch) }) {
                    Text(stringResource(R.string.library_remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { CancelButton { removing = null } },
        )
    }
    exporting?.let { keys ->
        ChoiceDialog(stringResource(R.string.library_export), stringResource(R.string.library_export_privacy),
            stringResource(R.string.library_zip), stringResource(R.string.library_folder), { exporting = null }) { zip ->
            startOutput(keys, if (zip) OutputMode.ZIP else OutputMode.FOLDER)
        }
    }
    editing?.let { key ->
        var note by remember(key) { mutableStateOf(ui.notes[key].orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.library_note)) },
            text = {
                OutlinedTextField(value = note, onValueChange = { note = it.take(160) }, maxLines = 4,
                    supportingText = { Caption(stringResource(R.string.library_note_hint)) })
            },
            confirmButton = {
                TextButton(onClick = { vm.saveNote(key, note); editing = null }) {
                    Text(stringResource(R.string.library_note_save))
                }
            },
            dismissButton = { CancelButton { editing = null } },
        )
    }
    history?.let { game ->
        BackupDialog(ui.backups[game].orEmpty(), { history = null }, vm::togglePin) {
            history = null
            vm.previewBackup(it)
        }
    }
    if (ui.busy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.library_working)) },
            text = { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) },
            confirmButton = { CancelButton(vm::cancel) },
        )
    } else if (ui.result != null) {
        AlertDialog(
            onDismissRequest = vm::dismissResult,
            title = { Text(stringResource(R.string.library_result)) },
            text = { SelectionContainer { Text(ui.result, modifier = Modifier.verticalScroll(rememberScrollState())) } },
            confirmButton = { TextButton(onClick = vm::dismissResult) { Text(stringResource(R.string.library_close)) } },
        )
    } else if (output == null) ui.review?.let { review ->
        val sources = choosing
        if (sources != null) {
            ImportTargetDialog(ui, sources, dismiss = { choosing = null }) { target ->
                choosing = null
                vm.targetImport(target, sources)
            }
        } else {
            ReviewDialog(review, ui.entries.groupBy { it.game }.values.any { game -> game.all { it.complete } }, vm::dismissReview, vm::commit, vm::importReview,
                copy = { output = OutputTarget(emptySet(), OutputMode.COPY, review.batch) },
                choose = { choosing = it })
        }
    }
}

@Composable
fun ProfilePicker(profiles: List<String>, selected: String?, onSelect: (String) -> Unit) {
    var open by androidx.compose.runtime.remember { mutableStateOf(false) }
    // Label above a full-width button: the Console ID never wraps or hides
    // the arrow, whatever the font size.
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.library_profile),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box {
            OutlinedButton(onClick = { open = true }, enabled = profiles.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                Text(
                    selected ?: "—",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                profiles.forEach { profile ->
                    DropdownMenuItem(
                        text = { Text(profile, fontFamily = FontFamily.Monospace) },
                        onClick = {
                            open = false
                            onSelect(profile)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GameCard(
    game: Game, entries: List<LocalEntry>, ui: LibraryUiState, onOpen: () -> Unit, onSelect: () -> Unit,
    onExport: () -> Unit, onMerge: () -> Unit, onBackups: (() -> Unit)?,
) {
    val available = entries.filter { it.complete }
    val files = entries.flatMap { it.files }
    val complete = available.size == entries.size && game.expectedEntries(ui.catalog) == entries.map { it.id }.toSet()
    val context = LocalContext.current
    SectionCard(onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(game.title, style = MaterialTheme.typography.titleMedium)
                Caption(pluralStringResource(R.plurals.library_entry_details, files.size, game.owner, files.size,
                    formatBytes(files.sumOf { it.size })))
            }
            Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = stringResource(R.string.library_details),
                modifier = Modifier.rotate(if (game in ui.expanded) 180f else 0f))
        }
        Caption(files.groupingBy { it.format }.eachCount().entries.joinToString("  ·  ") { (format, count) ->
            "${context.getString(format.label())} $count"
        })
        if (!complete) Caption(stringResource(R.string.library_partial_hint))
        if (available.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onSelect) {
                    val selected = available.flatMap { it.keys }.all { it in ui.selection }
                    Text(stringResource(if (selected) R.string.library_unselect_game else R.string.library_select_game))
                }
                if (onBackups != null) TextButton(onClick = onBackups) { Text(stringResource(R.string.library_history)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onExport, modifier = Modifier.weight(1f)) {
                    Text(stringResource(if (complete) R.string.library_whole_export else R.string.library_partial_export))
                }
                OutlinedButton(onClick = onMerge, enabled = complete, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.library_whole_merge))
                }
            }
        }
    }
}

@Composable
private fun SaveCard(
    file: LocalFile, note: String?, selected: Boolean, enabled: Boolean,
    onSelect: () -> Unit, onNote: () -> Unit, onExport: () -> Unit, onReplace: () -> Unit,
) {
    val label = when (file.slot) {
        SlotKind.MANUAL -> stringResource(R.string.library_manual, file.file.takeLast(4))
        SlotKind.AUTO -> stringResource(R.string.library_auto)
        SlotKind.PLAYER -> stringResource(R.string.library_player)
        SlotKind.SETTINGS -> stringResource(R.string.library_settings)
        null -> file.file
    }
    SectionCard {
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onSelect), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                if (!note.isNullOrBlank()) Text(note, style = MaterialTheme.typography.bodyMedium)
                if (file.slot != null) Caption(file.file)
            }
        }
        Text(stringResource(file.format.label()) + " · " + formatBytes(file.size),
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelLarge)
        Caption(timeText(file.time))
        SelectionContainer {
            Text(file.path + "\nSHA-256  " + file.sha256.ifEmpty { "—" },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (enabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onExport) { Text(stringResource(R.string.library_export)) }
                TextButton(onClick = onReplace) { Text(stringResource(R.string.library_replace)) }
                TextButton(onClick = onNote) { Text(stringResource(R.string.library_note)) }
            }
        }
    }
}

@Composable
private fun Caption(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CancelButton(action: () -> Unit) {
    TextButton(onClick = action) { Text(stringResource(R.string.cancel)) }
}

@Composable
private fun ChoiceDialog(
    title: String, body: String, first: String, second: String, dismiss: () -> Unit, choose: (Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body)
                Button(onClick = { choose(true) }, modifier = Modifier.fillMaxWidth()) { Text(first) }
                OutlinedButton(onClick = { choose(false) }, modifier = Modifier.fillMaxWidth()) { Text(second) }
            }
        },
        confirmButton = { CancelButton(dismiss) },
    )
}

private fun SaveFormat.label() = when (this) {
    SaveFormat.ENCRYPTED -> R.string.library_encrypted
    SaveFormat.READABLE -> R.string.library_readable
    SaveFormat.UNKNOWN -> R.string.library_unknown
    SaveFormat.INCOMPLETE -> R.string.library_incomplete
}

private fun date(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

@Composable
private fun timeText(value: SaveTime?): String {
    if (value == null) return stringResource(R.string.library_date_unknown)
    val label = when (value.source) {
        TimeSource.GAME -> R.string.library_game_date
        TimeSource.CONSOLE -> R.string.library_console_date
        TimeSource.TRANSFER -> R.string.library_header_date
        TimeSource.BACKUP -> R.string.library_backup_date
    }
    return stringResource(label, date(value.seconds * 1000))
}

@Composable
private fun ImportCard(batch: ImportedSave, open: () -> Unit, export: () -> Unit, remove: () -> Unit) {
    val context = LocalContext.current
    SectionCard(onClick = open) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(batch.name, style = MaterialTheme.typography.titleMedium)
                if (batch.titles.isNotBlank()) Caption(batch.titles)
                Caption(stringResource(R.string.library_import_details, date(batch.created), batch.count, formatBytes(batch.bytes)))
                Caption(batch.formats.joinToString(" · ") { context.getString(it.label()) })
            }
            IconButton(onClick = remove) { Icon(Icons.Outlined.DeleteOutline, stringResource(R.string.library_remove)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = open, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.library_open_import)) }
            TextButton(onClick = export) { Text(stringResource(R.string.library_save_copy)) }
        }
    }
}

@Composable
private fun ImportTargetDialog(
    ui: LibraryUiState, sources: List<IncomingSave>, dismiss: () -> Unit, choose: (InputTarget) -> Unit,
) {
    val source = sources.singleOrNull()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.library_target)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Caption(stringResource(R.string.library_profile) + " · " + ui.profile.orEmpty())
                    Text(source?.relativePath ?: stringResource(R.string.library_selected, sources.size))
                    Caption(stringResource(R.string.library_target_hint))
                    if (ui.selection.isNotEmpty()) {
                        OutlinedButton(onClick = { choose(InputTarget(ui.selection, single = ui.selection.size == 1 && source != null)) },
                            modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.library_target_selection, ui.selection.size))
                        }
                    }
                }
                ui.entries.groupBy { it.game }.forEach { (game, entries) ->
                    if (entries.any { !it.complete }) return@forEach
                    val keys = entries.flatMap { it.keys }.toSet()
                    val complete = game.expectedEntries(ui.catalog) == entries.map { it.id }.toSet()
                    item {
                        HorizontalDivider()
                        Text("${game.title} · ${game.owner}", style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 8.dp))
                        if (complete) {
                            OutlinedButton(onClick = { choose(InputTarget(keys, merge = true)) },
                                modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.library_target_merge)) }
                        } else Caption(stringResource(R.string.library_partial_hint))
                    }
                    if (source != null) entries.forEach { entry ->
                        items(entry.files) { file ->
                            val key = SaveKey(entry.id, file.file)
                            Column(Modifier.fillMaxWidth().clickable { choose(InputTarget(setOf(key), single = true)) }
                                .padding(vertical = 6.dp)) {
                                Text("#${entry.id} · ${file.file}", color = MaterialTheme.colorScheme.primary)
                                ui.notes[key]?.let { Caption(it) }
                                Caption(formatBytes(file.size) + " · " + timeText(file.time))
                                if (file.isProtected) Caption(stringResource(R.string.library_preserve))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { CancelButton(dismiss) },
    )
}

@Composable
private fun ReviewDialog(
    review: LibraryReview, hasTargets: Boolean, dismiss: () -> Unit, replace: (Boolean) -> Unit,
    save: () -> Unit, copy: () -> Unit, choose: (List<IncomingSave>) -> Unit,
) {
    val stored = review.batch != null && review.plans.isEmpty()
    val candidates = remember(review) {
        review.inputs.filter { it.size > 0 && it.format in setOf(SaveFormat.ENCRYPTED, SaveFormat.UNKNOWN) }
    }
    var selected by remember(review) { mutableStateOf(emptySet<IncomingSave>()) }
    val canChoose = stored && hasTargets && candidates.isNotEmpty()
    var includeProtected by remember(review) { mutableStateOf(false) }
    val count = review.plans.sumOf { it.selected(includeProtected).size }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.library_review)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    if (review.label.isNotEmpty()) Text(review.label, style = MaterialTheme.typography.titleSmall)
                    if (review.problem != null) {
                        Text(stringResource(R.string.library_conflict, review.problem), color = MaterialTheme.colorScheme.error)
                    } else if (stored) {
                        Text(stringResource(when {
                            !hasTargets -> R.string.library_download_later
                            candidates.isEmpty() -> R.string.library_issue_format
                            else -> R.string.library_stored_hint
                        }))
                    } else if (review.plans.isEmpty()) {
                        Text(stringResource(R.string.library_no_target))
                    } else {
                        Text(stringResource(R.string.library_local_only))
                    }
                    if (review.inputs.any { it.format == SaveFormat.READABLE }) {
                        Caption(stringResource(R.string.library_no_service))
                    }
                    if (review.plans.isEmpty()) {
                        TextButton(onClick = copy) { Text(stringResource(R.string.library_save_copy)) }
                    }
                }
                if (review.plans.any { it.includesProtected }) {
                    item {
                        Row(Modifier.fillMaxWidth().clickable { includeProtected = !includeProtected },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = includeProtected, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.library_confirm_protected))
                        }
                    }
                }
                review.plans.forEach { plan ->
                    item {
                        Text("${plan.game.title} · ${plan.game.owner}", style = MaterialTheme.typography.titleSmall)
                        Caption(stringResource(R.string.library_change_count, plan.selected(includeProtected).size,
                            plan.retained(includeProtected)))
                    }
                    items(plan.changes) { change ->
                        val before = change.before
                        val after = change.after
                        Column {
                            HorizontalDivider()
                            Text("#${change.key.entryId} · ${before.file}", style = MaterialTheme.typography.bodyMedium)
                            if (before.isProtected && !includeProtected) Caption(stringResource(R.string.library_preserve))
                            Caption("${formatBytes(before.size)} → ${formatBytes(after.size)}")
                            Caption(timeText(before.time) + " → " + timeText(after.time))
                            Caption("SHA-256  ${before.sha256.take(12)} → ${after.sha256.take(12)}")
                            Caption(stringResource(after.format.label()) + " · " + after.relativePath)
                        }
                    }
                }
                if (review.plans.isEmpty()) {
                    items(review.inputs) { file ->
                        Column {
                            HorizontalDivider()
                            file.readable?.subtitle?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                            val selectable = canChoose && file in candidates && candidates.size > 1
                            Row(Modifier.fillMaxWidth().clickable(enabled = selectable) {
                                selected = if (file in selected) selected - file else selected + file
                            }, verticalAlignment = Alignment.CenterVertically) {
                                if (selectable) Checkbox(checked = file in selected, onCheckedChange = null)
                                Text(file.relativePath, style = MaterialTheme.typography.bodyMedium)
                            }
                            Caption(listOfNotNull(file.title, file.owner, file.entryId?.let { "#$it" }).joinToString(" · "))
                            Caption(stringResource(file.format.label()) + " · " + formatBytes(file.size))
                            Caption(timeText(file.time))
                            Caption("SHA-256  " + file.sha256)
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                review.plans.isNotEmpty() -> Button(onClick = { replace(includeProtected) }, enabled = count > 0) {
                    Text(stringResource(R.string.library_replace_count, count))
                }
                !stored -> Button(onClick = save) { Text(stringResource(R.string.library_save_import)) }
                canChoose -> Button(onClick = { choose(if (selected.isEmpty()) candidates else selected.toList()) }) {
                    Text(stringResource(R.string.library_choose_target, selected.size.takeIf { it > 0 } ?: candidates.size))
                }
                else -> TextButton(onClick = dismiss) { Text(stringResource(R.string.library_close)) }
            }
        },
        dismissButton = { if (!stored || canChoose) CancelButton(dismiss) },
    )
}

@Composable
private fun BackupDialog(
    backups: List<RecoveryCopy>, dismiss: () -> Unit, pin: (RecoveryCopy) -> Unit, restore: (RecoveryCopy) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.library_history)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 400.dp)) {
                item { Caption(stringResource(R.string.library_history_hint)) }
                items(backups) { backup ->
                    Column(Modifier.padding(top = 12.dp)) {
                        Text(date(backup.created))
                        Row {
                            TextButton(onClick = { pin(backup) }) {
                                Text(stringResource(if (backup.pinned) R.string.library_unpin else R.string.library_pin))
                            }
                            TextButton(onClick = { restore(backup) }) {
                                Text(stringResource(R.string.library_restore))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.library_close)) } },
    )
}

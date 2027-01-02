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
import com.garlictransfer.android.session.Profiles
import com.garlictransfer.android.settings.AppSettings
import com.garlictransfer.core.DtException
import com.garlictransfer.core.SaveEntry
import com.garlictransfer.core.localsaves.Game
import com.garlictransfer.core.localsaves.ImportedSave
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.LocalEntry
import com.garlictransfer.core.localsaves.LocalFile
import com.garlictransfer.core.localsaves.LocalSaves
import com.garlictransfer.core.localsaves.RecoveryCopy
import com.garlictransfer.core.localsaves.RestorePlan
import com.garlictransfer.core.localsaves.SaveException
import com.garlictransfer.core.localsaves.SaveIssue
import com.garlictransfer.core.localsaves.SaveExports
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveKey
import com.garlictransfer.core.localsaves.SaveReplacements
import com.garlictransfer.core.localsaves.replaceImport
import com.garlictransfer.core.localsaves.selectedFiles
import com.garlictransfer.core.localsaves.stageDownloaded
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.processing.GarlicSaves
import com.garlictransfer.core.processing.ProcessingException
import com.garlictransfer.core.processing.ProcessingIssue
import com.garlictransfer.core.processing.SaveJob
import com.garlictransfer.core.processing.SaveOperation
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun explainSaveError(context: Context, error: Exception): String {
    if (error is AccessDeniedException) return context.getString(R.string.browser_unavailable)
    if (error is FileAlreadyExistsException) return context.getString(R.string.library_exists, error.file)
    if (error is ProcessingException) return error.localized(context)
    if (error !is SaveException) return error.message ?: error.javaClass.simpleName
    val label = when (error.issue) {
        SaveIssue.PROFILE -> R.string.library_issue_profile
        SaveIssue.MISSING -> R.string.library_issue_missing
        SaveIssue.FORMAT -> R.string.library_issue_format
        SaveIssue.IDENTITY -> R.string.library_issue_identity
        SaveIssue.MATCH -> R.string.library_issue_match
        SaveIssue.DUPLICATE -> R.string.library_issue_duplicate
        SaveIssue.UNCHANGED -> R.string.library_issue_unchanged
        SaveIssue.CHANGED -> R.string.library_issue_changed
        SaveIssue.SPACE -> R.string.library_issue_space
        SaveIssue.DAMAGED -> R.string.library_issue_damaged
        SaveIssue.ARCHIVE -> R.string.library_issue_archive
        SaveIssue.LIMIT -> R.string.library_issue_limit
    }
    return listOf(context.getString(label), error.detail).filter { it.isNotBlank() }.joinToString("\n")
}

internal data class ImportedEdit(val batch: ImportedSave, val before: IncomingSave)
internal data class InputTarget(
    val keys: Set<SaveKey> = emptySet(),
    val single: Boolean = false,
    val merge: Boolean = false,
    val edit: ImportedEdit? = null,
) {
    val replacing get() = edit != null || keys.isNotEmpty()
}
internal enum class OutputMode { SINGLE, ZIP, FOLDER, COPY, MEMBERS }
internal data class OutputTarget(
    val keys: Set<SaveKey>, val mode: OutputMode, val batch: ImportedSave? = null,
    val members: List<IncomingSave> = emptyList(),
)
internal data class LibraryReview(
    val inputs: List<IncomingSave>,
    val plans: List<RestorePlan> = emptyList(),
    val label: String = "",
    val batch: ImportedSave? = null,
    val target: InputTarget? = null,
    val downloaded: Boolean = false,
    val selected: Set<String> = when {
        downloaded || inputs.size == 1 -> inputs.map { it.token }.toSet()
        else -> emptySet()
    },
) {
    val picked get() = inputs.filter { it.token in selected }
    fun toggle(file: IncomingSave) = copy(selected = when {
        file.token in selected -> selected - file.token
        target?.single == true -> setOf(file.token)
        else -> selected + file.token
    })
}

internal data class LibraryUiState(
    val profiles: List<String> = emptyList(),
    val profile: String? = null,
    val entries: List<LocalEntry> = emptyList(),
    val imports: List<ImportedSave> = emptyList(),
    val catalog: List<SaveEntry> = emptyList(),
    val expanded: Set<Game> = emptySet(),
    val selection: Set<SaveKey> = emptySet(),
    val notes: Map<SaveKey, String> = emptyMap(),
    val backups: Map<Game, List<RecoveryCopy>> = emptyMap(),
    val review: LibraryReview? = null,
    val confirmation: ProcessingConfirmation? = null,
    val processing: ProcessingProgress? = null,
    val result: String? = null,
    val busy: Boolean = false,
    val loaded: Boolean = false,
)

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    internal var ui by mutableStateOf(LibraryUiState())
        private set
    private val context = application
    private val preferences = context.getSharedPreferences("save_notes", Context.MODE_PRIVATE)
    private var active: Job? = null
    private var inbox: SaveInbox? = null
    private val imports = Profiles.imports(context)
    @Volatile private var service: GarlicSaves? = null

    @Synchronized
    private fun update(change: (LibraryUiState) -> LibraryUiState) { ui = change(ui) }

    private fun explain(error: Exception) = explainSaveError(context, error)

    private fun launchIo(block: (check: () -> Unit) -> Unit) {
        if (ui.busy) return
        update { it.copy(busy = true, result = null) }
        active = viewModelScope.launch(Dispatchers.IO) {
            try {
                block { ensureActive() }
            } catch (_: CancellationException) {
                update { it.copy(result = context.getString(R.string.library_cancelled)) }
            } catch (failure: Exception) {
                update { it.copy(result = context.getString(R.string.library_error, explain(failure))) }
            }
        }.apply {
            // A cancellation before the IO dispatcher starts must also unlock the screen.
            invokeOnCompletion { update { it.copy(busy = false) } }
        }
    }

    fun cancel() {
        active?.cancel()
        service?.let { client -> viewModelScope.launch(Dispatchers.IO) { client.disconnect() } }
    }
    fun dismissResult() = update { it.copy(result = null) }

    private fun noteKey(profile: String, id: Long, file: LocalFile) = "$profile:$id:${file.path}:${file.sha256}"
    fun saveNote(key: SaveKey, text: String) {
        val profile = ui.profile ?: return
        val file = ui.entries.single { it.id == key.entryId }.files.single { it.file == key.file }
        val note = text.trim().take(160)
        val prefKey = noteKey(profile, key.entryId, file)
        val editor = preferences.edit()
        if (note.isEmpty()) editor.remove(prefKey) else editor.putString(prefKey, note)
        editor.apply()
        update { it.copy(notes = it.notes + (key to note)) }
    }

    fun refresh() {
        if (ui.review == null) launchIo { load() }
    }

    private fun load() {
        Profiles.scratch(context)
        val saved = imports.list()
        update { it.copy(imports = saved) }
        val profiles = Profiles.available(context)
        val profile = ui.profile?.takeIf { it in profiles } ?: profiles.firstOrNull()
        var catalog = emptyList<SaveEntry>()
        var entries = emptyList<LocalEntry>()
        var backups = emptyMap<Game, List<RecoveryCopy>>()
        val notes = mutableMapOf<SaveKey, String>()
        if (profile != null) {
            val assets = Profiles.dir(context, profile)
            LocalSaves.locked(assets) {
                catalog = runCatching {
                    AndroidSqlDbFactory.open(Profiles.metadata(context, profile)).use {
                        Metadata.readInventory(it, emptySet()).first
                    }
                }.getOrDefault(emptyList())
                entries = try {
                    LocalSaves.inventory(assets)
                } catch (e: DtException) {
                    if (e.message?.startsWith("no downloaded saves") == true) emptyList() else throw e
                }
                entries.forEach { entry ->
                    entry.files.forEach { file ->
                        preferences.getString(noteKey(profile, entry.id, file), null)?.let {
                            notes[SaveKey(entry.id, file.file)] = it
                        }
                    }
                }
                backups = entries.map { it.game }.distinct().associateWith { SaveReplacements.backups(assets, it) }
            }
        }
        val valid = entries.filter { it.complete }.flatMap { it.keys }.toSet()
        update { it.copy(profiles = profiles, profile = profile, entries = entries, catalog = catalog, loaded = true,
            selection = it.selection.intersect(valid), backups = backups, notes = notes) }
    }

    fun selectProfile(hostId: String) {
        if (ui.busy || ui.review != null || hostId == ui.profile) return
        update { LibraryUiState(profile = hostId, profiles = it.profiles, imports = it.imports) }
        refresh()
    }

    fun toggle(game: Game) = update { it.copy(expanded = if (game in it.expanded) it.expanded - game else it.expanded + game) }

    fun select(keys: Set<SaveKey>) = update {
        it.copy(selection = if (it.selection.containsAll(keys)) it.selection - keys else it.selection + keys)
    }

    fun clearSelection() = update { it.copy(selection = emptySet()) }

    private fun plans(target: InputTarget, sources: List<IncomingSave>): List<RestorePlan> {
        if (target.keys.isEmpty()) return emptyList()
        val assets = Profiles.dir(context, ui.profile ?: throw SaveException(SaveIssue.PROFILE))
        if (!target.single) return SaveReplacements.preview(assets, target.keys, sources, target.merge)
        if (sources.size != 1) error(context.getString(R.string.library_one_required))
        return listOf(SaveReplacements.single(assets, target.keys.single(), sources.single()))
    }

    private fun stage(read: (SaveInbox, () -> Unit) -> LibraryReview) {
        if (ui.review != null) return
        launchIo { check ->
            val staging = SaveInbox(Profiles.scratch(context), check = check)
            try {
                val review = read(staging, check)
                review.inputs.forEach { it.token }
                check()
                inbox = staging
                update { it.copy(review = review) }
            } finally {
                if (inbox !== staging) staging.close()
            }
        }
    }

    internal fun preview(target: InputTarget, selection: SaveSelection) {
        stage { staging, check ->
            SaveDocuments(context.dataDir, check).read(staging, selection)
            val sources = staging.inspect()
            val name = selection.items.first().name
            val label = if (selection.items.size == 1) name
                else context.getString(R.string.library_batch_name, name, selection.items.size)
            LibraryReview(sources, label = label, target = target.takeIf { it.replacing })
        }
    }

    internal fun selectInput(file: IncomingSave) = update { it.copy(review = it.review?.toggle(file)) }

    internal fun selectWorkspace(files: List<IncomingSave>) = update { state ->
        val review = state.review ?: return@update state
        if (review.target?.single == true) return@update state
        val selected = review.selected
        val group = files.map { it.token }.toSet()
        state.copy(review = review.copy(selected = if (selected.containsAll(group)) selected - group else selected + group))
    }

    internal fun selectAllInputs() = update { state ->
        val review = state.review ?: return@update state
        if (review.target?.single == true) return@update state
        val tokens = if (review.selected.size == review.inputs.size) emptySet() else review.inputs.map { it.token }.toSet()
        state.copy(review = review.copy(selected = tokens))
    }

    private fun published(saved: ImportedSave) {
        val old = inbox
        inbox = null
        update { it.copy(review = null, imports = listOf(saved) + it.imports,
            result = context.getString(R.string.library_stored, saved.name, saved.count)) }
        old?.close()
    }

    fun importReview() {
        val review = ui.review ?: return
        val staged = inbox ?: return
        if (review.inputs.isEmpty() || review.target != null || review.plans.isNotEmpty()) return
        launchIo { check ->
            val picked = review.inputs.selectedFiles(review.selected.ifEmpty { review.inputs.map { it.token }.toSet() })
            val saved = if (review.batch == null && !review.downloaded && picked.size == review.inputs.size) {
                imports.save(staged, review.label, check)
            } else {
                val name = picked.singleOrNull()?.filename ?: context.getString(R.string.library_batch_name, picked.first().filename, picked.size)
                imports.saveFiles(picked, name, Profiles.scratch(context), check)
            }
            published(saved)
        }
    }

    internal fun openImport(batch: ImportedSave, target: InputTarget? = null) {
        stage { staging, check ->
            LibraryReview(imports.open(batch, staging, check), label = batch.name, batch = batch, target = target)
        }
    }

    fun openFromUpload(profile: String?, batch: ImportedSave) {
        if (ui.busy || ui.review != null) return
        if (profile != null && profile != ui.profile) update { LibraryUiState(profile = profile, imports = it.imports) }
        stage { staging, check ->
            load()
            LibraryReview(imports.open(batch, staging, check), label = batch.name, batch = batch)
        }
    }

    fun openDownloaded(keys: Set<SaveKey>) {
        val assets = Profiles.dir(context, ui.profile ?: return)
        stage { staging, check ->
            val files = stageDownloaded(assets, keys, staging, check)
            LibraryReview(files, label = context.getString(R.string.library_title), downloaded = true)
        }
    }

    internal fun targetImport(target: InputTarget) {
        val review = ui.review ?: return
        if (review.selected.isEmpty() || target.keys.isEmpty()) return
        launchIo { check ->
            val changes = plans(target, review.inputs.selectedFiles(review.selected))
            check()
            update { it.copy(review = review.copy(plans = changes)) }
        }
    }

    fun backToInputs() = update { state ->
        state.copy(review = state.review?.copy(plans = emptyList()))
    }

    /** Re-open the target after the source picker. The old ZIP's temporary files no longer exist. */
    fun replaceMember(includeProtected: Boolean) {
        val review = ui.review ?: return
        val edit = review.target?.edit ?: return
        val source = review.picked.singleOrNull() ?: return
        launchIo { check ->
            val scratch = Profiles.scratch(context)
            val saved = SaveInbox(scratch, check = check).use { original ->
                val files = imports.open(edit.batch, original, check)
                val changed = replaceImport(files, edit.before.token, source, includeProtected)
                val name = context.getString(R.string.library_revised_name, edit.batch.name)
                imports.saveFiles(changed, name, scratch, check)
            }
            published(saved)
        }
    }

    private fun authorizedClient(): GarlicSaves {
        val settings = AppSettings.load(context)
        if (!settings.useRemoteOracle || settings.workerKey.isBlank()) throw ProcessingException(ProcessingIssue.AUTH)
        return GarlicSaves(settings.serverUrl, settings.workerKey)
    }

    /** Resolve the entire input set locally. Nothing leaves the device in this step. */
    fun prepareProcessing(operation: SaveOperation) {
        val review = ui.review ?: return
        if (review.selected.isEmpty() || review.target != null || review.plans.isNotEmpty()) return
        launchIo { check ->
            val jobs = SaveJob.plan(operation, review.inputs, review.selected)
            val address = authorizedClient().endpoint
            check()
            update { it.copy(confirmation = ProcessingConfirmation(address, jobs)) }
        }
    }

    fun dismissProcessing() = update { it.copy(confirmation = null) }

    fun confirmProcessing() {
        val pending = ui.confirmation ?: return
        val review = ui.review ?: return
        if (ui.busy) return
        dismissProcessing()
        launchIo { check ->
            val client = authorizedClient()
            if (client.endpoint != pending.address) throw ProcessingException(ProcessingIssue.ADDRESS)
            val reports = mutableListOf<String>()
            var remaining = review.selected
            service = client
            try {
                for ((index, job) in pending.jobs.withIndex()) {
                    check()
                    try {
                        val name = context.getString(if (job.operation == SaveOperation.DECRYPT)
                            R.string.saves_decrypted else R.string.saves_encrypted, job.label)
                        val saved = job.execute(client, imports, Profiles.scratch(context), name, check) { step ->
                            update { it.copy(processing = ProcessingProgress(pending.jobs, index, step, reports.toList())) }
                        }
                        remaining = remaining - job.files.map { it.token }.toSet()
                        reports += context.getString(R.string.saves_done, saved.name)
                        update { it.copy(imports = listOf(saved) + it.imports) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        reports += job.label + "\n" + context.getString(R.string.library_error, explain(e))
                        if (e is ProcessingException && (e.issue == ProcessingIssue.AUTH || e.status == 429)) break
                    }
                }
            } catch (_: CancellationException) {
                reports += context.getString(R.string.saves_cancelled)
            } finally {
                service = null
                if (remaining.isNotEmpty()) reports += context.getString(R.string.saves_retry)
                update { it.copy(processing = null, review = review.copy(selected = remaining),
                    result = reports.joinToString("\n\n")) }
            }
        }
    }

    fun removeImport(batch: ImportedSave) {
        launchIo { check ->
            check()
            imports.remove(batch, Profiles.scratch(context))
            update { it.copy(imports = it.imports - batch) }
        }
    }

    fun dismissReview() {
        val old = inbox
        inbox = null
        update { it.copy(review = null) }
        viewModelScope.launch(Dispatchers.IO) { old?.close() }
    }

    fun previewBackup(copy: RecoveryCopy) {
        val assets = Profiles.dir(context, ui.profile ?: return)
        launchIo {
            val plan = SaveReplacements.previewBackup(assets, copy)
            update { it.copy(review = LibraryReview(emptyList(), listOf(plan))) }
        }
    }

    fun togglePin(copy: RecoveryCopy) {
        val assets = Profiles.dir(context, ui.profile ?: return)
        launchIo {
            SaveReplacements.pin(assets, copy, !copy.pinned)
            load()
        }
    }

    /** Failures in one game never commit part of that game or suppress the other results. */
    private fun <T> report(groups: Map<Game, T>, check: () -> Unit, action: (Game, T) -> String) {
        val messages = mutableListOf<String>()
        for ((game, target) in groups) {
            val label = "${game.title} · ${game.owner}"
            try {
                check()
                messages += "$label\n" + action(game, target)
            } catch (_: CancellationException) {
                messages += "$label\n" + context.getString(R.string.library_cancelled)
                break
            } catch (e: Exception) {
                messages += "$label\n" + context.getString(R.string.library_error, explain(e))
            }
        }
        update { it.copy(result = messages.joinToString("\n\n")) }
    }

    fun commit(includeProtected: Boolean) {
        val plans = ui.review?.plans ?: return
        val assets = Profiles.dir(context, ui.profile ?: return)
        val old = inbox
        inbox = null
        update { it.copy(review = null) }
        launchIo { check ->
            try {
                report(plans.associateBy { it.game }, check) { _, plan ->
                    val count = plan.selected(includeProtected).size
                    if (count > 0) SaveReplacements.commit(assets, plan, includeProtected, check)
                    context.getString(R.string.library_commit_result, count, plan.retained(includeProtected))
                }
            } finally {
                old?.close()
                clearSelection()
                load()
            }
        }
    }

    internal fun export(target: OutputTarget, tree: File) {
        val state = ui
        launchIo { check ->
            val documents = SaveDocuments(context.dataDir, check)
            val temporary = Files.createTempDirectory(Profiles.scratch(context).toPath(), "export-").toFile()
            try {
                when (target.mode) {
                    OutputMode.MEMBERS -> {
                        documents.exportMembers(tree, target.members, temporary)
                        update { it.copy(result = context.getString(R.string.library_exported)) }
                    }
                    OutputMode.COPY -> {
                        val original = target.batch?.let { imports.originals(it, check) } ?: checkNotNull(inbox).originals
                        documents.export(tree, original, "GarlicTransfer-${System.currentTimeMillis()}")
                        update { it.copy(result = context.getString(R.string.library_exported)) }
                    }
                    OutputMode.SINGLE -> {
                        val key = target.keys.single()
                        val assets = Profiles.dir(context, checkNotNull(state.profile))
                        val file = LocalSaves.export(assets, key.entryId, key.file, temporary)
                        documents.export(tree, file)
                        update { it.copy(result = context.getString(R.string.library_exported)) }
                    }
                    OutputMode.ZIP, OutputMode.FOLDER -> {
                        val assets = Profiles.dir(context, checkNotNull(state.profile))
                        val games = state.entries.associate { it.id to it.game }
                        report(target.keys.groupBy { games.getValue(it.entryId) }, check) { game, selected ->
                            val dir = File(temporary, "${game.title}-${game.owner}-${System.currentTimeMillis()}")
                            val backup = SaveExports.export(assets, selected.toSet(), state.catalog, dir, target.mode == OutputMode.ZIP, check)
                            documents.export(tree, backup.folder)
                            context.getString(if (backup.complete) R.string.library_export_complete else R.string.library_export_partial, backup.files)
                        }
                    }
                }
            } finally {
                temporary.deleteRecursively()
            }
        }
    }

    override fun onCleared() {
        active?.cancel()
        inbox?.close()
        super.onCleared()
    }
}

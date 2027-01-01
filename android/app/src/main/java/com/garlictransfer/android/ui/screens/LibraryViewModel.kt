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
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveKey
import com.garlictransfer.core.localsaves.SaveReplacements
import com.garlictransfer.core.metadata.Metadata
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class InputTarget(val keys: Set<SaveKey>, val single: Boolean = false, val merge: Boolean = false)
internal enum class OutputMode { SINGLE, ZIP, FOLDER, COPY }
internal data class OutputTarget(val keys: Set<SaveKey>, val mode: OutputMode, val batch: ImportedSave? = null)
internal data class LibraryReview(
    val inputs: List<IncomingSave>,
    val plans: List<RestorePlan>,
    val problem: String? = null,
    val label: String = "",
    val batch: ImportedSave? = null,
)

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
    private val imports = SaveImports(File(context.noBackupFilesDir, "save-imports"))

    @Synchronized
    private fun update(change: (LibraryUiState) -> LibraryUiState) { ui = change(ui) }

    private fun explain(error: Exception): String {
        if (error is AccessDeniedException) return context.getString(R.string.browser_unavailable)
        if (error is FileAlreadyExistsException) return context.getString(R.string.library_exists, error.file)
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

    fun cancel() { active?.cancel() }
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
            try {
                LibraryReview(sources, plans(target, sources), label = label)
            } catch (failure: Exception) {
                LibraryReview(sources, emptyList(), explain(failure), label)
            }
        }
    }

    fun importReview() {
        val review = ui.review ?: return
        if (review.batch != null || review.inputs.isEmpty()) return
        val staged = inbox ?: return
        launchIo { check ->
            val saved = imports.save(staged, review.label, check)
            inbox = null
            update { it.copy(review = null, imports = listOf(saved) + it.imports,
                result = context.getString(R.string.library_stored, saved.name, saved.count)) }
            staged.close()
        }
    }

    fun openImport(batch: ImportedSave) {
        stage { staging, check ->
            LibraryReview(imports.open(batch, staging, check), emptyList(), label = batch.name, batch = batch)
        }
    }

    internal fun targetImport(target: InputTarget, sources: List<IncomingSave>) {
        val review = ui.review ?: return
        if (review.batch == null || sources.isEmpty() || target.keys.isEmpty()) return
        launchIo { check ->
            val changes = plans(target, sources)
            check()
            update { it.copy(review = review.copy(inputs = sources, plans = changes)) }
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

package com.garlictransfer.android.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.garlictransfer.android.R
import com.garlictransfer.android.root.SaveRootConnection
import com.garlictransfer.android.ui.components.formatBytes
import com.topjohnwu.superuser.nio.FileSystemManager
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun hasStorage(context: Context) = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
    else context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

/** No document-provider intents. Settings and root are opened only by their respective buttons. */
@Composable
internal fun SaveFileBrowser(
    title: String,
    hint: String,
    output: Boolean,
    single: Boolean,
    dismiss: () -> Unit,
    choose: (SaveSelection) -> Unit,
) {
    val context = LocalContext.current
    val storage = remember { Environment.getExternalStorageDirectory() }
    val downloads = remember { File(storage, Environment.DIRECTORY_DOWNLOADS) }
    val appFolder = remember { context.getExternalFilesDir(null) }
    val scope = rememberCoroutineScope()
    var shared by remember { mutableStateOf(hasStorage(context)) }
    var path by remember { mutableStateOf(if (shared) downloads.path else appFolder?.path ?: storage.path) }
    var draft by remember { mutableStateOf(path) }
    var revision by remember { mutableStateOf(0) }
    var root by remember { mutableStateOf<FileSystemManager?>(null) }
    var connection by remember { mutableStateOf<SaveRootConnection?>(null) }
    var asking by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var listing by remember(path, revision, root) { mutableStateOf<List<BrowserEntry>?>(null) }
    var denied by remember(path, revision, root) { mutableStateOf(false) }
    var canImportFolder by remember(path, revision, root) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var picked by remember(path, revision, root) { mutableStateOf(emptySet<File>()) }
    val folder = remember(path, root) { root?.getFile(path) ?: File(path) }
    fun navigate(value: String) {
        val next = File(value)
        if (!next.isAbsolute) {
            notice = R.string.browser_absolute
            return
        }
        path = next.normalize().path
        draft = path
        notice = null
        revision++
    }
    fun storageChanged() {
        shared = hasStorage(context)
        if (shared) navigate(if (path == appFolder?.path) downloads.path else path)
        else notice = R.string.browser_storage_denied
    }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { storageChanged() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { storageChanged() }
    fun askShared() {
        if (Build.VERSION.SDK_INT < 30) {
            legacy.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        } else {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            runCatching { settings.launch(intent) }.recoverCatching {
                settings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.onFailure { notice = R.string.browser_storage_denied }
        }
    }
    fun toggleRoot() {
        connection?.close()
        connection = null
        if (root != null) {
            root = null
            notice = null
            return
        }
        asking = true
        notice = null
        val session = SaveRootConnection {
            root = null
            connection = null
            notice = R.string.browser_root_denied
        }
        connection = session
        scope.launch {
            try {
                root = session.connect(context)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                root = null
            } finally {
                asking = false
                if (root == null) {
                    session.close()
                    connection = null
                    notice = R.string.browser_root_denied
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { connection?.close() }
    }
    LaunchedEffect(folder, revision, root) {
        try {
            listState.scrollToItem(0)
            val (entries, importable) = withContext(Dispatchers.IO) {
                val files = SaveDocuments(context.dataDir) { ensureActive() }
                val children = files.entries(folder).filter { !output || it.directory }
                children to (children.isNotEmpty() && !output && files.canImportFolder(folder))
            }
            canImportFolder = importable
            listing = entries
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            denied = true
        }
    }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.imePadding().widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.96f),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            val focus = LocalFocusManager.current
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = dismiss) { Icon(Icons.Outlined.Close, stringResource(R.string.cancel)) }
                }
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.browser_path)) },
                    leadingIcon = {
                        IconButton(enabled = path != "/", onClick = { folder.parent?.let(::navigate) }) {
                            Icon(Icons.Outlined.ArrowUpward, stringResource(R.string.browser_parent))
                        }
                    },
                    trailingIcon = {
                        TextButton(onClick = { navigate(draft); focus.clearFocus() }) {
                            Text(stringResource(R.string.browser_go))
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { navigate(draft); focus.clearFocus() }),
                )
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
                    item {
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TextButton(onClick = { navigate("/data") }) { Text("/data/") }
                            TextButton(onClick = { navigate(downloads.path) }) { Text(stringResource(R.string.browser_downloads)) }
                            TextButton(onClick = { navigate(storage.path) }) { Text(stringResource(R.string.browser_storage)) }
                            TextButton(onClick = { navigate(File(storage, "Android/data").path) }) { Text("Android/data") }
                            if (appFolder != null) TextButton(onClick = { navigate(appFolder.path) }) {
                                Text(stringResource(R.string.browser_app))
                            }
                            TextButton(onClick = { navigate("/") }) { Text("/") }
                        }
                        if (!output || !shared) {
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                if (!output) TextButton(enabled = !asking, onClick = ::toggleRoot) {
                                    Text(stringResource(if (root == null) R.string.browser_root else R.string.browser_root_off))
                                }
                                if (!shared && root == null) TextButton(onClick = ::askShared) {
                                    Text(stringResource(R.string.browser_allow_storage))
                                }
                            }
                        }
                        val issue = notice ?: if (denied) {
                            if (!output && root == null) R.string.browser_restricted else R.string.browser_unavailable
                        } else null
                        val message = when {
                            issue != null -> stringResource(issue)
                            !output && !canImportFolder && listing?.isNotEmpty() == true -> stringResource(R.string.browser_child)
                            else -> hint
                        }
                        Text(message, style = MaterialTheme.typography.bodySmall,
                            color = if (issue == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        HorizontalDivider(Modifier.padding(top = 8.dp))
                        if (asking || listing == null && !denied) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (listing?.isEmpty() == true) Text(stringResource(R.string.browser_empty), Modifier.padding(vertical = 16.dp))
                    }
                    items(listing.orEmpty(), key = { it.file.path }) { item ->
                        val file = item.file
                        val selected = file in picked
                        Row(Modifier.fillMaxWidth().clickable(enabled = !asking) {
                            focus.clearFocus()
                            when {
                                item.directory -> navigate(file.path)
                                selected -> picked -= file
                                single -> picked = setOf(file)
                                else -> picked += file
                            }
                        }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val icon = when {
                                item.directory -> Icons.Outlined.Folder
                                file.extension.equals("zip", true) -> Icons.Outlined.FolderZip
                                else -> Icons.Outlined.Description
                            }
                            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f)) {
                                Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (!item.directory) Text(formatBytes(item.size), style = MaterialTheme.typography.bodySmall)
                            }
                            if (!item.directory) Checkbox(checked = selected, onCheckedChange = null)
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                    Button(
                        enabled = !asking && listing != null && draft == path && (output || picked.isNotEmpty() || canImportFolder),
                        onClick = {
                            choose(if (picked.isEmpty()) SaveSelection(listOf(folder), true) else SaveSelection(picked.toList(), false))
                        }, modifier = Modifier.weight(1f),
                    ) {
                        Text(when {
                            output -> stringResource(R.string.browser_export_here)
                            picked.isEmpty() -> stringResource(R.string.browser_folder)
                            else -> stringResource(R.string.browser_files, picked.size)
                        })
                    }
                }
            }
        }
    }
}

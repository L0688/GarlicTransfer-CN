package com.garlictransfer.android.ui.screens

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.garlictransfer.android.R
import com.garlictransfer.android.ui.components.formatBytes
import com.garlictransfer.core.processing.ProcessingException
import com.garlictransfer.core.processing.ProcessingIssue
import com.garlictransfer.core.processing.ProcessingStep
import com.garlictransfer.core.processing.SaveJob
import com.garlictransfer.core.processing.SaveOperation

internal data class ProcessingConfirmation(val address: String, val jobs: List<SaveJob>)
internal data class ProcessingProgress(
    val jobs: List<SaveJob>, val index: Int, val step: ProcessingStep, val reports: List<String>,
)

internal fun ProcessingException.localized(context: Context): String {
    val message = when (issue) {
        ProcessingIssue.AUTH -> R.string.library_no_service
        ProcessingIssue.ADDRESS -> R.string.saves_address_error
        ProcessingIssue.IMAGE -> R.string.saves_image_error
        ProcessingIssue.WORKSPACE -> R.string.saves_workspace_error
        ProcessingIssue.RESPONSE -> R.string.saves_response_error
        ProcessingIssue.FAILED -> R.string.saves_job_failed
        ProcessingIssue.TIMEOUT -> R.string.saves_timeout
        ProcessingIssue.NETWORK -> R.string.saves_network
    }
    return listOfNotNull(context.getString(message), status?.let { "HTTP $it" }).joinToString(" · ")
}

@Composable
internal fun ProcessingDialog(batch: ProcessingConfirmation, dismiss: () -> Unit, send: () -> Unit) {
    var authorized by remember(batch) { mutableStateOf(false) }
    val encrypt = batch.jobs.first().operation == SaveOperation.ENCRYPT
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (encrypt) R.string.saves_encrypt else R.string.saves_decrypt)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text(batch.address, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.saves_scope, batch.jobs.size,
                        formatBytes(batch.jobs.sumOf { job -> job.files.sumOf { it.size } })))
                    if (encrypt) Text(stringResource(R.string.saves_workspace_scope))
                }
                batch.jobs.forEachIndexed { index, job ->
                    item { Text("${index + 1}. ${job.label}", style = MaterialTheme.typography.titleSmall) }
                    items(job.files) { file -> Caption("${file.displayPath} · ${formatBytes(file.size)}") }
                }
                item {
                    Row(Modifier.fillMaxWidth().clickable { authorized = !authorized }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(authorized, null)
                        Text(stringResource(R.string.saves_consent))
                    }
                }
            }
        },
        confirmButton = { Button(onClick = send, enabled = authorized) { Text(stringResource(R.string.saves_submit)) } },
        dismissButton = { CancelButton(dismiss) },
    )
}

@Composable
internal fun ProcessingProgressDialog(state: ProcessingProgress, cancel: () -> Unit) {
    val step = when (state.step) {
        ProcessingStep.PREPARE -> R.string.library_working
        ProcessingStep.SEND -> R.string.saves_sending
        ProcessingStep.QUEUED -> R.string.saves_queued
        ProcessingStep.RUNNING -> R.string.saves_running
        ProcessingStep.DOWNLOAD -> R.string.saves_receiving
        ProcessingStep.VERIFY -> R.string.saves_verifying
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.saves_progress, state.index + 1, state.jobs.size)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(step) + " · " + state.jobs[state.index].label)
                    Caption(stringResource(R.string.saves_interrupt_hint))
                }
                itemsIndexed(state.jobs) { index, job ->
                    when {
                        index < state.index -> Caption(state.reports[index])
                        index > state.index -> Caption(stringResource(R.string.saves_waiting, job.label))
                    }
                }
            }
        },
        confirmButton = { CancelButton(cancel) },
    )
}

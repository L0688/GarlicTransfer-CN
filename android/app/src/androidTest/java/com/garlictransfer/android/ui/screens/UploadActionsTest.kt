package com.garlictransfer.android.ui.screens

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.garlictransfer.android.R
import com.garlictransfer.android.settings.ListenerMode
import com.garlictransfer.android.settings.TransferMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UploadActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun modeChangeAndManualIpRemainEditableBeforeConfirmation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mode = mutableStateOf(TransferMode.AUTO)
        val state = mutableStateOf(UploadUiState(listener = ListenerMode.HIGH))
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                TransferModePicker(mode.value) { mode.value = it }
                if (mode.value == TransferMode.ROOTLESS) {
                    UploadAddress(state.value, true) { state.value = state.value.copy(targetOverride = it) }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.mode_auto)).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.mode_rootless)).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("192.168.0.10")
        compose.onNodeWithText("192.168.0.10").assertIsEnabled()
        compose.onNodeWithText(context.getString(R.string.mode_root)).performClick()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test fun confirmationToActiveAndBackKeepsTheButtonGroupBalanced() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vm = UploadViewModel(context.applicationContext as Application)
        val start = context.getString(R.string.upload_start)
        val stop = context.getString(R.string.upload_stop)
        val ui = mutableStateOf(UploadUiState())
        val active = mutableStateOf(false)
        compose.setContent {
            UploadActions(ui.value, vm, active.value, enabled = !active.value && !ui.value.checking)
        }

        compose.onNodeWithText(start).assertIsEnabled()
        repeat(2) {
            compose.runOnIdle { ui.value = UploadUiState(checking = true) }
            compose.onNodeWithText(start).assertIsNotEnabled()

            // Preparing can arrive before the view model clears its check. No service or root needed.
            compose.runOnIdle { active.value = true }
            compose.onNodeWithText(stop).assertIsEnabled()
            compose.onNodeWithText(start).assertDoesNotExist()
            compose.runOnIdle { ui.value = UploadUiState() }
            compose.onNodeWithText(stop).assertIsEnabled()

            compose.runOnIdle { active.value = false }
            compose.onNodeWithText(start).assertIsEnabled()
            compose.onNodeWithText(stop).assertDoesNotExist()
        }
    }
}

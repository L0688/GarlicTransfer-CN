package com.garlictransfer.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.garlictransfer.core.DiscoveredConsole

sealed interface Screen {
    data object Discover : Screen
    data object FindUsers : Screen
    data class Console(val console: DiscoveredConsole, val forUpload: Boolean = false) : Screen
    data object Library : Screen
    data object Upload : Screen
    data object Settings : Screen
    data object Help : Screen
}

class AppViewModel : ViewModel() {
    var screen by mutableStateOf<Screen>(Screen.Discover)
        private set

    private var beforeSettings: Screen = Screen.Discover

    fun navigate(target: Screen) {
        if (target == Screen.Settings && screen != Screen.Settings) {
            beforeSettings = if (screen == Screen.Upload) Screen.Upload else Screen.Discover
        }
        screen = target
    }

    fun openConsole(console: DiscoveredConsole) {
        screen = Screen.Console(console, forUpload = screen == Screen.FindUsers)
    }

    fun closeConsole() {
        screen = when (val current = screen) {
            Screen.FindUsers -> Screen.Upload
            is Screen.Console -> if (current.forUpload) Screen.FindUsers else Screen.Discover
            Screen.Settings -> beforeSettings
            else -> Screen.Discover
        }
    }

    // Help opens over any tab; Back returns to the tab it came from.
    private var beforeHelp: Screen = Screen.Discover

    fun openHelp() {
        if (screen != Screen.Help) beforeHelp = screen
        screen = Screen.Help
    }

    fun closeHelp() {
        screen = beforeHelp
    }
}

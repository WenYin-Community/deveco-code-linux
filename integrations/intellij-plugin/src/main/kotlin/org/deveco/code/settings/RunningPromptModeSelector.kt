package org.deveco.code.settings

internal class RunningPromptModeSelector :
    SettingsDropdownSelector<RunningPromptMode>(
        options = RunningPromptMode.entries,
        initialValue = RunningPromptMode.QUEUE,
        optionLabel = { it.toString() },
    ) {
    var mode: RunningPromptMode
        get() = value
        set(newMode) {
            value = newMode
        }
}

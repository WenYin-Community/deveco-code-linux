package org.deveco.code.settings

import com.intellij.ide.util.PropertiesComponent
import org.deveco.code.MyMessageBundle

internal enum class RunningPromptMode(private val id: String, private val labelKey: String) {
    QUEUE("queue", "settings.runningPrompt.queue"),
    INTERJECT("interject", "settings.runningPrompt.interject"),
    ;

    override fun toString(): String = MyMessageBundle.message(labelKey)

    companion object {
        fun fromId(id: String?): RunningPromptMode = entries.firstOrNull { it.id == id } ?: QUEUE
    }
}

internal object ComposerSettingsStore {
    private const val RUNNING_PROMPT_MODE_KEY = "deveco.composer.runningPromptMode"

    fun readRunningPromptMode(): RunningPromptMode =
        RunningPromptMode.fromId(PropertiesComponent.getInstance().getValue(RUNNING_PROMPT_MODE_KEY))

    fun writeRunningPromptMode(mode: RunningPromptMode) {
        PropertiesComponent.getInstance().setValue(
            RUNNING_PROMPT_MODE_KEY,
            mode.name.lowercase(),
            RunningPromptMode.QUEUE.name.lowercase(),
        )
    }

    internal fun clearForTest() {
        PropertiesComponent.getInstance().unsetValue(RUNNING_PROMPT_MODE_KEY)
    }
}

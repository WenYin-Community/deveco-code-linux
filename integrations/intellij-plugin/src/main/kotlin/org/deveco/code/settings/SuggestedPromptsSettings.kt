package org.deveco.code.settings

import com.intellij.ide.util.PropertiesComponent
import com.intellij.util.messages.Topic

/**
 * The next-turn suggestion switch. It is an IDE-level preference because the
 * plugin is the only party that issues the request; turning it off stops
 * requests and clears any capsule already shown.
 */
internal object SuggestedPromptsSettingsStore {
    private const val ENABLED_KEY = "deveco.suggestions.enabled"

    fun isEnabled(): Boolean = PropertiesComponent.getInstance().getBoolean(ENABLED_KEY, true)

    fun writeEnabled(enabled: Boolean) {
        PropertiesComponent.getInstance().setValue(ENABLED_KEY, enabled, true)
    }

    internal fun clearForTest() {
        PropertiesComponent.getInstance().unsetValue(ENABLED_KEY)
    }
}

internal fun interface SuggestedPromptsSettingsListener {
    fun onSuggestedPromptsEnabledChanged(enabled: Boolean)
}

internal val SUGGESTED_PROMPTS_SETTINGS_TOPIC: Topic<SuggestedPromptsSettingsListener> = Topic.create(
    "DevEco Suggested Prompts Settings",
    SuggestedPromptsSettingsListener::class.java,
)

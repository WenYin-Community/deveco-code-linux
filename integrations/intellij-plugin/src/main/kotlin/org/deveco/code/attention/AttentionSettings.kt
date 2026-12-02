package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * Application-level switches for session notifications.
 *
 * Kept separate from the CLI `attention.*` settings: the IDE has its own focus
 * model and delivery pipeline, and sharing the switch would silently couple the
 * terminal and the IDE.
 */
@State(name = "DevEcoCodeAttention", storages = [Storage("deveco-attention.xml")])
class AttentionSettings : PersistentStateComponent<AttentionSettings.State> {

    class State {
        var enabled: Boolean = true

        // false = notify even while the session is being viewed (the default).
        // true = suppress only the session currently selected in the IDE; other
        // sessions still alert while the IDE is in the foreground.
        var suppressWhenFocused: Boolean = false
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    val enabled: Boolean get() = state.enabled

    val suppressWhenFocused: Boolean get() = state.suppressWhenFocused

    fun setEnabled(value: Boolean) {
        state.enabled = value
    }

    fun setSuppressWhenFocused(value: Boolean) {
        state.suppressWhenFocused = value
    }

    companion object {
        fun getInstance(): AttentionSettings =
            ApplicationManager.getApplication().getService(AttentionSettings::class.java)
    }
}

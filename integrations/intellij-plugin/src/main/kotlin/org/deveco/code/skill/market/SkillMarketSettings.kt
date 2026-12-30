package org.deveco.code.skill.market

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * Skill market preferences (auto-update toggle, on by default), registered in
 * plugin.xml as a descriptor service (repo convention); gates the producer side.
 */
@State(name = "DevEcoSkillMarketSettings", storages = [Storage("deveco-skill-market-settings.xml")])
class SkillMarketSettings : PersistentStateComponent<SkillMarketSettings.MyState> {
    private var state = MyState()

    override fun getState(): MyState = state

    override fun loadState(loaded: MyState) {
        state = loaded
    }

    /** Auto-update toggle; on by default (the user opts out of silent updates). */
    var autoUpdate: Boolean
        get() = state.autoUpdate
        set(value) {
            state.autoUpdate = value
        }

    class MyState {
        var autoUpdate: Boolean = true
    }

    companion object {
        fun getInstance(): SkillMarketSettings =
            ApplicationManager.getApplication().getService(SkillMarketSettings::class.java)
    }
}

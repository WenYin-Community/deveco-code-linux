package org.deveco.code.skill.market

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Install registry (enName -> version/sha256/installedAt) persisted in XML; the zip
 * carries no version, so this is the only local source for the three-state.
 */
@State(name = "DevEcoSkillMarketState", storages = [Storage("deveco-skill-market-state.xml")])
internal class SkillMarketStateService : PersistentStateComponent<SkillMarketStateService.MyState> {
    private var state = MyState()

    override fun getState(): MyState = state

    override fun loadState(loaded: MyState) {
        state = loaded
    }

    /** Records an install/update: the marketplace version that was installed. */
    fun record(enName: String, version: String, sha256: String) {
        state.installed[enName] = Record().apply {
            this.version = version
            this.sha256 = sha256
            installedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }
    }

    fun remove(enName: String) {
        state.installed.remove(enName)
    }

    /** The registry entry, or null when this skill was never installed from the marketplace. */
    fun recordOf(enName: String): InstalledSkillRecord? {
        val record = state.installed[enName] ?: return null
        return InstalledSkillRecord(enName, record.version, record.sha256, record.installedAt)
    }

    fun all(): Map<String, InstalledSkillRecord> = state.installed.mapValues { (name, record) ->
        InstalledSkillRecord(name, record.version, record.sha256, record.installedAt)
    }

    /** XmlSerializer bean: needs a no-arg constructor and read/write properties. */
    class Record {
        var version: String = ""
        var sha256: String = ""
        var installedAt: String = ""
    }

    class MyState {
        var installed: MutableMap<String, Record> = ConcurrentHashMap()
    }

    companion object {
        fun getInstance(): SkillMarketStateService =
            ApplicationManager.getApplication().getService(SkillMarketStateService::class.java)
    }
}

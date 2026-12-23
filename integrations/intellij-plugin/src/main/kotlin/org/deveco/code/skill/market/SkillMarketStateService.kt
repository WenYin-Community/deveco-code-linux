package org.deveco.code.skill.market

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Install registry persisted in XML — the only local source for the three-state.
 * An unparseable file is backed up as `<name>.corrupt`, never silently wiped.
 */
@State(name = "DevEcoSkillMarketState", storages = [Storage("deveco-skill-market-state.xml")])
internal class SkillMarketStateService : PersistentStateComponent<SkillMarketStateService.MyState> {
    private val log = Logger.getInstance(SkillMarketStateService::class.java)

    private var state = MyState()

    /** Set by [loadState]; false after init when the file's XML failed to parse. */
    private var loadAttempted = false
    private var unreadableHandled = false

    /** Test seam: overrides the on-disk "state file has entries" probe. */
    internal var stateFileHasEntriesForTest: Boolean? = null

    private fun stateFileHasEntries(): Boolean {
        stateFileHasEntriesForTest?.let { return it }
        return runCatching {
            val file = stateFilePath()
            Files.isRegularFile(file) && Files.readString(file).contains("<entry")
        }.getOrDefault(false)
    }

    private fun stateFilePath(): Path =
        Path.of(PathManager.getConfigDir().toString(), "options", "deveco-skill-market-state.xml")

    /** True when the persisted file exists but never reached [loadState] (unparseable). */
    internal fun hasUnreadableStateFile(): Boolean = !loadAttempted && !unreadableHandled && stateFileHasEntries()

    override fun getState(): MyState {
        if (hasUnreadableStateFile()) {
            unreadableHandled = true
            runCatching {
                val file = stateFilePath()
                val backup = file.resolveSibling(file.fileName.toString() + ".corrupt")
                Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING)
                log.warn(
                    "Skill market state file was unreadable and has been backed up to ${backup.fileName}; " +
                        "market records restart empty — reinstall market skills to rebuild their records",
                )
            }.onFailure { log.warn("Could not back up the unreadable skill market state file", it) }
        }
        return state
    }

    override fun loadState(loaded: MyState) {
        loadAttempted = true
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

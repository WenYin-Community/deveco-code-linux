package org.deveco.code.session.command

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.command.CommandCatalog
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.command.SkillBody
import org.deveco.code.session.model.command.SkillExpansionIndex
import org.deveco.code.session.model.command.buildCommandCatalog
import org.deveco.code.session.model.command.buildSubtaskCommandNames
import org.deveco.code.session.model.command.expandCommandTemplate
import org.deveco.code.session.model.command.hasShellSubstitution
import org.deveco.code.session.model.command.isSubtaskCommand
import org.deveco.code.session.model.command.selectServerCommands
import org.deveco.code.session.model.command.slashCommandArgs
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptAudience
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.skill.SkillStore

/**
 * Session-scoped command and skill catalog backed by the backend registry and
 * the user's skill selections.
 */
internal class SessionCommands(
    private val project: Project,
    private val service: AcpClientService,
    private val sessionId: () -> String,
    private val onRefreshed: () -> Unit,
    private val log: Logger = Logger.getInstance(SessionCommands::class.java),
) {
    private val stateLock = Any()

    @Volatile
    private var skillScopes: Map<String, DevEcoHttpApi.SkillScope> = emptyMap()

    @Volatile
    private var lastAvailableCommandsUpdate: SessionUpdate.AvailableCommandsUpdate? = null

    @Volatile
    private var lastAcuNames: Set<String> = emptySet()

    @Volatile
    private var lastSkillEntries: List<DevEcoHttpApi.SkillEntry> = emptyList()

    @Volatile
    private var lastDiskEntries: List<DevEcoHttpApi.SkillEntry> = emptyList()

    @Volatile
    private var lastHttpCommands: List<DevEcoHttpApi.CommandEntry> = emptyList()

    @Volatile
    private var dataLoaded = false

    @Volatile
    private var expansionIndex: SkillExpansionIndex = SkillExpansionIndex.EMPTY

    @Volatile
    var debugModeActive: Boolean = false
        private set

    var commands by mutableStateOf(emptyList<CommandChoice>())
        private set

    val skillScopeByName: Map<String, DevEcoHttpApi.SkillScope>
        get() = skillScopes

    val skillExpansionIndex: SkillExpansionIndex
        get() = expansionIndex

    fun refresh() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                // Read /skill without disposing first: a rescan can oscillate
                // same-named cross-scope skills and make the slash popup flicker.
                val skills = SkillStore.stableSkillEntries(service)
                SkillStore.syncPendingSkillPrefs(project, skills.map { it.name }.toSet())
                val disk = SkillStore.diskUserSkillEntries(project, service, skills)
                val httpCommands = runCatching { service.commandEntries() }.getOrElse { emptyList() }
                synchronized(stateLock) {
                    lastSkillEntries = skills
                    lastDiskEntries = disk
                    lastHttpCommands = httpCommands
                    skillScopes = skills.associate { it.name to it.scope }
                    expansionIndex = SkillExpansionIndex.build(
                        skills.map { SkillBody(it.name, it.content) },
                    )
                    dataLoaded = true
                    rebuildCatalogLocked()
                }
                onRefreshed()
            } catch (e: Exception) {
                log.warn("refreshCommands failed for ${sessionId()}", e)
            }
        }
    }

    fun acceptAvailableCommands(update: SessionUpdate.AvailableCommandsUpdate) {
        val changed: Boolean
        synchronized(stateLock) {
            val names = update.availableCommands.map { it.name }.toSet()
            changed = names != lastAcuNames
            lastAcuNames = names
            lastAvailableCommandsUpdate = update
            rebuildCatalogLocked()
        }
        if (changed) refresh()
    }

    fun acceptCachedCommands(cached: List<CommandChoice>) {
        if (cached.isEmpty()) return
        synchronized(stateLock) {
            commands = cached
        }
    }

    fun subtaskCommandNames(): Set<String> {
        val registry = service.cachedCommandEntries()
        if (registry.isEmpty()) return BUILTIN_SUBTASK_COMMANDS
        return buildSubtaskCommandNames(registry.map { it.name to it.subtask })
    }

    fun savesReplayableSlashText(text: String): Boolean {
        val name = slashCommandName(text) ?: return false
        if (name == "compact" || name == "debug") return false
        return name !in subtaskCommandNames()
    }

    fun expandedSlashEcho(text: String): String? {
        if (!savesReplayableSlashText(text)) return null
        val name = slashCommandName(text) ?: return null
        if (commands.firstOrNull { it.name == name }?.kind != CommandKind.COMMAND) return null
        val template = service.cachedCommandEntries().firstOrNull { it.name == name }?.template
        if (template.isNullOrEmpty() || hasShellSubstitution(template)) return null
        return expandCommandTemplate(template, slashCommandArgs(text)).trim()
    }

    fun isCompactCommand(text: String): Boolean = slashCommandName(text) == "compact"

    fun isSubtaskCommand(text: String): Boolean = isSubtaskCommand(text, subtaskCommandNames())

    fun isDebugCommand(text: String): Boolean = slashCommandName(text) == "debug"

    fun isInternalOnlyCommand(text: String): Boolean =
        isSubtaskCommand(text) || isCompactCommand(text) || isDebugCommand(text)

    fun skipsReplayIndex(text: String): Boolean = isSubtaskCommand(text) ||
        isCompactCommand(text) ||
        (isDebugCommand(text) && isDebugEcho(slashCommandArgs(text).lowercase()))

    fun isDebugEcho(args: String): Boolean = args in DEBUG_ECHO_ARGS || (args.isEmpty() && debugModeActive)

    fun updateDebugMode(name: String?, args: String) {
        if (name != "debug") return
        when {
            args == "clear" -> debugModeActive = false
            args.isNotEmpty() -> debugModeActive = true
        }
    }

    fun updateDebugMode(text: String) {
        updateDebugMode(slashCommandName(text), slashCommandArgs(text).lowercase())
    }

    fun setDebugModeActive(active: Boolean) {
        debugModeActive = active
    }

    fun resetDebugMode() {
        debugModeActive = false
    }

    fun restoreSkillExpansionText(text: String): String? {
        if (text.isEmpty() || text.startsWith("/")) return null
        return expansionIndex.match(text)?.toTypedText()
    }

    fun restoreSkillExpansionsInMessages(conversation: ConversationThread) {
        if (expansionIndex === SkillExpansionIndex.EMPTY) return
        conversation.items().forEach { item ->
            if (item !is ConversationItem.User || item.internalOnly) return@forEach
            val expandedText = item.displayText
            val restored = restoreSkillExpansionText(expandedText) ?: return@forEach
            conversation.replaceMessage(
                item.copy(
                    input = item.input.copy(
                        prompt = Prompt(
                            parts = item.input.prompt.parts.map { part ->
                                if (part is PromptPart.Text && part.audience == PromptAudience.USER) {
                                    part.copy(text = restored)
                                } else {
                                    part
                                }
                            },
                            expandedTextSnapshot = null,
                        ),
                    ),
                ),
            )
        }
    }

    private fun rebuildCatalogLocked() {
        val serverCommands = availableServerCommands()
        val availableNames = serverCommands.map { it.name }.toSet()
        val knownSkillNames = (
            lastSkillEntries.map { it.name } +
                lastDiskEntries.map { it.name }
            ).toSet()
        val skillCommands = if (dataLoaded) {
            SkillStore.filterSlashSkills(lastSkillEntries, lastDiskEntries, project, availableNames)
                .map {
                    CommandChoice(
                        it.name,
                        it.description,
                        CommandKind.SKILL,
                        it.scope.name.lowercase(),
                    )
                }
        } else {
            commands.filter { it.kind == CommandKind.SKILL }
        }
        val catalog = buildCommandCatalog(
            serverCommands = serverCommands,
            skillCommands = skillCommands,
            knownSkillNames = knownSkillNames,
            subtaskCommandNames = lastHttpCommands
                .takeIf { it.isNotEmpty() }
                ?.filter { it.subtask }
                ?.map { it.name }
                ?.toSet()
                ?: BUILTIN_SUBTASK_COMMANDS,
        )
        commands = catalog.commands
    }

    private fun availableServerCommands(): List<CommandCatalog.ServerCommand> {
        val httpCommands = lastHttpCommands.map {
            CommandCatalog.ServerCommand(it.name, it.description, it.source)
        }
        val fallbackCommands = lastAvailableCommandsUpdate?.availableCommands
            ?.map { CommandCatalog.ServerCommand(it.name, it.description, sourceOf(it._meta)) }
            .orEmpty()
        return selectServerCommands(httpCommands, fallbackCommands)
    }

    private fun sourceOf(meta: JsonElement?): String? = (meta as? JsonObject)
        ?.get("source")
        ?.let { it as? JsonPrimitive }
        ?.contentOrNull

    private companion object {
        val BUILTIN_SUBTASK_COMMANDS = setOf("review", "analyze")
        val DEBUG_ECHO_ARGS = setOf("status", "clear")
    }
}

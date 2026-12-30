package org.deveco.code.session.configuration

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionConfigSelectOption
import com.agentclientprotocol.model.SessionConfigSelectOptions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.SessionModelStore
import org.deveco.code.session.model.EffortChoice
import org.deveco.code.session.model.ModelPreferenceResolver
import org.deveco.code.session.model.configuration.ModeChoice
import org.deveco.code.session.model.configuration.ModelChoice
import org.deveco.code.session.model.effortDisplayName
import org.deveco.code.session.model.effortToApply
import org.deveco.code.session.model.forwardedDefaultEffort
import org.deveco.code.session.model.rememberedEffortTarget
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime model and mode catalog for one session. It owns only configuration
 * projection; the Controller remains responsible for session lifecycle and
 * presenting errors.
 */
@Stable
internal class SessionOptions(
    private val service: AcpClientService,
    private val modelStore: SessionModelStore,
    private val sessionId: () -> String,
    private val isReady: () -> Boolean,
    private val isHeadless: () -> Boolean,
    private val isDisposed: () -> Boolean,
    private val setStatus: (String) -> Unit,
    private val settleStatus: () -> Unit,
    private val reportError: (String, Exception) -> Unit,
    private val dispatchUi: (() -> Unit) -> Unit,
    initialEffortId: String? = null,
    private val onEffortSelected: (String) -> Unit = {},
    private val setConfigOption: (String, String) -> List<SessionConfigOption> = { id, value ->
        service.setSessionConfigOption(sessionId(), id, value)
    },
    private val log: Logger = Logger.getInstance(SessionOptions::class.java),
) {
    var models by mutableStateOf(emptyList<ModelChoice>())
        private set

    var modes by mutableStateOf(emptyList<ModeChoice>())
        private set

    var selectedModel by mutableStateOf<ModelChoice?>(null)
        private set

    var selectedMode by mutableStateOf<ModeChoice?>(null)
        private set

    var efforts by mutableStateOf(emptyList<EffortChoice>())
        private set

    var selectedEffort by mutableStateOf<EffortChoice?>(null)
        private set

    var defaultEffortId by mutableStateOf<String?>(null)
        private set

    private var effortConfigId: String? = null
    private val effortSelectionGeneration = AtomicLong()

    @Volatile
    private var rememberedEffortId = initialEffortId

    @Volatile
    private var rawModels: List<ModelChoice> = emptyList()

    @Volatile
    private var backendModels: List<ModelChoice> = emptyList()

    @Volatile
    private var modelConfigId: String? = null

    private var listening = false

    private val globalModelListener: (String?) -> Unit = {
        applyGlobalModelPreference()
    }

    // Re-filters models when the blacklist changes; falls back to the
    // default model if the current selection was just blacklisted. Runs even
    // mid-prompt: the list rebuild is local Compose state and the fallback's
    // config write is an adapter-local update, so the running turn keeps its
    // model while the dropdown switches.
    private val blacklistListener: () -> Unit = {
        rebuildRawModels()
        val current = selectedModel
        if (current != null && models.none { it.id == current.id }) {
            selectFallbackModel()
        }
    }

    fun start() {
        if (listening) return
        listening = true
        modelStore.addGlobalModelListener(globalModelListener)
        modelStore.addBlacklistListener(blacklistListener)
    }

    fun dispose() {
        if (!listening) return
        listening = false
        modelStore.removeGlobalModelListener(globalModelListener)
        modelStore.removeBlacklistListener(blacklistListener)
    }

    fun selectModel(id: String) {
        val model = models.firstOrNull { it.id == id } ?: return
        if (model.id == selectedModel?.id) return
        val previousModel = selectedModel
        val previousGlobalModelId = modelStore.getGlobalModelId()
        val previousGlobalConfigured = modelStore.isGlobalModelConfigured()
        selectedModel = model
        modelStore.setSelectedModelId(sessionId(), model.id)
        modelStore.setGlobalModelId(model.id)
        modelStore.markManuallySelected(sessionId())
        setStatus(MyMessageBundle.message("session.model.switching", model.name))
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val configId = modelConfigId ?: return@executeOnPooledThread
                writeModelAndApplyDefault(configId, model.id)
            } catch (e: Exception) {
                selectedModel = previousModel
                modelStore.setGlobalModelId(previousGlobalModelId, previousGlobalConfigured)
                modelStore.setSelectedModelId(sessionId(), previousModel?.id)
                modelStore.unmarkManuallySelected(sessionId())
                reportError("session.model.error", e)
            } finally {
                settleStatus()
            }
        }
    }

    fun selectMode(id: String) {
        val mode = modes.firstOrNull { it.id == id } ?: return
        if (mode.id == selectedMode?.id) return
        val previousMode = selectedMode
        selectedMode = mode
        setStatus(MyMessageBundle.message("session.mode.switching", mode.name))
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                service.setSessionMode(sessionId(), mode.id)
            } catch (e: Exception) {
                selectedMode = previousMode
                reportError("session.mode.error", e)
            } finally {
                settleStatus()
            }
        }
    }

    fun selectEffort(id: String) {
        val option = efforts.firstOrNull { it.id == id } ?: return
        if (option.id == selectedEffort?.id) {
            if (option.id != rememberedEffortId) {
                rememberedEffortId = option.id
                onEffortSelected(option.id)
            }
            return
        }
        val configId = effortConfigId ?: return
        val previous = selectedEffort
        val previousRemembered = rememberedEffortId
        val generation = effortSelectionGeneration.incrementAndGet()
        selectedEffort = option
        rememberedEffortId = option.id
        setStatus(MyMessageBundle.message("session.effort.switching", option.name))
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val options = setConfigOption(configId, option.id)
                dispatchUi {
                    if (!isDisposed() && effortSelectionGeneration.get() == generation) {
                        updateEfforts(options.filterIsInstance<SessionConfigOption.Select>())
                        onEffortSelected(option.id)
                    }
                }
            } catch (e: Exception) {
                if (effortSelectionGeneration.get() == generation) {
                    selectedEffort = previous
                    rememberedEffortId = previousRemembered
                }
                reportError("session.effort.error", e)
            } finally {
                settleStatus()
            }
        }
    }

    fun mirrorModeSelection(mode: String?) {
        if (mode == null || selectedMode?.id == mode) return
        selectMode(mode)
    }

    fun applyCurrentMode(modeId: String?) {
        selectedMode = modes.firstOrNull { it.id == modeId }
    }

    fun updateConfigOptions(options: List<SessionConfigOption>?, isNewSession: Boolean = false) {
        val selects = options.orEmpty().filterIsInstance<SessionConfigOption.Select>()
        updateModels(selects)
        updateEfforts(selects)
        if (snapshotModelMatchesSelection(selects)) applyDefaultEffort(selects, isNewSession)
        updateModes(selects)
    }

    fun restoreRememberedEffort() {
        val target = rememberedEffortTarget(efforts.map { it.id }, rememberedEffortId) ?: return
        val configId = effortConfigId ?: return
        // A remembered value is an explicit user choice, so it also suppresses
        // the in-flight cloud-default write scheduled by the initial load.
        val generation = effortSelectionGeneration.incrementAndGet()
        if (selectedEffort?.id == target) return
        runCatching { setConfigOption(configId, target) }
            .onSuccess { options ->
                dispatchUi {
                    if (!isDisposed() && effortSelectionGeneration.get() == generation) {
                        updateEfforts(options.filterIsInstance<SessionConfigOption.Select>())
                    }
                }
            }
            .onFailure { log.warn("restoreRememberedEffort: failed to apply $target", it) }
    }

    fun applyGlobalModelPreference() {
        if (isHeadless() || !isReady() || models.isEmpty()) return
        if (modelStore.wasManuallySelected(sessionId())) return
        val stored = modelStore.getGlobalModelId() ?: return
        val model = resolveStoredModel(stored) ?: return
        if (model.id == selectedModel?.id) return
        selectedModel = model
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val configId = modelConfigId ?: return@executeOnPooledThread
                writeModelAndApplyDefault(configId, model.id)
            } catch (e: Exception) {
                log.warn("Failed to set session config option", e)
            }
        }
    }

    // Re-fetches the model list on SESSION_REFRESH_TOPIC so model/API-key
    // changes in the settings page are reflected in the dropdown. Uses
    // set_config_option, not session/load — load replays the conversation
    // into the chat panel, duplicating already-rendered messages.
    // Runs even mid-prompt: set_config_option is an adapter-local state
    // update (independent of the in-flight ACP prompt stream), and the
    // Compose state update via dispatchUi is serialized with streaming
    // message updates on the EDT — the user sees the new model immediately
    // while the current turn keeps running on the model it started with.
    fun refreshModels() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                refreshCatalogAndModels()
            } catch (e: Exception) {
                log.warn("refreshModels failed for ${sessionId()}", e)
            }
        }
    }

    fun applyCatalogRefresh() {
        val catalog = runCatching { service.modelCatalog() }.getOrElse { emptyList() }
        val providers = runCatching { service.availableProviders() }.getOrElse { emptyList() }
        val disconnectedIds = providers.filter { !it.hasAuth }.map { it.id }.toSet()
        val safeCatalog = if (catalog.isNotEmpty() && disconnectedIds.isNotEmpty()) {
            catalog.filter { it.providerId !in disconnectedIds }
        } else {
            catalog
        }
        val previousCatalog = modelStore.getCachedCatalog()
        if (safeCatalog.isNotEmpty() || previousCatalog.isEmpty()) {
            modelStore.cacheCatalog(safeCatalog)
        }
        if (safeCatalog.isEmpty()) return
        val previousProviders = previousCatalog.map { it.providerId.lowercase() }.toSet()
        // The renewal event can precede the initial ACP response. Compare the
        // session's own options, since another session may have updated the shared cache.
        val builtinIds = safeCatalog.filter { it.providerId == "deveco" }.map { it.modelId }.toSet()
        val loadedIds = backendModels.filter { it.providerId == "deveco" }.map { it.modelId }.toSet()
        if (builtinIds == loadedIds &&
            previousProviders == safeCatalog.map { it.providerId.lowercase() }.toSet()
        ) {
            return
        }
        // Runs even mid-prompt, same as refreshModels: set_config_option is an
        // adapter-local update and the dropdown change is EDT-serialized, so
        // the running turn keeps its model while the dropdown catches up.
        val refreshed = refreshConfigOptions() ?: return
        dispatchUi {
            updateConfigOptions(refreshed)
            val current = selectedModel
            if (current != null && models.none { it.id == current.id }) selectFallbackModel()
        }
    }

    private fun refreshCatalogAndModels() {
        val catalog = runCatching { service.modelCatalog() }.getOrElse { emptyList() }
        val providers = runCatching { service.availableProviders() }.getOrElse { emptyList() }
        val disconnectedIds = providers.filter { !it.hasAuth }.map { it.id }.toSet()
        val filteredCatalog = if (catalog.isNotEmpty() && disconnectedIds.isNotEmpty()) {
            catalog.filter { it.providerId !in disconnectedIds }
        } else {
            catalog
        }
        if (filteredCatalog.isNotEmpty()) modelStore.cacheCatalog(filteredCatalog)
        val configOptions = refreshConfigOptions()
        if (configOptions != null) {
            dispatchUi { updateConfigOptions(configOptions) }
            log.info(
                "refreshCatalogAndModels: sessionId=${sessionId()} catalogSize=${catalog.size} " +
                    "filteredSize=${filteredCatalog.size} configOptions=${configOptions.size}",
            )
        } else {
            log.warn(
                "refreshCatalogAndModels: sessionId=${sessionId()} set_config_option refresh returned null",
            )
        }
    }

    internal fun refreshConfigOptions(): List<SessionConfigOption>? {
        val configId = modelConfigId ?: return null
        val builtins = modelStore.getCachedCatalog()
            .filter { it.providerId == "deveco" }
            .map { "deveco/${it.modelId}" }
        val current = catalogRefreshModel(selectedModel?.id, builtins)
            ?: models.firstOrNull(::isDefaultModelChoice)?.id
            ?: return null
        // Both attempts only fetch a snapshot. Resolve the selected model before applying effort.
        runCatching { setConfigOption(configId, current) }
            .onSuccess { return it }
        val fallback = models.firstOrNull(::isDefaultModelChoice)?.id ?: return null
        if (fallback == current) return null
        return runCatching { setConfigOption(configId, fallback) }.getOrNull()
    }

    private fun rebuildRawModels() {
        val cachedCatalog = modelStore.getCachedCatalog()
        val connectedProviderIds = cachedCatalog.map { it.providerId.lowercase() }.toSet()
        val manualProviderIds = modelStore.getProviderTypes()
            .filter { it.type == "manual" }
            .map { it.providerId.lowercase() }
            .toSet()
        val blacklistedIds = modelStore.getBlacklist()
            .map { "${it.providerId}/${it.modelId}" }
            .toSet()
        rawModels = filterSessionModels(
            backendModels = backendModels,
            connectedProviderIds = connectedProviderIds,
            manualProviderIds = manualProviderIds,
            blacklistedModelIds = blacklistedIds,
        )
        models = rawModels
        log.debug(
            "rebuildRawModels: backendModels=${backendModels.size} " +
                "cachedCatalogProviders=$connectedProviderIds manualProviders=$manualProviderIds " +
                "blacklisted=${blacklistedIds.size} models=${models.size} modelIds=${models.map { it.id }}",
        )
    }

    private fun selectFallbackModel() {
        val builtinModelIds = modelStore.getCachedCatalog()
            .filter { it.providerId.equals("deveco", ignoreCase = true) }
            .map { "${it.providerId}/${it.modelId}" }
            .toSet()
        val fallback = models.firstOrNull { it.id in builtinModelIds }
            ?: models.firstOrNull()
        if (fallback == null) {
            selectedModel = null
            return
        }
        selectedModel = fallback
        if (!modelStore.catalogEverFed()) return
        modelStore.setGlobalModelId(fallback.id)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val configId = modelConfigId ?: return@executeOnPooledThread
                writeModelAndApplyDefault(configId, fallback.id)
            } catch (e: Exception) {
                log.warn("selectFallbackModel: setSessionConfigOption failed, clearing globalModelId", e)
                modelStore.setGlobalModelId(null)
            }
        }
    }

    private fun resolveStoredModel(stored: String?): ModelChoice? {
        val result = ModelPreferenceResolver.resolve(stored, models, modelStore.catalogModelIds())
        result.upgradeTo?.let { modelStore.upgradeGlobalModelIdSilently(it) }
        return result.choice
    }

    private fun updateModels(selects: List<SessionConfigOption.Select>) {
        val (option, choices) = findSelectOption(selects, "model") {
            val value = it.value.value
            val slashIdx = value.indexOf('/')
            val providerId = if (slashIdx >= 0) value.substring(0, slashIdx) else ""
            val modelId = if (slashIdx >= 0) value.substring(slashIdx + 1) else value
            ModelChoice(value, it.name, providerId, modelId, modelStore.detailsFor(providerId, modelId))
        } ?: run {
            log.debug(
                "updateModels: model Select not found in configOptions, selects=${selects.map { it.id.value }}",
            )
            return
        }
        modelConfigId = option.id.value
        backendModels = choices
        log.debug(
            "updateModels: sessionId=${sessionId()} backendModels=${choices.size} ids=${choices.map { it.id }}",
        )
        rebuildRawModels()
        val plan = planModelSelection(
            models = models,
            backendModelId = option.currentValue.value,
            rememberedModelId = modelStore.selectedModelId(sessionId()),
            manuallySelected = modelStore.wasManuallySelected(sessionId()),
            globalModelId = modelStore.getGlobalModelId(),
            globalConfigured = modelStore.isGlobalModelConfigured(),
            catalogModelIds = modelStore.catalogModelIds(),
            catalogEverFed = modelStore.catalogEverFed(),
            currentSelectedModelId = selectedModel?.id,
        )
        plan.defaultGlobalModelId?.let { modelStore.setGlobalModelId(it) }
        plan.storedPreferenceUpgradeTo?.let(modelStore::upgradeGlobalModelIdSilently)
        if (plan.clearGlobalPreference) modelStore.setGlobalModelId(null)
        val chosen = plan.selectedModelId?.let { id -> models.firstOrNull { it.id == id } } ?: return
        selectedModel = chosen
        if (plan.correctedInvalidPick) {
            modelStore.setSelectedModelId(sessionId(), chosen.id)
        }
        plan.backendWrite?.let { write ->
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    // Re-read the flag here: it can change while this write waits in the pool.
                    if (modelStore.wasManuallySelected(sessionId()) && !plan.correctedInvalidPick &&
                        !write.manualReassert
                    ) {
                        return@executeOnPooledThread
                    }
                    modelConfigId?.let { writeModelAndApplyDefault(it, write.modelId) }
                } catch (e: Exception) {
                    log.warn("updateModels: setSessionConfigOption failed", e)
                    if (!write.manualReassert) modelStore.setGlobalModelId(null)
                }
            }
        }
    }

    private fun updateModes(selects: List<SessionConfigOption.Select>) {
        val (option, choices) = findSelectOption(selects, "mode") { ModeChoice(it.value.value, it.name) } ?: return
        modes = choices
        selectedMode = choices.firstOrNull { it.id == option.currentValue.value }
    }

    private fun updateEfforts(selects: List<SessionConfigOption.Select>) {
        val (option, choices) = findSelectOption(selects, "effort") {
            EffortChoice(it.value.value, effortDisplayName(it.value.value, it.name))
        } ?: run {
            effortConfigId = null
            efforts = emptyList()
            selectedEffort = null
            defaultEffortId = null
            return
        }
        effortConfigId = option.id.value
        efforts = choices
        selectedEffort = choices.firstOrNull { it.id == option.currentValue.value }
        defaultEffortId = forwardedDefaultEffort(option._meta)?.takeIf { id -> choices.any { it.id == id } }
    }

    private fun snapshotModelMatchesSelection(selects: List<SessionConfigOption.Select>): Boolean {
        val selected = selectedModel ?: return false
        if (models.none { it.id == selected.id }) return false
        val model = selects.firstOrNull {
            it.category?.value.equals("model", true) || it.id.value.equals("model", true)
        } ?: return false
        return model.currentValue.value == selected.id
    }

    private fun writeModelAndApplyDefault(configId: String, modelId: String): List<SessionConfigOption> {
        val options = setConfigOption(configId, modelId)
        dispatchUi {
            if (!isDisposed()) {
                val selects = options.filterIsInstance<SessionConfigOption.Select>()
                updateEfforts(selects)
                applyDefaultEffort(selects)
            }
        }
        return options
    }

    private fun applyDefaultEffort(selects: List<SessionConfigOption.Select>, isNewSession: Boolean = false) {
        val (option, choices) = findSelectOption(selects, "effort") { it.value.value } ?: return
        val target = effortToApply(
            choices,
            option.currentValue.value,
            forwardedDefaultEffort(option._meta),
            rememberedEffortId,
            isNewSession,
        ) ?: return
        val generation = effortSelectionGeneration.get()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (effortSelectionGeneration.get() != generation) return@executeOnPooledThread
            runCatching { setConfigOption(option.id.value, target) }
                .onSuccess { options ->
                    dispatchUi {
                        if (!isDisposed() && effortSelectionGeneration.get() == generation) {
                            updateEfforts(options.filterIsInstance<SessionConfigOption.Select>())
                        }
                    }
                }
                .onFailure { log.warn("applyDefaultEffort: failed to apply $target", it) }
        }
    }

    private fun <T> findSelectOption(
        selects: List<SessionConfigOption.Select>,
        key: String,
        map: (SessionConfigSelectOption) -> T,
    ): Pair<SessionConfigOption.Select, List<T>>? {
        val option = selects.firstOrNull {
            it.category?.value.equals(key, true) || it.id.value.equals(key, true)
        } ?: return null
        return option to option.selectChoices().map(map)
    }

    private fun SessionConfigOption.Select.selectChoices(): List<SessionConfigSelectOption> =
        when (val values = options) {
            is SessionConfigSelectOptions.Flat -> values.options
            is SessionConfigSelectOptions.Grouped -> values.groups.flatMap { it.options }
        }
}

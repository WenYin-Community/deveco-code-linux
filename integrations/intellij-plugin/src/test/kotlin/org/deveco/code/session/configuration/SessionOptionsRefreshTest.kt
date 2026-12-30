package org.deveco.code.session.configuration

import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionConfigSelectOption
import com.agentclientprotocol.model.SessionConfigSelectOptions
import com.agentclientprotocol.model.SessionConfigValueId
import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.session.SessionModelStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class SessionOptionsRefreshTest : LightPlatformTestCase() {
    private val previous = "other/previous"
    private val fallback = "deveco/glm-5.3"
    private val preferred = "other/preferred"

    fun testFallbackAppliesEffortOnlyOnceAfterSelection() {
        checkRefresh(fallback, "high")
    }

    fun testReassertedModelUsesItsOwnEffortInsteadOfFallbackEffort() {
        checkRefresh(preferred, "max")
    }

    private fun checkRefresh(selected: String, effort: String) {
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        val store = SessionModelStore(getProject())
        val ui = LinkedBlockingQueue<() -> Unit>()
        val writes = LinkedBlockingQueue<Pair<String, String>>()
        val options = SessionOptions(
            service = AcpClientService(getProject()),
            modelStore = store,
            sessionId = { "refresh-test" },
            isReady = { true },
            isHeadless = { false },
            isDisposed = { false },
            setStatus = {},
            settleStatus = {},
            reportError = { _, error -> throw error },
            dispatchUi = { ui.add(it) },
            setConfigOption = { key, value ->
                writes.add(key to value)
                check(value != previous) { "Model is no longer available" }
                if (key == "model") snapshot(value) else snapshot(selected, value)
            },
        )
        val original = store.getGlobalModelId()
        val configured = store.isGlobalModelConfigured()
        try {
            store.setGlobalModelId(previous)
            options.updateConfigOptions(listOf(modelOption(previous)))
            store.setGlobalModelId(selected)

            val refreshed = requireNotNull(options.refreshConfigOptions())
            assertEquals(listOf("model" to previous, "model" to fallback), writes.toList())
            assertTrue("Fallback must not schedule effort before model selection", ui.isEmpty())

            options.updateConfigOptions(refreshed)
            assertEquals(selected, options.selectedModel?.id)
            if (selected != fallback) nextUi(ui)
            nextUi(ui)
            val expected = buildList {
                add("model" to previous)
                add("model" to fallback)
                if (selected != fallback) add("model" to selected)
                add("effort" to effort)
            }
            assertEquals(expected, writes.toList())
            assertEquals(effort, options.selectedEffort?.id)
        } finally {
            store.setGlobalModelId(original, configured)
        }
    }

    private fun nextUi(ui: LinkedBlockingQueue<() -> Unit>) {
        requireNotNull(ui.poll(5, TimeUnit.SECONDS)) { "Missing ACP response" }.invoke()
    }

    private fun snapshot(model: String, effort: String = "low") = listOf(
        modelOption(model),
        SessionConfigOption.Select(
            id = SessionConfigId("effort"),
            name = "Effort",
            currentValue = SessionConfigValueId(effort),
            options = SessionConfigSelectOptions.Flat(
                listOf("low", "high", "max").map {
                    SessionConfigSelectOption(value = SessionConfigValueId(it), name = it)
                },
            ),
            _meta = buildJsonObject { put("defaultEffort", if (model == fallback) "high" else "max") },
        ),
    )

    private fun modelOption(model: String) = SessionConfigOption.Select(
        id = SessionConfigId("model"),
        name = "Model",
        currentValue = SessionConfigValueId(model),
        options = SessionConfigSelectOptions.Flat(
            listOf(previous, fallback, preferred).map {
                SessionConfigSelectOption(
                    value = SessionConfigValueId(it),
                    name = if (it == fallback) "DevEco Code/GLM-5.3" else it,
                )
            },
        ),
    )
}

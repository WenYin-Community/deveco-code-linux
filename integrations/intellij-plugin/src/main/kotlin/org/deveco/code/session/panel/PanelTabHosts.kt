package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer

/** Editor-owned browser widgets belong to their tab, not to the active composition. */
internal class PanelTabHosts : Disposable {
    private val browsers = LinkedHashMap<String, BrowserHost>()
    private var disposed = false

    fun browser(tabId: String): BrowserHost = browsers.getOrPut(tabId) {
        BrowserHost().also { Disposer.register(this, it) }
    }

    fun browserUrl(tabId: String): String? = browsers[tabId]?.browser?.currentUrl?.takeIf { it.isNotBlank() }

    /** Activation and collapse never enter here; only close/type change destroys a browser. */
    fun retain(tabs: List<PanelTab>) {
        val browserIds = tabs.filter { it.type == PanelTabType.BROWSER }.mapTo(mutableSetOf()) { it.id }
        browsers.keys.filterNot { it in browserIds }.forEach { browsers.remove(it)?.let(Disposer::dispose) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        browsers.clear()
    }

    /** The CEF browser survives tab switches; only this host owns its lifecycle. */
    internal class BrowserHost : Disposable {
        var browser by mutableStateOf<JcefBrowser?>(null)
            private set
        var unavailable by mutableStateOf(false)
            private set

        fun ensureBrowser(service: JcefBrowserService?, onNewTab: (String) -> Unit): JcefBrowser {
            browser?.let {
                it.setNewTabHandler(onNewTab)
                return it
            }
            if (service == null || !service.isAvailable()) {
                unavailable = true
                throw IllegalStateException("Embedded browser is unavailable")
            }
            val created = runCatching { JcefBrowser() }.getOrNull()
            if (created == null) {
                unavailable = true
                throw IllegalStateException("Embedded browser is unavailable")
            }
            unavailable = false
            created.setNewTabHandler(onNewTab)
            browser = created
            return created
        }

        override fun dispose() {
            browser?.dispose()
            browser = null
        }
    }
}

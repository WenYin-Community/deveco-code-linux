package org.deveco.code.session.panel

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBuilder
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandler
import org.cef.handler.CefLifeSpanHandler
import org.cef.handler.CefLoadHandler
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One real CEF browser behind one panel tab. It owns no window and no process:
 * CEF lives in the IDE's own JBR, and the OSR component paints itself.
 */
internal class JcefBrowser : Disposable {
    internal interface Listener {
        fun onAddress(url: String)
        fun onTitle(title: String)
        fun onLoading(loading: Boolean)
        fun onHistory(canBack: Boolean, canForward: Boolean)
        fun onFailed(message: String)

        /** The current page ships video this CEF build cannot decode. */
        fun onMediaFallback(unsupported: Boolean) = Unit
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var currentUrl: String = ""
        private set

    @Volatile
    private var localDocumentSource: String? = null

    /** Browser back/forward may return from a web page to the local report. */
    @Volatile
    private var allowHistoryLocalReturn = false

    /** Target URL of the active main-frame document, updated when navigation is allowed. */
    @Volatile
    private var activeMainFrameUrl: String? = null

    @Volatile
    private var currentTitle: String = ""

    @Volatile
    private var loading = false

    @Volatile
    private var canGoBack = false

    @Volatile
    private var canGoForward = false

    @Volatile
    private var disposed = false

    private var newTabHandler: ((String) -> Unit)? = null

    private var resizeHookParent: java.awt.Component? = null

    private val log = Logger.getInstance("org.deveco.code.session.panel.JcefBrowser")

    /** Guards against a reload storm when a site keeps crashing its renderer. */
    private var crashRecoveryAttempts = 0

    private var lastCrashRecoveryAt = 0L

    /**
     * True when the page ships video this CEF build cannot decode (no H.264).
     * Used to show a degrade hint instead of pretending playback works, and to
     * stop crash recovery from reloading a page that legitimately has no codec.
     */
    @Volatile
    private var mediaUnsupported = false

    /**
     * Bumped on every navigation so only the newest asynchronous probes keep
     * running. Guards against redirects and tab changes racing old callbacks.
     */
    @Volatile
    private var navigationGeneration = 0L

    val browser: JBCefBrowser = JBCefBrowserBuilder()
        .setOffScreenRendering(true)
        .setUrl("about:blank")
        .setCreateImmediately(false)
        .build()

    val component: javax.swing.JComponent get() = browser.component

    init {
        // JBCefBrowser paints its own panel with JBColor.background(), which is
        // the IDE theme colour. Keep the Swing surface white too; the host's
        // DOM colour is overridden from onLoadStart.
        browser.component.background = java.awt.Color.WHITE
        browser.component.isOpaque = true
    }

    private val displayHandler = object : CefDisplayHandler {
        override fun onAddressChange(browser: CefBrowser, frame: CefFrame, url: String) {
            if (!frame.isMain) return
            if (!isHttpUrl(url) && !isAllowedLocalDocument(url)) return
            activeMainFrameUrl = url
            currentUrl = url
            runOnEdt { listeners.forEach { it.onAddress(url) } }
        }

        override fun onTitleChange(browser: CefBrowser, title: String) {
            currentTitle = title
            runOnEdt { listeners.forEach { it.onTitle(title) } }
        }

        override fun onFullscreenModeChange(browser: CefBrowser, fullscreen: Boolean) = Unit

        override fun onTooltip(browser: CefBrowser, text: String?): Boolean = false

        override fun onStatusMessage(browser: CefBrowser, value: String) = Unit

        override fun onConsoleMessage(
            browser: CefBrowser,
            level: org.cef.CefSettings.LogSeverity,
            message: String,
            source: String,
            line: Int,
        ): Boolean = false

        /** Let the platform apply the cursor; returning true would swallow it. */
        override fun onCursorChange(browser: CefBrowser, cursor: Int): Boolean = false
    }

    private val loadHandler = object : CefLoadHandler {
        override fun onLoadingStateChange(
            browser: CefBrowser,
            isLoading: Boolean,
            canGoBack: Boolean,
            canGoForward: Boolean,
        ) {
            loading = isLoading
            this@JcefBrowser.canGoBack = canGoBack
            this@JcefBrowser.canGoForward = canGoForward
            if (!isLoading) crashRecoveryAttempts = 0
            runOnEdt {
                listeners.forEach {
                    it.onLoading(isLoading)
                    it.onHistory(canGoBack, canGoForward)
                }
            }
        }

        override fun onLoadStart(
            browser: CefBrowser,
            frame: CefFrame,
            transitionType: org.cef.network.CefRequest.TransitionType,
        ) {
            // JBCefBrowser's own load handler resets the page background to the
            // IDE colour at the start of every frame load. Our handler is
            // registered last, so pinning here replaces that colour (including
            // the host's cached myCssBgColor) before the visible old document
            // can stay dark during a cross-site navigation. Do this for
            // subframes too, because the host does not check frame.isMain.
            pinPageBackground()
            if (!frame.isMain) return
            navigationGeneration++
            loading = true
            allowHistoryLocalReturn = false
            mediaUnsupported = false
            forceLightColorScheme(browser)
            runOnEdt {
                listeners.forEach {
                    it.onLoading(true)
                    it.onMediaFallback(false)
                }
            }
        }

        override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
            if (!frame.isMain) return
            loading = false
            forceLightColorScheme(browser)
            // Keep a synchronous fallback once the new document exists. The
            // main protection starts in onLoadStart; waiting until this point
            // leaves the whole navigation window exposed to the host colour.
            pinPageBackground()
            scheduleNavigationChecks(browser)
            runOnEdt { listeners.forEach { it.onLoading(false) } }
        }

        override fun onLoadError(
            browser: CefBrowser,
            frame: CefFrame,
            errorCode: CefLoadHandler.ErrorCode,
            errorText: String,
            failedUrl: String,
        ) {
            if (!frame.isMain) return
            if (errorCode == CefLoadHandler.ErrorCode.ERR_ABORTED) return
            loading = false
            runOnEdt {
                listeners.forEach {
                    it.onLoading(false)
                    it.onFailed(errorText.ifBlank { "页面加载失败" })
                }
            }
        }
    }

    private val lifeSpanHandler = object : CefLifeSpanHandler {
        /** `target=_blank` becomes a panel browser tab instead of a native window. */
        override fun onBeforePopup(
            browser: CefBrowser,
            frame: CefFrame,
            targetUrl: String,
            targetFrameName: String,
        ): Boolean {
            if (!isHttpUrl(targetUrl)) return localDocumentSource != null
            val handler = newTabHandler ?: return false
            runOnEdt { handler(targetUrl) }
            return true
        }

        override fun onAfterCreated(browser: CefBrowser) {
            forceLightColorScheme(browser)
            // The browser is still on about:blank here, so a DOM pin would throw
            // (`document.body` is null). The real pin runs from `onLoadStart`.
        }
        override fun onAfterParentChanged(browser: CefBrowser) = Unit
        override fun doClose(browser: CefBrowser): Boolean = false
        override fun onBeforeClose(browser: CefBrowser) = Unit
    }

    /**
     * A heavy site can crash CEF's renderer (for example Baijiahao's GIF CDN
     * decoder on CEF 122). CEF then keeps showing the last painted frame, which
     * looks alive but ignores every scroll and click. Reload the page once the
     * renderer is gone so the tab recovers instead of staying frozen.
     */
    /**
     * DevEco Studio and IntelliJ's bundled JCEF expose different
     * `onRenderProcessTerminated` signatures on the same platform line.
     * A dynamic proxy keeps the callback ABI-neutral, so the same plugin class
     * works in both distributions without dropping crash recovery.
     */
    private val requestHandler: org.cef.handler.CefRequestHandler =
        java.lang.reflect.Proxy.newProxyInstance(
            org.cef.handler.CefRequestHandler::class.java.classLoader,
            arrayOf(org.cef.handler.CefRequestHandler::class.java),
        ) { _, method, args ->
            when (method.name) {
                "onOpenURLFromTab",
                "getAuthCredentials",
                "onCertificateError",
                -> false

                "onBeforeBrowse" -> beforeBrowse(args)
                "getResourceRequestHandler" -> resourceHandler
                "onRenderProcessTerminated" -> {
                    val browser = args?.getOrNull(0) as? CefBrowser
                    val status = args?.getOrNull(1)
                    if (browser != null) onRendererTerminated(browser, status)
                    Unit
                }

                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Double.TYPE -> 0.0
                    java.lang.Float.TYPE -> 0f
                    java.lang.Short.TYPE -> 0.toShort()
                    java.lang.Byte.TYPE -> 0.toByte()
                    java.lang.Character.TYPE -> '\u0000'
                    else -> null
                }
            }
        } as org.cef.handler.CefRequestHandler

    private fun beforeBrowse(args: Array<Any?>?): Boolean {
        val source = localDocumentSource ?: return false
        val request = args?.firstOrNull { it is org.cef.network.CefRequest } as? org.cef.network.CefRequest
            ?: return false
        val frame = args.firstOrNull { it is CefFrame } as? CefFrame
        val url = request.url
        if (frame?.isMain == true) {
            val returnFromHistory = allowHistoryLocalReturn
            allowHistoryLocalReturn = false
            // Web navigation drops the local directory grant for this frame.
            if (!url.startsWith("file:", ignoreCase = true)) {
                activeMainFrameUrl = url
                return false
            }
            if (!isAllowedLocalBrowserFile(url, source)) return true
            if (isLocalReportDocument(activeMainFrameUrl, source) || returnFromHistory) {
                activeMainFrameUrl = url
                return false
            }
            // A web page cannot open local files by link or script; only the
            // browser's back/forward action may return to the report, which
            // restores the directory confinement.
            return true
        }
        return shouldBlockLocalBrowserResource(url, source, frameDocumentUrl(frame))
    }

    private fun frameDocumentUrl(frame: CefFrame?): String? {
        if (frame == null) return null
        val frameUrl = runCatching { frame.url }.getOrNull()
        val parentUrl = if (frame.isMain) null else frameDocumentUrl(runCatching { frame.parent }.getOrNull())
        return effectiveDocumentUrl(frame.isMain, frameUrl, activeMainFrameUrl, parentUrl)
    }

    private fun isAllowedLocalDocument(url: String): Boolean =
        localDocumentSource?.let { isAllowedLocalBrowserFile(url, it) } ?: false

    private fun onRendererTerminated(browser: CefBrowser, status: Any?) {
        val last = lastResources.joinToString(" | ")
        log.warn("JCEF renderer terminated: $status; last resources: $last")
        scheduleCrashRecovery(browser)
    }

    /**
     * Keeps the last few completed resource loads so a renderer crash can be
     * traced to the resource that triggered it.
     */
    private val lastResources = ArrayDeque<String>()

    private val resourceHandler = object : org.cef.handler.CefResourceRequestHandler {
        override fun getCookieAccessFilter(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
        ): org.cef.handler.CefCookieAccessFilter? = null

        override fun onBeforeResourceLoad(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
        ): Boolean {
            // `banti_*.js` (Baidu's anti-bot SDK) opens an audio stream and
            // crashes CEF 122's renderer while the microphone permission
            // prompt is being resolved. Blocking the script keeps the page
            // alive; the rest of the article renders normally.
            if (request.url.contains("banti-static.cdn.bcebos.com", ignoreCase = true)) return true
            if (localDocumentSource == null || isMainFrameRequest(request)) return false
            return shouldBlockLocalBrowserResource(request.url, localDocumentSource, frameDocumentUrl(frame))
        }

        override fun getResourceHandler(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
        ): org.cef.handler.CefResourceHandler? = null

        override fun onResourceRedirect(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
            response: org.cef.network.CefResponse,
            newUrl: org.cef.misc.StringRef,
        ) {
            if (shouldBlockLocalBrowserResource(newUrl.get(), localDocumentSource, frameDocumentUrl(frame))) {
                newUrl.set("about:blank")
            }
        }

        override fun onResourceResponse(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
            response: org.cef.network.CefResponse,
        ): Boolean = false

        override fun onResourceLoadComplete(
            browser: CefBrowser?,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
            response: org.cef.network.CefResponse,
            status: org.cef.network.CefURLRequest.Status,
            receivedContentLength: Long,
        ) {
            // JCEF passes null while a cross-site navigation swaps or destroys
            // the native browser. This callback is diagnostic only; ignore it.
            if (browser == null) return
            synchronized(lastResources) {
                lastResources.addLast("${status.name} ${request.url.take(160)}")
                while (lastResources.size > 12) lastResources.removeFirst()
            }
        }

        override fun onProtocolExecution(
            browser: CefBrowser,
            frame: CefFrame,
            request: org.cef.network.CefRequest,
            allowOsExecution: org.cef.misc.BoolRef,
        ) = Unit
    }

    /**
     * CEF 122's renderer crashes while a page is waiting for the microphone
     * permission prompt (Baijiahao's anti-bot SDK triggers it on every load).
     * Denying every media permission keeps the page out of that code path.
     *
     * Scope is capture devices only (`getUserMedia`): a `<video>` element playing
     * a file never consults this handler, so this does not affect playback. The
     * panel has no UI to grant a prompt anyway, so cancelling is also the correct
     * default for an embedded surface.
     */
    private val permissionHandler = object : org.cef.handler.CefPermissionHandler {
        override fun onRequestMediaAccessPermission(
            browser: CefBrowser,
            frame: CefFrame,
            requestingOrigin: String,
            requestedPermissions: Int,
            callback: org.cef.callback.CefMediaAccessCallback,
        ): Boolean {
            callback.Cancel()
            return true
        }
    }

    init {
        val client = browser.getJBCefClient()
        val cefBrowser = browser.cefBrowser
        client.addDisplayHandler(displayHandler, cefBrowser)
        client.addLoadHandler(loadHandler, cefBrowser)
        client.addLifeSpanHandler(lifeSpanHandler, cefBrowser)
        client.addRequestHandler(requestHandler, cefBrowser)
        client.addPermissionHandler(permissionHandler, cefBrowser)
    }

    /**
     * Reloads a page whose renderer died. Bounded to a few attempts per
     * navigation so a site that always crashes cannot spin forever.
     */
    private fun scheduleCrashRecovery(cefBrowser: CefBrowser) {
        // A page that needs a codec this build lacks "crashes" the media stack on
        // every attempt; reloading it repeatedly only burns CPU and hides the
        // real cause from the user.
        if (mediaUnsupported) {
            log.info("JCEF renderer crash recovery skipped: page needs an unsupported codec")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastCrashRecoveryAt > 30_000) crashRecoveryAttempts = 0
        lastCrashRecoveryAt = now
        if (crashRecoveryAttempts >= 3) {
            log.warn("JCEF renderer crash recovery gave up after $crashRecoveryAttempts attempts")
            return
        }
        crashRecoveryAttempts++
        com.intellij.openapi.application.ApplicationManager.getApplication()?.executeOnPooledThread {
            Thread.sleep(300)
            runOnEdt {
                if (disposed) return@runOnEdt
                log.info("JCEF renderer crash recovery reload #$crashRecoveryAttempts")
                runCatching { cefBrowser.reload() }
            }
        }
    }

    /**
     * Defense-in-depth only. diag24 showed that JCEF already reported
     * `prefers-color-scheme: light`; the dark page came from the host's
     * `setPageBackgroundColor()` replay, not from this media feature. Keeping
     * the emulation explicit protects against future JCEF/IDE changes without
     * injecting CSS or JavaScript into the site.
     */
    private fun forceLightColorScheme(cefBrowser: CefBrowser) {
        runCatching {
            val feature = JsonObject().apply {
                addProperty("name", "prefers-color-scheme")
                addProperty("value", "light")
            }
            val params = JsonObject().apply {
                add("features", com.google.gson.JsonArray().apply { add(feature) })
            }
            cefBrowser.devToolsClient
                .executeDevToolsMethod("Emulation.setEmulatedMedia", params.toString())
        }
    }

    private fun pinPageBackground() {
        if (disposed) return
        runCatching { browser.setPageBackgroundColor("#FFFFFF") }
            .onFailure { log.warn("JCEF pin page background failed", it) }
    }

    /**
     * One cancellable post-load loop owns both background repair and delayed
     * media probes. Generation scoping discards old/navigated-away work.
     */
    private fun scheduleNavigationChecks(cefBrowser: CefBrowser) {
        val generation = navigationGeneration
        val application = com.intellij.openapi.application.ApplicationManager.getApplication() ?: return
        application.executeOnPooledThread {
            for (tick in 0 until 40) {
                if (generation != navigationGeneration || disposed) return@executeOnPooledThread
                if (tick > 0) Thread.sleep(60)
                if (generation != navigationGeneration || disposed) return@executeOnPooledThread
                runOnEdt { if (generation == navigationGeneration) repinIfIdeDark(generation) }
                // Catch players inserted after DOMContentLoaded/load. The third
                // probe fixes landing pages that build their player asynchronously.
                if (tick == 0 || tick == 16 || tick == 39) {
                    probeMediaSupport(cefBrowser, generation)
                }
            }
        }
    }

    private fun repinIfIdeDark(generation: Long) {
        if (disposed) return
        runCatching {
            val params = JsonObject().apply {
                addProperty(
                    "expression",
                    "(function(){var b=document.body;return b?b.style.backgroundColor:''})()",
                )
                addProperty("returnByValue", true)
            }
            browser.cefBrowser.devToolsClient
                .executeDevToolsMethod("Runtime.evaluate", params.toString())
                .whenComplete { response, error ->
                    if (error != null || response == null) return@whenComplete
                    if (generation != navigationGeneration || disposed) return@whenComplete
                    val value = runtimeValue(response) ?: return@whenComplete
                    if (isIdeBackgroundValue(value)) {
                        runOnEdt {
                            if (generation == navigationGeneration) pinPageBackground()
                        }
                    }
                }
        }
    }

    /**
     * CEF/JCEF builds ship without proprietary codecs, so H.264 (`avc1`) cannot
     * be decoded even though the container is recognised. Detect that up front
     * and tell the UI to offer the system browser instead of leaving a player
     * that silently never starts.
     */
    private fun probeMediaSupport(cefBrowser: CefBrowser, generation: Long) {
        runCatching {
            val expression = """
                (function () {
                  var probe = document.createElement('video');
                  var mp4 = probe.canPlayType('video/mp4; codecs="avc1.42E01E, mp4a.40.2"');
                  var webm = probe.canPlayType('video/webm; codecs="vp9, opus"');
                  var players = document.querySelectorAll('video').length;
                  var mp4Sources = document.querySelectorAll(
                    'video[src*=".mp4"], video source[src*=".mp4"], video[type*="mp4"], video source[type*="mp4"]'
                  ).length;
                  return JSON.stringify({ mp4: mp4, webm: webm, players: players, mp4Sources: mp4Sources });
                })()
            """.trimIndent()
            val params = JsonObject().apply {
                addProperty("expression", expression)
                addProperty("returnByValue", true)
            }
            cefBrowser.devToolsClient
                .executeDevToolsMethod("Runtime.evaluate", params.toString())
                .whenComplete { response, error ->
                    if (error != null || response == null) return@whenComplete
                    if (generation != navigationGeneration || disposed) return@whenComplete
                    val payload = runtimeValue(response) ?: return@whenComplete
                    val unsupported = mediaProbeNeedsFallback(payload)
                    if (unsupported == mediaUnsupported) return@whenComplete
                    mediaUnsupported = unsupported
                    runOnEdt {
                        if (generation == navigationGeneration) {
                            listeners.forEach { it.onMediaFallback(unsupported) }
                        }
                    }
                }
        }.onFailure { log.warn("JCEF media probe failed", it) }
    }

    fun setNewTabHandler(handler: (String) -> Unit) {
        newTabHandler = handler
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        val snapshotUrl = currentUrl
        val snapshotTitle = currentTitle
        val snapshotLoading = loading
        val snapshotBack = canGoBack
        val snapshotForward = canGoForward
        val snapshotMediaUnsupported = mediaUnsupported
        runOnEdt {
            if (!listeners.contains(listener)) return@runOnEdt
            if (snapshotUrl.isNotBlank()) listener.onAddress(snapshotUrl)
            if (snapshotTitle.isNotBlank()) listener.onTitle(snapshotTitle)
            listener.onLoading(snapshotLoading)
            listener.onHistory(snapshotBack, snapshotForward)
            listener.onMediaFallback(snapshotMediaUnsupported)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun load(url: String) {
        if (!isHttpUrl(url) || disposed) return
        localDocumentSource = null
        allowHistoryLocalReturn = false
        activeMainFrameUrl = null
        loadUrl(url)
    }

    /**
     * Loads a model-linked local HTML report after validating that the file is
     * beside the selected source path. The same source path constrains later
     * file navigations so the report cannot browse arbitrary local files.
     */
    fun loadLocalFile(url: String, sourcePath: String): Boolean {
        if (disposed || !isAllowedLocalBrowserFile(url, sourcePath)) return false
        localDocumentSource = sourcePath
        allowHistoryLocalReturn = false
        activeMainFrameUrl = url
        currentUrl = url
        loadUrl(url)
        return true
    }

    private fun loadUrl(url: String) {
        crashRecoveryAttempts = 0
        runOnEdt {
            if (!disposed) browser.loadURL(url)
        }
    }

    fun goBack() {
        runOnEdt {
            if (disposed || !browser.cefBrowser.canGoBack()) return@runOnEdt
            if (localDocumentSource != null) allowHistoryLocalReturn = true
            browser.cefBrowser.goBack()
        }
    }

    fun goForward() {
        runOnEdt {
            if (disposed || !browser.cefBrowser.canGoForward()) return@runOnEdt
            if (localDocumentSource != null) allowHistoryLocalReturn = true
            browser.cefBrowser.goForward()
        }
    }

    fun reload() {
        runOnEdt { if (!disposed) browser.cefBrowser.reload() }
    }

    fun stopLoading() {
        runOnEdt { if (!disposed) browser.cefBrowser.stopLoad() }
    }

    /** Hands keyboard focus to CEF so the page reacts to typing and shortcuts. */
    fun focus() {
        runOnEdt {
            if (!disposed) {
                component.requestFocusInWindow()
                browser.cefBrowser.setFocus(true)
            }
        }
    }

    /**
     * Pins the browser surface to the panel bounds and hands CEF the focus.
     *
     * Called from `SwingPanel(update = ...)` with the browser component itself.
     * Its parent is Compose's interop group, whose size is the real panel size.
     */
    fun mounted(component: java.awt.Component) {
        if (disposed) return
        val parent = component.parent ?: return
        installResizeHook(component, parent)
        val width = parent.width
        val height = parent.height
        if (width <= 0 || height <= 0) return
        runOnEdt {
            if (disposed) return@runOnEdt
            syncBounds(component, width, height)
            component.requestFocusInWindow()
            browser.cefBrowser.setFocus(true)
        }
    }

    /**
     * Compose's `SwingPanel` never stretches the Swing component it hosts: its
     * interop group uses a null layout, so `browser.component` keeps its
     * preferred 800x600 while the group is as large as the panel. CEF then
     * renders an 800x600 viewport in the corner of a wider panel — the page
     * overflows, and clicks in the outer area land on the empty group. Pin the
     * component to the group's real bounds whenever the group is resized.
     */
    private fun installResizeHook(component: java.awt.Component, parent: java.awt.Component) {
        if (resizeHookParent === parent) return
        resizeHookParent = parent
        parent.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(event: java.awt.event.ComponentEvent) {
                val width = parent.width
                val height = parent.height
                if (width <= 0 || height <= 0) return
                runOnEdt {
                    if (disposed) return@runOnEdt
                    syncBounds(component, width, height)
                }
            }
        })
    }

    /** Stretches the Swing host to the panel and asks CEF to re-read its view rect. */
    private fun syncBounds(component: java.awt.Component, width: Int, height: Int) {
        if (component.width != width || component.height != height || component.x != 0 || component.y != 0) {
            component.setBounds(0, 0, width, height)
        }
        // CEF's view rect comes from the OSR component's own width/height, not
        // from the SwingPanel host. MyPanel may use a null layout, so the OSR
        // child must be stretched explicitly.
        val ui = browser.cefBrowser.uiComponent
        if (ui.width != width || ui.height != height) {
            ui.setBounds(0, 0, width, height)
        }
        // CEF's `wasResized(0, 0)` means "query getViewRect again", which is the
        // same call the platform's own OSR component makes on resize.
        browser.cefBrowser.wasResized(0, 0)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        listeners.clear()
        runOnEdt {
            val component = browser.component
            component.parent?.remove(component)
            runCatching { browser.dispose() }
        }
    }

    companion object {
        fun isSupported(): Boolean = runCatching { JBCefApp.isSupported() }.getOrDefault(false)

        private fun isMainFrameRequest(request: org.cef.network.CefRequest): Boolean =
            runCatching { request.resourceType == org.cef.network.CefRequest.ResourceType.RT_MAIN_FRAME }
                .getOrDefault(false)

        fun isHttpUrl(value: String): Boolean {
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            return !uri.host.isNullOrBlank()
        }
    }
}

/** Extracts the string value returned by `Runtime.evaluate`. */
private fun runtimeValue(response: String): String? = runCatching {
    com.google.gson.JsonParser.parseString(response).asJsonObject
        .getAsJsonObject("result")
        ?.get("value")
        ?.takeIf { it.isJsonPrimitive }
        ?.asString
}.getOrNull()

/**
 * The host injects Darcula as an inline style. A site's own dark palette is
 * normally expressed through a stylesheet class, so matching only the inline
 * value avoids turning those sites white.
 */
internal fun isIdeBackgroundValue(value: String): Boolean {
    val normalized = value.trim().lowercase()
    return normalized == "#2b2d30" ||
        normalized.matches(Regex("""rgba?\(\s*43\s*,\s*45\s*,\s*48(?:\s*,\s*1(?:\.0)?)?\s*\)"""))
}

/**
 * The embedded CEF build has no H.264 decoder. A present `<video>` element is
 * enough evidence to offer the external-browser fallback; waiting for a
 * WebM capability string caused async player pages to be missed.
 */
internal fun mediaProbeNeedsFallback(payload: String): Boolean {
    val probe = runCatching { com.google.gson.JsonParser.parseString(payload).asJsonObject }.getOrNull()
        ?: return false
    val mp4 = probe.get("mp4")?.asString.orEmpty()
    val players = probe.get("players")?.asInt ?: 0
    val mp4Sources = probe.get("mp4Sources")?.asInt ?: 0
    return (players > 0 || mp4Sources > 0) && mp4.isBlank()
}

/** Application-level holder so CEF initializes once and only when a browser tab needs it. */
class JcefBrowserService : Disposable {
    fun isAvailable(): Boolean = JcefBrowser.isSupported()

    override fun dispose() = Unit
}

private fun runOnEdt(action: () -> Unit) {
    val application = ApplicationManager.getApplication()
    if (application == null || application.isDispatchThread) {
        action()
    } else {
        application.invokeLater(action)
    }
}

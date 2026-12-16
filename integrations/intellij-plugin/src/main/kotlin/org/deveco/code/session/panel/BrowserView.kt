package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.messages.ActionButton
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.nio.file.Paths

/**
 * A browser tab mounts a real JCEF browser component. The page renders through
 * CEF itself — no screenshots, no injected CSS, no IDE theme over the site.
 */
@Composable
internal fun BrowserView(
    host: PanelTabHosts.BrowserHost,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onTitle: (String) -> Unit,
    onNewTab: (String) -> Unit = {},
    historyBack: Boolean = false,
    historyForward: Boolean = false,
    onHistoryBack: () -> Unit = {},
    onHistoryForward: () -> Unit = {},
    onOpenSource: (String) -> Unit = {},
) {
    val service = browserService()
    if (!JcefBrowser.isSupported()) {
        UnsupportedPage(
            "panel.browser.unsupported",
            "panel.browser.unsupported.hint",
            actionKey = "panel.browser.open.external",
            onAction = { tabState.url?.let { BrowserUtil.browse(it) } },
        )
        return
    }
    val browser = host.ensureBrowser(service, onNewTab)
    BrowserPage(
        browser = browser,
        tabState = tabState,
        onTabState = onTabState,
        onTitle = onTitle,
        historyBack = historyBack,
        historyForward = historyForward,
        onHistoryBack = onHistoryBack,
        onHistoryForward = onHistoryForward,
        onOpenSource = onOpenSource,
    )
}

@Composable
private fun browserService(): JcefBrowserService? {
    val application = ApplicationManager.getApplication()
    return remember(application) { application?.getService(JcefBrowserService::class.java) }
}

@Composable
private fun BrowserPage(
    browser: JcefBrowser,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onTitle: (String) -> Unit,
    historyBack: Boolean,
    historyForward: Boolean,
    onHistoryBack: () -> Unit,
    onHistoryForward: () -> Unit,
    onOpenSource: (String) -> Unit,
) {
    var address by remember(browser) { mutableStateOf(tabState.url.orEmpty()) }
    var addressError by remember(browser) { mutableStateOf<String?>(null) }
    var loading by remember(browser) { mutableStateOf(false) }
    var canBack by remember(browser) { mutableStateOf(false) }
    var canForward by remember(browser) { mutableStateOf(false) }
    var failure by remember(browser) { mutableStateOf<String?>(null) }
    var mediaBlocked by remember(browser) { mutableStateOf(false) }
    val currentTabState by rememberUpdatedState(onTabState)
    val currentTitle by rememberUpdatedState(onTitle)
    val currentAddress by rememberUpdatedState(address)
    val localSource = tabState.previewPath

    DisposableEffect(browser) {
        val listener = object : JcefBrowser.Listener {
            override fun onAddress(url: String) {
                address = url
                addressError = null
                // Persist the live address for session restore. The initial-load
                // effect is keyed on the browser instance, so this cannot trigger
                // a second navigation.
                currentTabState { it.copy(url = url) }
            }

            override fun onTitle(title: String) {
                currentTitle(pageTitle(title, currentAddress))
            }

            override fun onLoading(value: Boolean) {
                loading = value
                if (value) failure = null
            }

            override fun onHistory(back: Boolean, forward: Boolean) {
                canBack = back
                canForward = forward
            }

            override fun onFailed(message: String) {
                failure = message
                loading = false
            }

            override fun onMediaFallback(unsupported: Boolean) {
                mediaBlocked = unsupported
            }
        }
        browser.addListener(listener)
        onDispose { browser.removeListener(listener) }
    }

    // Keyed on the browser only: `tabState.url` is the tab's *initial* address,
    // not a navigation command. Re-keying on it would reload the page whenever
    // the CEF-reported address changed or the tab was re-composed.
    LaunchedEffect(browser) {
        val url = tabState.url ?: return@LaunchedEffect
        if (url.isBlank() || browser.currentUrl.isNotBlank()) return@LaunchedEffect
        if (localSource != null && isLocalFileBrowserUrl(url)) {
            if (!browser.loadLocalFile(url, localSource)) {
                failure = MyMessageBundle.message("panel.browser.failed")
            }
            return@LaunchedEffect
        }
        browser.load(url)
    }

    fun submitAddress() {
        if (isLocalFileBrowserUrl(address)) return
        val url = normalizeAddress(address)
        if (url == null) {
            addressError = MyMessageBundle.message("panel.browser.invalid.url")
            return
        }
        address = url
        addressError = null
        currentTabState { it.copy(url = url) }
        failure = null
        browser.load(url)
    }

    Column(Modifier.fillMaxSize().background(panelBackground)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.65f))
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A popup/link opens a new browser tab with no page history. Back
            // falls back to the previous browser tab (and Forward returns)
            // without closing either tab.
            ToolbarAction(AllIconsKeys.General.ArrowLeft, "panel.browser.back", canBack || historyBack) {
                if (canBack) browser.goBack() else onHistoryBack()
            }
            ToolbarAction(AllIconsKeys.General.ArrowRight, "panel.browser.forward", canForward || historyForward) {
                if (canForward) browser.goForward() else onHistoryForward()
            }
            if (loading) {
                ToolbarAction(AllIconsKeys.Actions.Close, "panel.browser.stop", true) { browser.stopLoading() }
            } else {
                ToolbarAction(AllIconsKeys.Actions.Refresh, "panel.browser.reload", true) { browser.reload() }
            }
            if (localSource != null) {
                ToolbarAction(AllIconsKeys.Actions.Edit, "panel.browser.view.source", true) {
                    onOpenSource(localSource)
                }
            }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(5.dp))
                    .background(DevEcoTheme.subtleOverlay)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                if (address.isEmpty()) {
                    Text(MyMessageBundle.message("panel.browser.address.hint"), color = DevEcoTheme.muted, fontSize = 11.sp)
                }
                BasicTextField(
                    value = address,
                    onValueChange = {
                        address = it
                        addressError = null
                    },
                    singleLine = true,
                    readOnly = isLocalFileBrowserUrl(address),
                    textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 11.sp),
                    cursorBrush = SolidColor(DevEcoTheme.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitAddress() }),
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> {
                                submitAddress()
                                true
                            }
                            Key.Escape -> {
                                // Abandon the edit and fall back to the page's real address.
                                address = browser.currentUrl
                                addressError = null
                                true
                            }
                            else -> false
                        }
                    },
                )
            }
            Spacer(Modifier.width(6.dp))
            val externalAddress = externalBrowserAddress(address)
            ToolbarAction(AllIconsKeys.Ide.External_link_arrow, "panel.browser.open.external", externalAddress != null) {
                externalAddress?.let(BrowserUtil::browse)
            }
        }
        PanelDivider()
        addressError?.let { message ->
            AddressErrorBar(message)
        }
        if (mediaBlocked) {
            MediaFallbackBar(
                modifier = Modifier.fillMaxWidth(),
                onOpenExternal = { address.takeIf { it.isNotBlank() }?.let(BrowserUtil::browse) },
            )
        }
        Box(Modifier.fillMaxSize()) {
            // CEF's OSR component is heavyweight and stateful, so it stays mounted
            // even while an error is shown. Replacing it with a placeholder would
            // tear the browser down and lose the tab's history.
            SwingPanel(
                modifier = Modifier.fillMaxSize(),
                background = Color.White,
                factory = { browser.component },
                update = { component -> browser.mounted(component) },
            )
            val message = failure
            if (message != null) {
                FailureBar(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    message = MyMessageBundle.message("panel.browser.failed"),
                    hintKey = if (isLocalFileBrowserUrl(address)) {
                        "panel.browser.failed.local.hint"
                    } else {
                        "panel.browser.failed.hint"
                    },
                    onRetry = {
                        val retryUrl = address.ifBlank { tabState.url.orEmpty() }
                        failure = null
                        if (localSource != null && isLocalFileBrowserUrl(retryUrl)) {
                            if (!browser.loadLocalFile(retryUrl, localSource)) {
                                failure = MyMessageBundle.message("panel.browser.failed")
                            }
                        } else {
                            browser.load(retryUrl)
                        }
                    },
                )
            }
        }
    }
}

internal fun pageTitle(title: String, url: String): String =
    title.trim().ifBlank { runCatching { java.net.URI(url).host }.getOrNull().orEmpty() }

internal fun localFileBrowserUrl(path: String): String? = runCatching {
    Paths.get(path).toAbsolutePath().normalize().toUri().toString()
}.getOrNull()

internal fun isLocalFileBrowserUrl(value: String): Boolean {
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()
}

internal fun externalBrowserAddress(value: String): String? =
    normalizeAddress(value) ?: value.trim().takeIf(::isLocalFileBrowserUrl)

internal fun isAllowedLocalBrowserFile(value: String, sourcePath: String): Boolean {
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    if (!uri.scheme.equals("file", ignoreCase = true)) return false
    val fileUri = if (uri.query == null && uri.fragment == null) {
        uri
    } else {
        runCatching { java.net.URI(uri.scheme, uri.authority, uri.path, null, null) }.getOrNull() ?: return false
    }
    val candidate = runCatching { Paths.get(fileUri).toAbsolutePath().normalize() }.getOrNull() ?: return false
    val source = runCatching { Paths.get(sourcePath).toAbsolutePath().normalize() }.getOrNull() ?: return false
    val root = source.parent ?: return candidate == source
    val realRoot = runCatching { root.toRealPath() }.getOrDefault(root)
    val realCandidate = runCatching { candidate.toRealPath() }.getOrDefault(candidate)
    return realCandidate != realRoot && realCandidate.startsWith(realRoot)
}

internal fun isLocalReportDocument(value: String?, sourcePath: String): Boolean =
    !value.isNullOrBlank() &&
        !value.equals("about:blank", ignoreCase = true) &&
        isAllowedLocalBrowserFile(value, sourcePath)

/**
 * CEF may report the previous document URL on the main frame while a history
 * navigation commits, so the main frame uses the tracked navigation target.
 * Blank child frames inherit the nearest URL-bearing ancestor; unknown sources
 * stay untrusted.
 */
internal fun effectiveDocumentUrl(
    isMainFrame: Boolean,
    frameUrl: String?,
    activeMainFrameUrl: String?,
    parentDocumentUrl: String?,
): String? = when {
    isMainFrame -> activeMainFrameUrl ?: frameUrl
    frameUrl.isNullOrBlank() || frameUrl.equals("about:blank", ignoreCase = true) -> parentDocumentUrl
    else -> frameUrl
}

/**
 * A local report grants `file:` access only to its own directory, and only
 * while the requesting document is still confined to that directory. Once a
 * frame shows a web page it gets no local-file access at all, even inside the
 * report directory.
 */
internal fun shouldBlockLocalBrowserResource(
    value: String,
    sourcePath: String?,
    pageUrl: String?,
): Boolean {
    if (sourcePath == null || !value.startsWith("file:", ignoreCase = true)) return false
    if (!isAllowedLocalBrowserFile(value, sourcePath)) return true
    return !isLocalReportDocument(pageUrl, sourcePath)
}

/**
 * Bare hosts get https://; anything without a real host is not navigable.
 * Project-relative names such as `README` must not become browser addresses.
 */
internal fun normalizeAddress(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    val explicitScheme = text.contains("://")
    val withScheme = if (explicitScheme) text else "https://$text"
    val uri = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (!explicitScheme && !looksLikeHost(host)) return null
    // `HTTP://x` must become `http://x`; CEF rejects an upper-case scheme.
    return if (explicitScheme) scheme + withScheme.substring(uri.scheme.length) else withScheme
}

/** A bare-host address must carry a dot, be `localhost`, or be an IP literal. */
internal fun looksLikeHost(host: String): Boolean =
    host.contains('.') || host.equals("localhost", ignoreCase = true) || host.startsWith('[')

@Composable
private fun AddressErrorBar(message: String) {
    Row(
        Modifier.fillMaxWidth().background(DevEcoTheme.toolOutputBg).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, color = DevEcoTheme.danger, fontSize = 11.sp)
    }
}

@Composable
private fun ToolbarAction(icon: IconKey, tooltipKey: String, enabled: Boolean, onClick: () -> Unit) {
    PanelSwingTooltip(MyMessageBundle.message(tooltipKey)) {
        ActionButton(
            onClick = onClick,
            tint = DevEcoTheme.foreground,
            hoverTint = DevEcoTheme.linkAccent,
            enabled = enabled,
            tooltipText = null,
            contentDescription = MyMessageBundle.message(tooltipKey),
        ) { color ->
            Icon(icon, MyMessageBundle.message(tooltipKey), Modifier.size(DevEcoTheme.actionIconSize.dp), tint = color)
        }
    }
}

/**
 * CEF 122 ships without H.264, so video-heavy pages cannot play in the panel.
 * Rather than leaving a dead player, point the user at the system browser.
 */
@Composable
private fun MediaFallbackBar(modifier: Modifier, onOpenExternal: () -> Unit) {
    Row(
        modifier.background(DevEcoTheme.toolOutputBg).padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            MyMessageBundle.message("panel.browser.video.unsupported"),
            color = DevEcoTheme.muted,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f),
        )
        PanelTextButton(MyMessageBundle.message("panel.browser.open.external"), onClick = onOpenExternal)
    }
}

/** A thin bar over the live page; the browser itself keeps running underneath. */
@Composable
private fun FailureBar(modifier: Modifier, message: String, hintKey: String, onRetry: () -> Unit) {
    Row(
        modifier.background(DevEcoTheme.toolOutputBg).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, color = DevEcoTheme.danger, fontSize = 11.sp)
        Spacer(Modifier.width(8.dp))
        Text(
            MyMessageBundle.message(hintKey),
            color = DevEcoTheme.muted,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f),
        )
        PanelTextButton(MyMessageBundle.message("panel.browser.retry"), onClick = onRetry)
    }
}

@Composable
internal fun UnsupportedPage(headlineKey: String, hintKey: String, actionKey: String?, onAction: (() -> Unit)?) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(MyMessageBundle.message(headlineKey), color = DevEcoTheme.foreground, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        Text(MyMessageBundle.message(hintKey), color = DevEcoTheme.muted, fontSize = 12.sp)
        if (actionKey != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            PanelTextButton(MyMessageBundle.message(actionKey), onClick = onAction)
        }
    }
}

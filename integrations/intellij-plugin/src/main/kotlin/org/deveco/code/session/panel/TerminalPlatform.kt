package org.deveco.code.session.panel

import com.intellij.openapi.Disposable
import java.awt.Component

/** Platform-neutral boundary loaded only when the optional Terminal plugin is available. */
interface TerminalPlatform {
    fun start(tabId: String, onTerminated: () -> Unit = {}): TerminalSession
}

interface TerminalSession : Disposable {
    val component: Component

    fun focus()

    fun syncViewport()

    fun captureOutput(maxChars: Int, maxLines: Int): CapturedTerminalOutput
}

data class CapturedTerminalOutput(val text: String, val truncated: Boolean)

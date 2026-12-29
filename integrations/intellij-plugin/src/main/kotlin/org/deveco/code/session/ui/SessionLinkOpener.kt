package org.deveco.code.session.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import org.deveco.code.session.model.SessionLinkTarget
import org.deveco.code.session.model.parseSessionLink
import java.awt.Desktop
import java.net.URI

/**
 * System-level fallback for Markdown links when no chat editor can host the
 * built-in browser (side chats, future embedded hosts). Protocol parsing stays
 * in [parseSessionLink]; this object only dispatches already-safe targets.
 */
internal object SessionLinkOpener {
    fun openExternally(raw: String) {
        when (val target = parseSessionLink(raw)) {
            is SessionLinkTarget.Http -> browse(target.url)
            is SessionLinkTarget.Mail -> mail(target.url)
            is SessionLinkTarget.File, is SessionLinkTarget.IdeAction, null -> Unit
        }
    }

    fun browse(url: String) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            BrowserUtil.browse(url)
        } else {
            application.invokeLater { BrowserUtil.browse(url) }
        }
    }

    fun mail(url: String) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val opened = runCatching {
                val desktop = Desktop.getDesktop()
                desktop.isSupported(Desktop.Action.MAIL) && runCatching {
                    desktop.mail(URI(url))
                }.isSuccess
            }.getOrDefault(false)
            if (!opened) browse(url)
        }
    }
}

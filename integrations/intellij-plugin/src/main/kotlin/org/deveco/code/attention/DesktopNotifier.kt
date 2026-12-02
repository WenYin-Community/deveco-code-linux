package org.deveco.code.attention

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Path

private val log = logger<DesktopNotifierService>()

/** Desktop (OS) notification backend; no in-IDE notification record is kept. */
internal interface DesktopNotifier {
    fun notify(
        title: String,
        text: String,
        target: AttentionTarget?,
        event: AttentionEvent,
        choices: List<AttentionChoice> = emptyList(),
    ): Boolean

    /** Closes the toast for [key] when the request was resolved elsewhere. */
    fun close(key: String) = Unit
}

/**
 * Application-level owner of the OS notification backend.
 *
 * Windows uses an in-process WinRT shim (AUMID + toast); there is no shell
 * fallback, so an unavailable shim drops the toast and logs the failure. macOS
 * uses an in-process legacy NSUserNotificationCenter shim (the platform's own
 * system notifications use the same center) — a missing shim or a failed
 * delivery is logged and skipped instead of re-posting through osascript, which
 * would bypass the user's notification settings.
 * The legacy AWT tray balloon is deliberately not used: on Windows 11 it is
 * transient and does not stay in the notification center.
 */
class DesktopNotifierService internal constructor(private val delegate: DesktopNotifier, initialize: Boolean) :
    Disposable {

    constructor() : this(defaultDesktopNotifier(), true)

    /** Adapts the service to the notifier seam used by the attention service. */
    internal fun asNotifier(): DesktopNotifier = object : DesktopNotifier {
        override fun notify(
            title: String,
            text: String,
            target: AttentionTarget?,
            event: AttentionEvent,
            choices: List<AttentionChoice>,
        ): Boolean = this@DesktopNotifierService.notify(title, text, target, event, choices)

        override fun close(key: String) = this@DesktopNotifierService.close(key)
    }

    init {
        if (initialize) {
            log.info(
                "attention desktop notifier init windows=${SystemInfo.isWindows} " +
                    "mac=${SystemInfo.isMac} delegate=${delegate.javaClass.simpleName}",
            )
            // The in-process shim replaces the loopback activation endpoint; drop
            // the protocol handler and scripts older versions left behind.
            if (SystemInfo.isWindows) {
                ApplicationManager.getApplication().executeOnPooledThread {
                    val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                    if (localAppData != null) {
                        runCatching { LegacyAttentionCleanup.run(Path.of(localAppData)) }
                            .onFailure { log.warn("legacy attention cleanup failed", it) }
                    }
                    // Register the identity before the first toast; the shim is
                    // the only Windows delivery path.
                    WindowsToastIdentity.ensure()
                    // Resolve the shim off the EDT: the first notification must not
                    // pay DLL extraction + JNA loading on the UI thread.
                    (delegate as? ShimToastNotifier)?.prepare()
                }
            }
        }
    }

    @Volatile
    private var disposed = false

    internal fun notify(
        title: String,
        text: String,
        target: AttentionTarget? = null,
        event: AttentionEvent = AttentionEvent.DONE,
        choices: List<AttentionChoice> = emptyList(),
    ): Boolean {
        log.info(
            "attention desktop notify titleChars=${title.length} session=${target?.sessionId} " +
                "project=${shortPath(target?.projectPath)} request=${target?.requestId} disposed=$disposed",
        )
        if (disposed) return false
        return delegate.notify(title, text, target, event, choices)
    }

    internal fun close(key: String) {
        delegate.close(key)
    }

    override fun dispose() {
        disposed = true
        (delegate as? AutoCloseable)?.let { notifier -> runCatching { notifier.close() } }
    }

    companion object {
        fun getInstance(): DesktopNotifierService =
            ApplicationManager.getApplication().getService(DesktopNotifierService::class.java)
    }
}

private fun defaultDesktopNotifier(): DesktopNotifier = when {
    SystemInfo.isWindows -> ShimToastNotifier({ ShimToast.open() })
    SystemInfo.isMac -> MacToastNotifier()
    else -> NoopDesktopNotifier
}

private object NoopDesktopNotifier : DesktopNotifier {
    override fun notify(
        title: String,
        text: String,
        target: AttentionTarget?,
        event: AttentionEvent,
        choices: List<AttentionChoice>,
    ): Boolean = false
}

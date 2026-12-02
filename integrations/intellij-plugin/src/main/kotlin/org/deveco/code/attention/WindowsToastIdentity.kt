package org.deveco.code.attention

import com.intellij.openapi.diagnostic.logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

private val log = logger<WindowsToastIdentity>()

/**
 * Process-wide AUMID identity for toasts coming from this unpackaged app.
 *
 * Windows requires a registered AppUserModelId before a desktop app may raise a
 * toast: either a Start Menu shortcut carrying it, or (Windows 10 1709+) the
 * `HKCU\Software\Classes\AppUserModelId\<id>` key with `DisplayName`/`IconUri`.
 * The key is also what gives the notification centre its name and icon.
 *
 * Registration is independent of the delivery backend: the in-process shim
 * (`notify_shim.dll`) calls `CreateToastNotifier` with this AUMID, so this
 * lives here instead of inside the notifier.
 * Without it a fresh install shows toasts under the raw AUMID or not at all.
 */
internal object WindowsToastIdentity {

    private const val ICON_FILE = "deveco-code.ico"
    private const val ICON_RESOURCE = "/icons/deveco-code-notification.ico"
    private const val REG_EXE = "reg"
    private const val REG_TIMEOUT_SECONDS = 5L

    private val shared = State()

    /** Idempotent; a failed registration is retried on the next call. */
    fun ensure(): Boolean = ensure(shared, DefaultOps)

    internal fun ensure(state: State, ops: Ops): Boolean {
        if (state.prepared) return true
        synchronized(state) {
            if (state.prepared) return true
            val registered = runCatching { register(ops) }
                .onFailure { log.warn("windows toast identity registration failed; will retry", it) }
                .getOrDefault(false)
            if (registered) {
                state.prepared = true
                log.info("windows toast identity ready aumid=$NOTIFIER_AUMID")
            }
            return registered
        }
    }

    /**
     * One registration pass. The key must exist before the first toast is shown;
     * the icon lives at a stable per-user path because a path inside the IDE
     * installation disappears on upgrade.
     */
    internal fun register(ops: Ops): Boolean {
        val localAppData = ops.localAppData() ?: return false
        val dir = localAppData.resolve("deveco")
        Files.createDirectories(dir)
        val icon = dir.resolve(ICON_FILE)
        ops.copyIcon(icon)
        ops.exec(
            listOf(
                REG_EXE, "add", key(), "/v", "DisplayName", "/t", "REG_SZ", "/d", NOTIFIER_DISPLAY_NAME, "/f",
            ),
        )
        ops.exec(
            listOf(
                REG_EXE, "add", key(), "/v", "IconUri", "/t", "REG_SZ", "/d", icon.toString(), "/f",
            ),
        )
        // A shortcut from older builds would compete with the registry identity.
        ops.deleteLegacyShortcut()
        return true
    }

    private fun key(): String = "HKCU\\Software\\Classes\\AppUserModelId\\$NOTIFIER_AUMID"

    /** Per-process registration state; injectable so a test can restart it. */
    internal class State {
        @Volatile
        var prepared: Boolean = false
    }

    /** Side effects, injected so registration can be tested without Windows. */
    internal interface Ops {
        fun localAppData(): Path?

        fun copyIcon(target: Path)

        fun exec(args: List<String>)

        fun deleteLegacyShortcut()
    }

    private object DefaultOps : Ops {
        override fun localAppData(): Path? = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let(Path::of)

        override fun copyIcon(target: Path) {
            val stream = WindowsToastIdentity::class.java.getResourceAsStream(ICON_RESOURCE) ?: return
            stream.use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
        }

        override fun exec(args: List<String>) {
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            if (!process.waitFor(REG_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("${args.first()} timed out")
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                throw IOException("${args.first()} exited ${process.exitValue()}: $output")
            }
        }

        override fun deleteLegacyShortcut() {
            val appData = System.getenv("APPDATA") ?: return
            val shortcut = Path.of(
                appData,
                "Microsoft",
                "Windows",
                "Start Menu",
                "Programs",
                "$NOTIFIER_DISPLAY_NAME.lnk",
            )
            runCatching { Files.deleteIfExists(shortcut) }
        }
    }
}

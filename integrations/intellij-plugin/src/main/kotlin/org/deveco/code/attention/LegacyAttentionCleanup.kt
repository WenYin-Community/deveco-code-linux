package org.deveco.code.attention

import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val log = logger<LegacyAttentionCleanup>()

/**
 * Removes the protocol-activation leftovers older plugin versions wrote:
 * the `deveco-attention` registry handler and legacy PowerShell artifacts under
 * `%LOCALAPPDATA%\deveco`. Best effort — a locked-down machine may reject both.
 */
internal object LegacyAttentionCleanup {
    private const val REGISTRY_KEY = "HKCU\\Software\\Classes\\deveco-attention"
    private const val SCRIPT = "attention-open.ps1"
    private const val REGISTRY_FILE = "attention-protocol.reg"

    fun run(localAppData: Path, exec: (List<String>) -> Unit = ::deleteKey) {
        val deveco = localAppData.resolve("deveco")
        val removedScript = runCatching { Files.deleteIfExists(deveco.resolve(SCRIPT)) }.getOrDefault(false)
        val removedFile = runCatching { Files.deleteIfExists(deveco.resolve(REGISTRY_FILE)) }.getOrDefault(false)
        val deleted = runCatching { exec(listOf("reg", "delete", REGISTRY_KEY, "/f")) }.isSuccess
        log.info(
            "legacy attention cleanup script=$removedScript registryFile=$removedFile key=$deleted",
        )
    }

    private fun deleteKey(args: List<String>) {
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
    }
}

package org.deveco.code.attention

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private const val PLUGIN_ID = "org.deveco.code.deveco-code-jetbrains-plugin"

private val log = logger<NativeLibraries>()

/**
 * Locates a notification shim shipped beside the plugin jars.
 *
 * Distribution layout (plugin zip and runIde sandbox):
 *
 * ```
 * <plugin>/lib/<plugin>.jar          # also embeds native/<platform>/<shim> as fallback
 * <plugin>/native/darwin/libnotify_shim.dylib
 * <plugin>/native/win32-x64/notify_shim.dll
 * ```
 *
 * The loose file wins; the copy embedded in the plugin jar is extracted to a
 * content-addressed cache when a package lost the loose tree or the plugin runs
 * from an exploded classpath.
 *
 * The plugin descriptor is authoritative; the code source is only a fallback
 * because IntelliJ's plugin class loader may report the plugin directory or no
 * code source at all instead of `lib/<plugin>.jar`. Exploded classpaths (unit
 * tests, Gradle `classes` output) are not a plugin directory.
 */
internal fun pluginNativeLibrary(library: String, platform: String): Path? =
    (pluginDirectoryFromDescriptor() ?: pluginDirectoryFromCodeSource(codeSourceLocation()))
        ?.let { pluginDir -> nativeLibraryInPlugin(pluginDir, library, platform) }

/** Plugin root reported by the IDE; null outside a running IDE. */
internal fun pluginDirectoryFromDescriptor(): Path? = runCatching {
    PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))?.pluginPath
}.getOrNull()

internal fun codeSourceLocation(): URL? = NativeLibraries::class.java.protectionDomain?.codeSource?.location

/** The plugin root for a class-path location (a jar under lib/ or the plugin dir). */
internal fun pluginDirectoryFromCodeSource(location: URL?): Path? = runCatching {
    val codeSource = location?.let { Path.of(it.toURI()) } ?: return null
    when {
        // A class loaded from lib/<plugin>.jar.
        Files.isRegularFile(codeSource) -> codeSource.parent?.parent

        // Some plugin class loaders report the plugin root or its lib/ directory.
        Files.isDirectory(codeSource) ->
            when {
                codeSource.fileName?.toString() == "lib" -> codeSource.parent
                Files.isDirectory(codeSource.resolve("lib")) -> codeSource
                else -> null
            }

        else -> null
    }
}.getOrNull()

internal fun nativeLibraryInPlugin(pluginDir: Path, library: String, platform: String): Path? =
    pluginDir.resolve("native").resolve(platform).resolve(library).takeIf { Files.isRegularFile(it) }

/** Where a resolved shim came from; also decides whether a jar retry is allowed. */
internal enum class NativeLibrarySource(val label: String) {
    PLUGIN_LOOSE("plugin-loose"),
    PLUGIN_JAR("plugin-jar"),
}

/** A resolved shim plus its origin, used for diagnostics and fallback policy. */
internal data class ResolvedNativeLibrary(val path: Path, val source: NativeLibrarySource)

/**
 * Loose file beside the jars first; the copy embedded in the plugin jar is the
 * fallback for packages that lost the loose tree or run from an exploded
 * classpath.
 */
internal fun resolveNativeLibrary(resource: String, library: String, platform: String): ResolvedNativeLibrary? =
    pluginNativeLibrary(library, platform)?.let { ResolvedNativeLibrary(it, NativeLibrarySource.PLUGIN_LOOSE) }
        ?: bundledNativeLibrary(resource, library, platform)
            ?.let { ResolvedNativeLibrary(it, NativeLibrarySource.PLUGIN_JAR) }

/**
 * Extracts a shim embedded in the plugin jar into a content-addressed cache.
 *
 * The key is the SHA-256 of the bytes, never the plugin version: every local
 * build shares `1.0.0-SNAPSHOT`, and a DLL loaded by another process cannot be
 * replaced on Windows. A rebuilt shim therefore gets a fresh directory instead
 * of fighting the loaded file, while the same build reuses its own copy.
 *
 * The cache lives under `<IDE system>/deveco-code/native`, outside every
 * CLI-owned directory (`deveco-code/v1/{data,cache,config,state}`), so
 * `deveco uninstall` cannot delete a loaded DLL. It is not pruned
 * automatically; removing an old hash directory only forces a re-extract.
 */
internal fun bundledNativeLibrary(
    resource: String,
    library: String,
    platform: String,
    cacheRoot: Path? = null,
): Path? = runCatching {
    val root = cacheRoot ?: nativeCacheRoot()
    val bytes = NativeLibraries::class.java.getResourceAsStream(resource)?.use { it.readBytes() } ?: return null
    val key = sha256(bytes)
    val dir = root.resolve(platform).resolve(key)
    val target = dir.resolve(library)
    val existing = runCatching { Files.readAllBytes(target) }.getOrNull()
    if (existing != null && existing.contentEquals(bytes)) return target

    Files.createDirectories(dir)
    val temp = Files.createTempFile(dir, library, ".tmp")
    try {
        Files.write(temp, bytes)
        val moved = runCatching { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE) }
        if (moved.isFailure) {
            // Another IDE instance may have won the race; reuse it only when
            // it holds exactly the bytes we are about to load.
            val winner = runCatching { Files.readAllBytes(target) }.getOrNull()
            if (winner == null || !winner.contentEquals(bytes)) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    } finally {
        runCatching { Files.deleteIfExists(temp) }
    }
    target.takeIf { Files.isRegularFile(it) }
}.onFailure {
    log.warn("native shim extraction failed resource=$resource platform=$platform", it)
}.getOrNull()

internal fun nativeCacheRoot(): Path = Path.of(PathManager.getSystemPath(), "deveco-code", "native")

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal object NativeLibraries

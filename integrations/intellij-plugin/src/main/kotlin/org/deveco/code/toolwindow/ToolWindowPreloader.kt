package org.deveco.code.toolwindow

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.PathUtil
import org.jetbrains.annotations.TestOnly
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipFile

/** Predefines UI classes without running their static initializers or creating UI. */
object ToolWindowPreloader {
    private val log = Logger.getInstance(ToolWindowPreloader::class.java)

    // Flipped by ToolWindowPreloadLifecycle.beforePluginUnload so a dynamically unloaded
    // plugin does not keep its old classloader alive for the rest of the run. The flag is
    // checked between enumeration units and before every definition: Class.forName itself
    // is not interruptible, so a plain check bounds the retention to the jar enumeration
    // or definition currently in flight; interrupting the thread would only inject
    // nondeterministic IO exceptions without shortening it further.
    @Volatile
    private var stopping = false

    // Resolved by name so an absent entry degrades to "keep loading lazily" instead of a
    // compile-time dependency. On the 261 line these locate the platform module jars that
    // hold Jewel, Compose and Skiko; on 243 those ship inside this plugin and are already
    // covered by the plugin-loader enumeration. One seed per jar the chat editor's first
    // composition loads from. foundation-desktop is reached through CoreTextFieldKt:
    // layout.Box is a composable function, so no class of that name exists to seed with,
    // and its CoreTextField/KeyboardActions defineClass cost is what the freeze reports
    // captured.
    // The two jewel bridge names seed one jar across platform lines: 243 ships Jewel 0.27,
    // where JewelComposePanel is a class, while 261 renamed the wrapper composable and
    // has no such class — whichever name the running line cannot resolve is skipped.
    internal val platformSeedClasses = listOf(
        "org.jetbrains.jewel.bridge.JewelComposePanel",
        "org.jetbrains.jewel.bridge.JewelComposePanelWrapperKt",
        "androidx.compose.foundation.text.CoreTextFieldKt",
        "androidx.compose.runtime.Composable",
        "androidx.compose.ui.Modifier",
        "org.jetbrains.skiko.SkiaLayer",
        "org.jetbrains.jewel.ui.theme.JewelThemeKt",
        "org.jetbrains.jewel.foundation.theme.JewelThemeKt",
    )

    private val platformUiPackages = listOf(
        "org.jetbrains.jewel.",
        "androidx.compose.",
        "org.jetbrains.skiko.",
        "org.jetbrains.skia.",
    )

    private val completion by lazy {
        CompletableFuture<Unit>().also { future ->
            Thread(
                {
                    runCatching(::preload)
                        .onSuccess { future.complete(Unit) }
                        .onFailure { failure ->
                            log.warn("DevEco Code UI class preload failed", failure)
                            future.completeExceptionally(failure)
                        }
                },
                "DevEco Code class preload",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    @Volatile
    private var fontCacheCompletion: CompletableFuture<Unit>? = null

    @Synchronized
    private fun fontCacheWarmup(): CompletableFuture<Unit> =
        fontCacheCompletion ?: CompletableFuture<Unit>().also { future ->
            Thread(
                {
                    runCatching { initializeComposeFontCache(ToolWindowPreloader::class.java.classLoader) }
                        .onSuccess { future.complete(Unit) }
                        .onFailure { failure ->
                            log.warn("Compose JBR font cache warmup failed", failure)
                            future.completeExceptionally(failure)
                        }
                },
                "DevEco Code font cache warmup",
            ).apply {
                isDaemon = true
                start()
            }
        }.also { fontCacheCompletion = it }

    // Startup hooks and first-use callers share completion, not just a "started" flag.
    fun schedule(): CompletableFuture<Unit> {
        fontCacheWarmup()
        return completion
    }

    /**
     * Completes once the Compose JBR font cache is initialized off the EDT.
     * First compositions — the tool window, the session file editor's panels —
     * gate on this (plus [schedule]) so the font parsing never lands on the EDT.
     */
    internal fun scheduleFontCacheWarmup(): CompletableFuture<Unit> = fontCacheWarmup()

    /**
     * Whether the warmup has been started at least once. Guards the wiring
     * assertion that schedule() triggers the warmup on its own.
     */
    @TestOnly
    internal fun fontCacheWarmupStarted(): Boolean = fontCacheCompletion != null

    @TestOnly
    internal fun resetFontCacheWarmupForTest() {
        fontCacheCompletion = null
    }

    fun stop() {
        stopping = true
    }

    @TestOnly
    internal fun resetForTest() {
        stopping = false
    }

    private fun preload() {
        if (stopping) return
        val startedAt = System.currentTimeMillis()
        val loader = ToolWindowPreloader::class.java.classLoader
        val names = (pluginClassNames() + platformClassNames(loader)).distinct()
        val defined = predefineClasses(names, loader)
        log.info(
            "Defined $defined of ${names.size} DevEco Code UI classes off the EDT in ${System.currentTimeMillis() - startedAt} ms",
        )
    }

    // Compose converts AWT fonts through JetBrainsRuntimeFontFamilies, whose class
    // initializer parses every font bundled in the JBR with Skia — seconds of work that
    // would otherwise block the EDT at the first session panel composition. The warmup
    // runs on its own thread started by schedule(), in parallel with the class
    // enumeration, so it never waits for the (potentially slow) predefine walk. The
    // class exists on both platform lines (243's compose desktop jar carries it too),
    // so the debug-level miss branch below only fires if a future Compose line removes
    // or renames the class.
    internal fun initializeComposeFontCache(loader: ClassLoader) {
        // Clinit cannot be interrupted once started, so the stopping check only
        // bounds the classloader retention to the moment this call begins; the
        // font parse itself (seconds) holds the plugin loader until it returns,
        // the same trade-off predefineClasses documents for in-flight definitions.
        if (stopping) return
        try {
            Class.forName("androidx.compose.ui.text.platform.JetBrainsRuntimeFontFamilies", true, loader)
        } catch (missing: ClassNotFoundException) {
            log.debug("Compose JBR font cache class is unavailable", missing)
        } catch (linkage: LinkageError) {
            log.warn("Compose JBR font cache cannot be initialized", linkage)
        }
    }

    internal fun predefineClasses(names: Iterable<String>, loader: ClassLoader): Int = names.asSequence()
        .takeWhile { !stopping }
        .count { name ->
            try {
                Class.forName(name, false, loader)
                true
            } catch (missing: ClassNotFoundException) {
                log.debug("UI preload class is unavailable: $name", missing)
                false
            } catch (linkage: LinkageError) {
                log.debug("UI preload class cannot be linked: $name", linkage)
                false
            }
        }

    private fun pluginClassNames(): List<String> {
        // Locate every jar this plugin ships with through our own class's location: the
        // distributed layout is <plugin>/lib/*.jar and the sandbox layout is <plugin>/lib
        // next to a classes/ directory. This stays independent of the loader's internals.
        // takeWhile lets a dynamic unload truncate the walk and the per-jar enumeration
        // instead of holding the old classloader until every jar has been read.
        val ourLocation = File(PathUtil.getJarPathForClass(ToolWindowPreloader::class.java))
        val pluginRoot = ourLocation.parentFile ?: return emptyList()
        val jars = pluginRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".jar") }
        val classes = if (ourLocation.isDirectory) sequenceOf(ourLocation) else emptySequence()
        return (jars + classes)
            .takeWhile { !stopping }
            .flatMap { classNames(it).asSequence() }
            .toList()
    }

    internal fun platformClassNames(loader: ClassLoader): List<String> = platformSeedClasses
        .asSequence()
        .takeWhile { !stopping }
        .mapNotNull { seed ->
            try {
                PathUtil.getJarPathForClass(Class.forName(seed, false, loader))
            } catch (missing: ClassNotFoundException) {
                // The bridge pair and other platform-specific seeds may be absent by design.
                log.debug("UI preload seed is unavailable: $seed", missing)
                null
            } catch (linkage: LinkageError) {
                log.warn("UI preload seed cannot be linked: $seed", linkage)
                null
            }
        }
        .distinct()
        .takeWhile { !stopping }
        .flatMap { classNames(File(it)) }
        .filter { name -> platformUiPackages.any { name.startsWith(it) } }
        .distinct()
        .toList()

    internal fun classNames(file: File): List<String> = runCatching {
        when {
            file.isDirectory -> file.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".class") }
                .map { file.toPath().relativize(it.toPath()).toString().replace('\\', '/') }
                .toList()

            file.isFile -> ZipFile(file).use { zip -> zip.entries().toList().map { it.name } }

            else -> emptyList()
        }
    }
        .onFailure { log.warn("Unable to enumerate UI preload classes in $file", it) }
        .getOrDefault(emptyList())
        .filter { it.endsWith(".class") && it != "module-info.class" && !it.startsWith("META-INF/") }
        .map { it.removeSuffix(".class").replace('/', '.') }
}

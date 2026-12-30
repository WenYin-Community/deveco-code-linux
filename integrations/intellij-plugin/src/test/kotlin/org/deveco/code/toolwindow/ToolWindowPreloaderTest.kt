package org.deveco.code.toolwindow

import com.intellij.util.PathUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ToolWindowPreloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `jar class entries become names and other entries are skipped`() {
        val jar = File(temp.newFolder(), "plugin.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("org/deveco/code/Sample.class"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("module-info.class"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/versions/9/org/deveco/code/Sample.class"))
            zip.closeEntry()
        }
        assertEquals(listOf("org.deveco.code.Sample"), ToolWindowPreloader.classNames(jar))
    }

    @Test
    fun `directory class files become names with platform separators normalized`() {
        val classes = File(temp.newFolder(), "classes")
        val pkg = File(classes, "org/deveco/code").apply { mkdirs() }
        File(pkg, "Sample.class").writeBytes(ByteArray(0))
        assertEquals(listOf("org.deveco.code.Sample"), ToolWindowPreloader.classNames(classes))
    }

    @Test
    fun `platform jars cover click text Jewel and the chat editor`() {
        val names = ToolWindowPreloader.platformClassNames(javaClass.classLoader)
        assertTrue(names.contains("androidx.compose.foundation.ClickableKt"))
        assertTrue(names.contains("androidx.compose.foundation.text.BasicTextKt"))
        assertTrue(names.contains("androidx.compose.foundation.text.CoreTextFieldKt"))
        assertTrue(names.contains("androidx.compose.ui.text.AnnotatedString"))
        assertTrue(names.contains("org.jetbrains.jewel.ui.component.TextKt"))
        assertTrue(names.any { it.startsWith("org.jetbrains.jewel.bridge.") })
    }

    @Test
    fun `predefinition does not execute static initializers`() {
        assertEquals(
            1,
            ToolWindowPreloader.predefineClasses(listOf(InitializationTrap::class.java.name), javaClass.classLoader),
        )
    }

    @Test
    fun `font cache initialization loads the compose class through the given loader`() {
        // The 243 line's Compose desktop jar also carries this class, so the load
        // request must be observable on every platform line — no silent skip.
        // The initialize flag itself is not observable from the loader side —
        // Class.forName always calls loadClass with resolve=false — so this
        // asserts the load request the helper must issue; that request is the
        // wiring under test, and the initializer's font parsing is verified by
        // bytecode (the <clinit> calls cacheJetBrainsRuntimeEmbeddedFonts).
        val fontCache = Class.forName(
            "androidx.compose.ui.text.platform.JetBrainsRuntimeFontFamilies",
            false,
            javaClass.classLoader,
        )
        val requested = mutableListOf<String>()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                requested.add(name)
                return super.loadClass(name, resolve)
            }
        }
        ToolWindowPreloader.initializeComposeFontCache(loader)
        assertTrue(requested.contains(fontCache.name))
    }

    @Test
    fun `font cache warmup future completes`() {
        val warmup = ToolWindowPreloader.scheduleFontCacheWarmup()
        warmup.get(30, TimeUnit.SECONDS)
        assertTrue(warmup.isDone)
    }

    @Test
    fun `schedule triggers the font cache warmup`() {
        // The warmup is wired into schedule(), not only into the explicit
        // scheduledFontCacheWarmup call sites; dropping that wiring would leave
        // tool-window-first compositions (which wait on schedule()) without the
        // font cache. reset keeps this assertion order-independent.
        ToolWindowPreloader.resetFontCacheWarmupForTest()
        assertFalse(ToolWindowPreloader.fontCacheWarmupStarted())
        ToolWindowPreloader.schedule()
        assertTrue(ToolWindowPreloader.fontCacheWarmupStarted())
    }

    @Test
    fun `startup and tool window callers share a completed preload`() {
        val first = ToolWindowPreloader.schedule()
        val second = ToolWindowPreloader.schedule()
        assertSame(first, second)
        first.get(30, TimeUnit.SECONDS)
        assertTrue(second.isDone)
    }

    class InitializationTrap {
        companion object {
            init {
                error("Predefinition must not initialize this class")
            }
        }
    }

    @Test
    fun `every platform seed names a loadable class whose location enumerates`() {
        // The jewel bridge pair is one jar across platform lines: 243 ships Jewel 0.27,
        // where JewelComposePanel is a class, while 261 ships the renamed
        // JewelComposePanelWrapperKt wrapper and has no such class — exactly one of the
        // pair must resolve on either line, the other is skipped harmlessly at runtime.
        // The strict per-seed contract is a property of 261, where the seeds locate the
        // IDE's platform jars: 243 ships Jewel/Compose/Skiko inside the plugin (already
        // covered by the plugin-jar enumeration) and several seed jars do not exist on
        // that line at all, so a dead name there is by design. A 261 seed that points at
        // a composable function instead of a class (the original dead-seed regression)
        // never loads, and the jar it was meant to enumerate is silently dropped.
        val crossPlatformSeeds = setOf(
            "org.jetbrains.jewel.bridge.JewelComposePanel",
            "org.jetbrains.jewel.bridge.JewelComposePanelWrapperKt",
        )
        // 261-only class per the build's 243 source-set exclusion; probes the platform line.
        val on261 = runCatching {
            Class.forName("org.deveco.code.platform.PlatformComposePanel261Kt", false, javaClass.classLoader)
        }.isSuccess
        var bridgeSeedsResolved = 0
        for (seed in ToolWindowPreloader.platformSeedClasses) {
            val seedClass = runCatching { Class.forName(seed, false, javaClass.classLoader) }.getOrNull()
            if (seed in crossPlatformSeeds) {
                if (seedClass != null) bridgeSeedsResolved++
                continue
            }
            if (!on261) continue
            assertNotNull("platform seed must name a loadable class: $seed", seedClass)
            val location = PathUtil.getJarPathForClass(seedClass!!)
            assertNotNull("platform seed must map to a jar or classes dir: $seed", location)
            assertFalse(
                "platform seed location must enumerate class entries: $seed",
                ToolWindowPreloader.classNames(File(location)).isEmpty(),
            )
        }
        assertEquals("exactly one jewel bridge seed may resolve per platform line", 1, bridgeSeedsResolved)
    }
}

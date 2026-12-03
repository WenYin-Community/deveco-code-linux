package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class NativeLibrariesTest {
    @Test
    fun `derives the plugin directory from a jar code source`() {
        val pluginDir = Files.createTempDirectory("plugin-loose")
        try {
            val jar = pluginDir.resolve("lib").resolve("plugin.jar")
            Files.createDirectories(jar.parent)
            Files.write(jar, byteArrayOf(1))

            assertEquals(pluginDir, pluginDirectoryFromCodeSource(jar.toUri().toURL()))
        } finally {
            deleteRecursively(pluginDir)
        }
    }

    @Test
    fun `accepts the plugin root as a code source`() {
        val pluginDir = Files.createTempDirectory("plugin-root")
        try {
            Files.createDirectories(pluginDir.resolve("lib"))
            Files.write(pluginDir.resolve("lib").resolve("plugin.jar"), byteArrayOf(1))

            assertEquals(pluginDir, pluginDirectoryFromCodeSource(pluginDir.toUri().toURL()))
        } finally {
            deleteRecursively(pluginDir)
        }
    }

    @Test
    fun `accepts the lib directory as a code source`() {
        val pluginDir = Files.createTempDirectory("plugin-lib")
        try {
            val lib = pluginDir.resolve("lib")
            Files.createDirectories(lib)

            assertEquals(pluginDir, pluginDirectoryFromCodeSource(lib.toUri().toURL()))
        } finally {
            deleteRecursively(pluginDir)
        }
    }

    @Test
    fun `treats an exploded classes directory as not packaged`() {
        val classesDir = Files.createTempDirectory("plugin-classes")
        try {
            assertNull(pluginDirectoryFromCodeSource(classesDir.toUri().toURL()))
        } finally {
            deleteRecursively(classesDir)
        }
    }

    @Test
    fun `finds the platform library beside lib`() {
        val pluginDir = Files.createTempDirectory("plugin-native")
        try {
            val library = pluginDir.resolve("native").resolve("darwin").resolve("libnotify_shim.dylib")
            Files.createDirectories(library.parent)
            Files.write(library, byteArrayOf(1))

            assertEquals(library, nativeLibraryInPlugin(pluginDir, "libnotify_shim.dylib", "darwin"))
            assertNull(nativeLibraryInPlugin(pluginDir, "libnotify_shim.dylib", "win32-x64"))
        } finally {
            deleteRecursively(pluginDir)
        }
    }

    @Test
    fun `extracts the bundled shim once into a content-addressed cache`() {
        val cache = Files.createTempDirectory("native-cache")
        try {
            val resource = "/native/win32-x64/notify_shim.dll"
            val expected = NativeLibraries::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            assertNotNull(expected)

            val first = bundledNativeLibrary(resource, "notify_shim.dll", "win32-x64", cache)
            assertNotNull(first)
            assertTrue(Files.readAllBytes(first!!).contentEquals(expected!!))

            // The same bytes must reuse the same directory; a rebuilt shim would
            // hash to another directory instead of replacing the loaded file.
            val second = bundledNativeLibrary(resource, "notify_shim.dll", "win32-x64", cache)
            assertEquals(first, second)
        } finally {
            deleteRecursively(cache)
        }
    }

    @Test
    fun `repairs a corrupted cached shim instead of loading it`() {
        val cache = Files.createTempDirectory("native-cache")
        try {
            val resource = "/native/win32-x64/notify_shim.dll"
            val expected = NativeLibraries::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            assertNotNull(expected)

            val cached = bundledNativeLibrary(resource, "notify_shim.dll", "win32-x64", cache)
            assertNotNull(cached)
            Files.write(cached!!, byteArrayOf(1, 2, 3))

            val repaired = bundledNativeLibrary(resource, "notify_shim.dll", "win32-x64", cache)
            assertEquals(cached, repaired)
            assertTrue(Files.readAllBytes(cached).contentEquals(expected!!))
        } finally {
            deleteRecursively(cache)
        }
    }

    private fun deleteRecursively(root: Path) {
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}

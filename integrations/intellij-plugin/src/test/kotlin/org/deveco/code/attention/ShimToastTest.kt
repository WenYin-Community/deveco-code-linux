package org.deveco.code.attention

import com.intellij.openapi.util.SystemInfo
import com.sun.jna.Pointer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ShimToastTest {

    private class FakeLibrary : ShimToast.ShimLibrary {
        val closed = mutableListOf<Long>()
        val events = mutableListOf<String>()
        var setting = 0
        var apiVersion = 2
        var versionMissing = false
        var showCalls = 0
        var showDelayMs = 0L

        override fun DevNotifyInit(aumidUtf8: Pointer): Int = 0

        override fun DevNotifyShow(
            xmlUtf8: Pointer,
            tagUtf8: Pointer,
            callback: ShimToast.NotifyCallback,
            user: Pointer?,
        ): Long {
            showCalls += 1
            events += "show"
            if (showDelayMs > 0) Thread.sleep(showDelayMs)
            return 42L
        }

        override fun DevNotifyClose(handle: Long): Int {
            closed += handle
            events += "close:$handle"
            return 0
        }

        override fun DevNotifySetting(): Int = setting

        override fun DevNotifyApiVersion(): Int =
            if (versionMissing) throw UnsatisfiedLinkError("DevNotifyApiVersion") else apiVersion

        override fun DevNotifyLastError(): Pointer? = null
    }

    @Test
    fun `reports unavailable outside windows x64`() {
        assertFalse(ShimToast.available(isWindows = false, is64Bit = true))
        assertFalse(ShimToast.available(isWindows = true, is64Bit = false))
        assertTrue(ShimToast.available(isWindows = true, is64Bit = true))
    }

    @Test
    fun `appends the jna boot path without dropping an existing one`() {
        assertEquals("C:\\a", ShimToast.mergeJnaBootPath(null, Path.of("C:\\a")))
        assertEquals("C:\\a;C:\\b", ShimToast.mergeJnaBootPath("C:\\a", Path.of("C:\\b")))
    }

    @Test
    fun `api support requires the version the host was built against`() {
        assertTrue(ShimToast.apiSupported(FakeLibrary().apply { apiVersion = 2 }))
        assertFalse(ShimToast.apiSupported(FakeLibrary().apply { apiVersion = 1 }))
        assertFalse(ShimToast.apiSupported(FakeLibrary().apply { versionMissing = true }))
    }

    @Test
    fun `rejects a stalled show instead of reporting it as enqueued`() {
        val library = FakeLibrary().apply { showDelayMs = 300 }
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor, stallMs = 50)
        var failures = 0

        toast.show("<toast/>", "t", "k1", {}, {})
        // Let the first show occupy the shim thread.
        Thread.sleep(100)
        val accepted = toast.show("<toast/>", "t", "k2", {}, { failures += 1 })
        executor.shutdown()

        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        // The second attempt must not queue behind a stalled call: show() returns
        // false so the notifier reports the delivery, and no async callback fires.
        assertFalse(accepted)
        assertEquals(0, failures)
        assertEquals(1, library.showCalls)
    }

    @Test
    fun `rejects a show after WinRT init failed`() {
        val library = FakeLibrary()
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor)
        toast.initFailed = true
        var failures = 0

        val accepted = toast.show("<toast/>", "t", "k1", {}, { failures += 1 })
        executor.shutdown()

        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        assertFalse(accepted)
        // A synchronous rejection must not also fire the async failure callback.
        assertEquals(0, failures)
        assertEquals(0, library.showCalls)
    }

    @Test
    fun `skips a show while notifications are disabled and recovers when re-enabled`() {
        val library = FakeLibrary().apply { setting = 2 }
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor)

        toast.show("<toast/>", "t", "k1", {}, {})
        // Drain the queued show before flipping the setting.
        executor.submit(Runnable {}).get(2, TimeUnit.SECONDS)
        assertEquals(0, library.showCalls)

        // Re-enabling must recover on the next delivery, without a restart.
        library.setting = 0
        toast.show("<toast/>", "t", "k2", {}, {})
        executor.submit(Runnable {}).get(2, TimeUnit.SECONDS)
        executor.shutdown()

        assertEquals(1, library.showCalls)
    }

    @Test
    fun `closes the previous handle for the same key`() {
        val library = FakeLibrary()
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor)

        toast.show("<toast/>", "tag", "key", {}, {})
        toast.show("<toast/>", "tag", "key", {}, {})
        toast.close("key")
        executor.shutdown()

        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        assertEquals(listOf(42L, 42L), library.closed)
    }

    @Test
    fun `closes the previous toast before showing its replacement`() {
        val library = FakeLibrary()
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor)

        toast.show("<toast/>", "tag", "key", {}, {})
        toast.show("<toast/>", "tag", "key", {}, {})
        executor.shutdown()

        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        // close() removes the tag from the Action Center; closing after the new
        // show would delete the replacement instead of the stale entry.
        assertEquals(listOf("show", "close:42", "show"), library.events)
    }

    @Test
    fun `caps the live toast ledger and closes the oldest entry`() {
        val library = FakeLibrary()
        val executor = Executors.newSingleThreadExecutor()
        val toast = ShimToast(library, executor)

        repeat(MAX_LIVE_TOASTS + 1) { toast.show("<toast/>", "tag", "k$it", {}, {}) }
        executor.shutdown()

        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        // The oldest entry is closed before the 257th toast is added, on the shim
        // thread, so the native ledger shrinks with it.
        assertEquals(1, library.closed.size)
    }

    @Test
    fun `loads the bundled jar shim on windows x64`() {
        assumeTrue(SystemInfo.isWindows && SystemInfo.is64Bit)
        // Force the jar copy: a test sandbox may contain the loose file too, and
        // the point of this case is the embedded fallback.
        val jarShim = bundledNativeLibrary("/native/win32-x64/notify_shim.dll", "notify_shim.dll", "win32-x64")
        assertNotNull(jarShim)
        // Bind without the AUMID identity: that path writes HKCU and deletes the
        // Start Menu shortcut, which a unit test must not do.
        val toast = ShimToast.open(
            identity = {},
            resolveLibrary = { ResolvedNativeLibrary(jarShim!!, NativeLibrarySource.PLUGIN_JAR) },
        )
        assertNotNull(toast)
        toast!!.close()
    }

    @Test
    fun `falls back to the jar when the loose dll cannot load`() {
        assumeTrue(SystemInfo.isWindows && SystemInfo.is64Bit)
        val corrupt = Files.createTempFile("deveco-loose-", ".dll")
        try {
            // Simulate an existing-but-unusable loose file (locked, corrupt,
            // wrong ABI): loading it fails, so open() must retry the jar copy.
            Files.write(corrupt, byteArrayOf(1, 2, 3))
            val toast = ShimToast.open(
                identity = {},
                resolveLibrary = { ResolvedNativeLibrary(corrupt, NativeLibrarySource.PLUGIN_LOOSE) },
            )
            assertNotNull(toast)
            toast!!.close()
        } finally {
            Files.deleteIfExists(corrupt)
        }
    }
}

package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class WindowsToastIdentityTest {

    private class RecordingOps(private val localAppData: Path?, private val failOnExec: Int = 0) :
        WindowsToastIdentity.Ops {
        val commands = mutableListOf<List<String>>()
        var iconTarget: Path? = null
        var deletedShortcut = false
        private val execCalls = AtomicInteger()

        override fun localAppData(): Path? = localAppData

        override fun copyIcon(target: Path) {
            iconTarget = target
        }

        override fun exec(args: List<String>) {
            commands += args
            if (failOnExec > 0 && execCalls.incrementAndGet() == failOnExec) {
                throw IllegalStateException("reg failed")
            }
        }

        override fun deleteLegacyShortcut() {
            deletedShortcut = true
        }
    }

    private fun tempLocalAppData(): Path = Files.createTempDirectory("deveco-identity")

    @Test
    fun `registers display name and icon under the aumid key`() {
        val localAppData = tempLocalAppData()
        val ops = RecordingOps(localAppData)

        assertTrue(WindowsToastIdentity.register(ops))

        assertEquals(2, ops.commands.size)
        val displayName = ops.commands[0]
        assertEquals("reg", displayName.first())
        assertTrue(displayName.contains("HKCU\\Software\\Classes\\AppUserModelId\\Huawei.DevEcoCode"))
        assertTrue(displayName.contains("DisplayName"))
        assertTrue(displayName.contains("DevEco Code"))

        val icon = ops.commands[1]
        assertTrue(icon.contains("IconUri"))
        assertTrue(icon.contains(Path.of(localAppData.toString(), "deveco", "deveco-code.ico").toString()))
        assertEquals(Path.of(localAppData.toString(), "deveco", "deveco-code.ico"), ops.iconTarget)
        assertTrue(ops.deletedShortcut)
    }

    @Test
    fun `reports failure when local app data is unavailable`() {
        val ops = RecordingOps(null)

        assertFalse(WindowsToastIdentity.register(ops))
        assertTrue(ops.commands.isEmpty())
    }

    @Test
    fun `marks the identity prepared only after success`() {
        val localAppData = tempLocalAppData()
        val state = WindowsToastIdentity.State()
        val failing = RecordingOps(localAppData, failOnExec = 1)

        assertFalse(WindowsToastIdentity.ensure(state, failing))
        assertFalse(state.prepared)

        // A transient registry failure must be retried on the next notification.
        val retry = RecordingOps(localAppData)
        assertTrue(WindowsToastIdentity.ensure(state, retry))
        assertTrue(state.prepared)
    }

    @Test
    fun `successful registration is not repeated`() {
        val localAppData = tempLocalAppData()
        val state = WindowsToastIdentity.State()
        val first = RecordingOps(localAppData)

        assertTrue(WindowsToastIdentity.ensure(state, first))
        assertTrue(WindowsToastIdentity.ensure(state, RecordingOps(localAppData)))

        assertEquals(2, first.commands.size)
    }
}

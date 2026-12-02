package org.deveco.code.attention

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LegacyAttentionCleanupTest {

    @Test
    fun `issues a registry delete and removes leftover files`() {
        val calls = mutableListOf<List<String>>()
        val localAppData = Files.createTempDirectory("deveco-cleanup")
        val deveco = Files.createDirectories(localAppData.resolve("deveco"))
        Files.writeString(deveco.resolve("attention-open.ps1"), "x")
        Files.writeString(deveco.resolve("attention-protocol.reg"), "x")

        LegacyAttentionCleanup.run(localAppData) { call -> calls += call }

        assertTrue(calls.any { call -> call.any { arg -> arg.contains("deveco-attention") } })
        assertFalse(Files.exists(deveco.resolve("attention-open.ps1")))
        assertFalse(Files.exists(deveco.resolve("attention-protocol.reg")))
    }
}

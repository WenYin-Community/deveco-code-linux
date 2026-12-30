package org.deveco.code.session.ledger

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class PathMutationLocksTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private var previousRoot: String? = null

    @After
    fun restoreCaptureRoot() {
        if (previousRoot == null) {
            System.clearProperty("deveco.fileCaptureRoot")
        } else {
            System.setProperty("deveco.fileCaptureRoot", previousRoot!!)
        }
    }

    @Test
    fun `retaining the same lock object twice keeps it open`() {
        var closes = 0
        val lock = AutoCloseable { closes++ }
        val operation = RetainedEditOperation()

        operation.retain(lock, "first")
        operation.retain(lock, "second")

        assertEquals(0, closes)
        operation.complete { assertEquals("second", it) }
        assertEquals(1, closes)
    }

    @Ignore("Known stale-lock cleanup race; re-enable after the lock fix")
    @Test
    fun `stale lock contenders never enter the critical section together`() {
        val captureRoot = temporary.newFolder("lock-root").toPath()
        previousRoot = System.setProperty("deveco.fileCaptureRoot", captureRoot.toString())
        val target = temporary.newFile("target.txt").toPath()
        val directory = captureRoot.resolve("locks").resolve(PathMutationLocks.normalizeKey(target))
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("owner"), "999999999:0")
        val start = CountDownLatch(1)
        val finished = CountDownLatch(8)
        val active = AtomicInteger()
        val overlap = AtomicBoolean(false)
        val threads = (1..8).map {
            Thread {
                try {
                    start.await()
                    PathMutationLocks.withLocks(listOf(target)) {
                        if (active.incrementAndGet() > 1) overlap.set(true)
                        Thread.sleep(20)
                        active.decrementAndGet()
                    }
                } finally {
                    finished.countDown()
                }
            }.also(Thread::start)
        }

        start.countDown()
        assertTrue(finished.await(15, TimeUnit.SECONDS))
        threads.forEach(Thread::join)
        assertFalse(overlap.get())
    }
}

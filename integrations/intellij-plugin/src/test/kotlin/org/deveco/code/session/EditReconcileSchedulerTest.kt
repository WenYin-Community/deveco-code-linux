package org.deveco.code.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class EditReconcileSchedulerTest {
    @Test
    fun `unknown reconciliation backs off without stopping`() {
        val scheduled = ArrayDeque<Scheduled>()
        val calls = ArrayList<Pair<String, () -> Unit>>()
        val scheduler = EditReconcileScheduler(
            schedule = { delay, task -> scheduled.add(Scheduled(delay, task)) },
            reconcile = { id, done -> calls += id to done },
        )

        scheduler.start("message")
        val first = scheduled.removeFirst()
        assertEquals(1_000L, first.delay)
        first.task()
        assertEquals("message", calls.single().first)
        calls.single().second()
        assertEquals(2_000L, scheduled.single().delay)

        scheduled.removeFirst().task()
        calls.last().second()
        assertEquals(4_000L, scheduled.single().delay)
    }

    @Test
    fun `wake during an in flight query starts immediately after it completes`() {
        val scheduled = ArrayDeque<Scheduled>()
        val calls = ArrayList<Pair<String, () -> Unit>>()
        val scheduler = EditReconcileScheduler(
            schedule = { delay, task -> scheduled.add(Scheduled(delay, task)) },
            reconcile = { id, done -> calls += id to done },
        )

        scheduler.start("message")
        scheduled.removeFirst().task()
        scheduler.wake("message")
        assertTrue(scheduled.isEmpty())

        calls.single().second()
        assertEquals(0L, scheduled.single().delay)
    }

    @Test
    fun `stopping invalidates timers and in flight completions`() {
        val scheduled = ArrayDeque<Scheduled>()
        val calls = ArrayList<Pair<String, () -> Unit>>()
        val scheduler = EditReconcileScheduler(
            schedule = { delay, task -> scheduled.add(Scheduled(delay, task)) },
            reconcile = { id, done -> calls += id to done },
        )

        scheduler.start("message")
        val timer = scheduled.removeFirst()
        scheduler.stop()
        timer.task()
        assertTrue(calls.isEmpty())

        scheduler.start("next")
        scheduled.removeFirst().task()
        scheduler.stop()
        calls.single().second()
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `a new edit replaces an obsolete retry`() {
        val scheduled = ArrayDeque<Scheduled>()
        val calls = ArrayList<String>()
        val scheduler = EditReconcileScheduler(
            schedule = { delay, task -> scheduled.add(Scheduled(delay, task)) },
            reconcile = { id, done ->
                calls += id
                done()
            },
        )

        scheduler.start("old")
        val oldTimer = scheduled.removeFirst()
        scheduler.start("new")
        val newTimer = scheduled.removeFirst()
        oldTimer.task()
        assertTrue(calls.isEmpty())
        newTimer.task()
        assertEquals(listOf("new"), calls)
        assertFalse(scheduled.isEmpty())
    }

    @Test
    fun `timer and completion state transitions wait for the EDT dispatcher`() {
        val scheduled = ArrayDeque<Scheduled>()
        val edt = ArrayDeque<() -> Unit>()
        val calls = ArrayList<Pair<String, () -> Unit>>()
        val scheduler = EditReconcileScheduler(
            schedule = { delay, task -> scheduled.add(Scheduled(delay, task)) },
            runOnEdt = { edt.add(it) },
            reconcile = { id, done -> calls += id to done },
        )

        scheduler.start("message")
        assertTrue(scheduled.isEmpty())
        drain(edt)
        val first = scheduled.removeFirst()

        first.task()
        assertTrue(calls.isEmpty())
        drain(edt)
        assertEquals("message", calls.single().first)

        calls.single().second()
        assertTrue(scheduled.isEmpty())
        drain(edt)
        assertEquals(2_000L, scheduled.single().delay)
    }

    @Test
    fun `worker wake and completion are serialized onto the EDT thread`() {
        val edt = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-edt").apply { isDaemon = true }
        }
        try {
            val scheduled = LinkedBlockingQueue<Scheduled>()
            val scheduledOn = AtomicReference<String>()
            val reconciledOn = AtomicReference<String>()
            val entered = CountDownLatch(1)
            val completed = CopyOnWriteArrayList<() -> Unit>()
            val scheduler = EditReconcileScheduler(
                schedule = { delay, task ->
                    scheduledOn.set(Thread.currentThread().name)
                    scheduled.offer(Scheduled(delay, task))
                },
                runOnEdt = { action -> edt.execute(action) },
                reconcile = { _, done ->
                    reconciledOn.set(Thread.currentThread().name)
                    completed += done
                    entered.countDown()
                },
            )

            worker { scheduler.start("message") }.join()
            val first = requireNotNull(scheduled.poll(2, TimeUnit.SECONDS))
            assertEquals("test-edt", scheduledOn.get())

            worker { first.task() }.join()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals("test-edt", reconciledOn.get())

            worker { scheduler.wake("message") }.join()
            worker { completed.single()() }.join()
            val immediate = requireNotNull(scheduled.poll(2, TimeUnit.SECONDS))
            assertEquals(0L, immediate.delay)
            assertEquals("test-edt", scheduledOn.get())
        } finally {
            edt.shutdownNow()
            assertTrue(edt.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `stop from a worker prevents a late background completion from rescheduling`() {
        val edt = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-edt").apply { isDaemon = true }
        }
        try {
            val scheduled = LinkedBlockingQueue<Scheduled>()
            val entered = CountDownLatch(1)
            val calls = CopyOnWriteArrayList<Pair<String, () -> Unit>>()
            val scheduler = EditReconcileScheduler(
                schedule = { delay, task -> scheduled.offer(Scheduled(delay, task)) },
                runOnEdt = { action -> edt.execute(action) },
                reconcile = { id, done ->
                    calls += id to done
                    entered.countDown()
                },
            )

            worker { scheduler.start("message") }.join()
            val first = requireNotNull(scheduled.poll(2, TimeUnit.SECONDS))
            worker { first.task() }.join()
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            worker { scheduler.stop() }.join()
            waitForEdt(edt)
            worker { calls.single().second() }.join()
            waitForEdt(edt)

            assertEquals(null, scheduled.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            edt.shutdownNow()
            assertTrue(edt.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    private fun drain(queue: ArrayDeque<() -> Unit>) {
        while (queue.isNotEmpty()) queue.removeFirst()()
    }

    private fun worker(action: () -> Unit): Thread = Thread(action).apply { start() }

    private fun waitForEdt(edt: java.util.concurrent.ExecutorService) {
        val marker = CountDownLatch(1)
        edt.execute(marker::countDown)
        assertTrue(marker.await(2, TimeUnit.SECONDS))
    }

    private data class Scheduled(val delay: Long, val task: () -> Unit)
}

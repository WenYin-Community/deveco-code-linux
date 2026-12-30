package org.deveco.code.skill.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Semantics of the per-project migration gate: exactly-once get-or-create,
 * marker short-circuit, settled-even-on-failure, bounded fail-open await —
 * exercised against a directly-constructed registry (production resolves it
 * as an application service keyed by the project path).
 */
class ProjectSkillMigrationStateTest {

    private fun newState(
        registry: ProjectSkillMigrationRegistry = ProjectSkillMigrationRegistry(),
    ): ProjectSkillMigrationState = ProjectSkillMigrationState(registry, "/test-project")

    @Test
    fun `get-or-create runs the migration exactly once under concurrency`() {
        val state = newState()
        val starts = AtomicInteger()
        val release = CountDownLatch(1)
        val joiners = (1..16).map {
            CompletableFuture.supplyAsync {
                state.migrationFuture { future ->
                    starts.incrementAndGet()
                    Thread {
                        release.await()
                        future.complete(Unit)
                    }.start()
                }
            }
        }
        val futures = joiners.map { it.get(5, TimeUnit.SECONDS) }
        // Every concurrent caller joined the SAME future and the runner started once.
        assertEquals(1, futures.toSet().size)
        assertEquals(1, starts.get())
        // A later caller (e.g. the prompt gate's backstop trigger) joins too.
        assertSame(futures.first(), state.migrationFuture { fail("must not run again") })
        release.countDown()
        futures.forEach { assertEquals(Unit, it.get(5, TimeUnit.SECONDS)) }
    }

    @Test
    fun `a settled failure still counts as settled so the gate releases`() {
        val state = newState()
        // e.g. a failed pass settles the future without setting the marker.
        state.migrationFuture { it.complete(Unit) }
        assertFalse(state.isMigrated())
        assertTrue(state.isSettled())
        // The next get-or-create joins the settled future instead of re-running.
        assertTrue(state.migrationFuture { fail("must not re-run a settled attempt") }.isDone)
    }

    @Test
    fun `marker short-circuits without running and reports settled`() {
        val state = newState()
        state.markMigrated()
        val future = state.migrationFuture { fail("marker must short-circuit") }
        assertTrue(future.isDone)
        assertTrue(state.isSettled())
    }

    @Test
    fun `await times out on a hung migration - the fail-open primitive`() {
        val state = newState()
        // The runner never settles the future: a wedged migration (hung file IO).
        val hung = state.migrationFuture { }
        try {
            hung.get(50, TimeUnit.MILLISECONDS)
            fail("expected a timeout")
        } catch (expected: TimeoutException) {
            // The prompt gate catches exactly this and releases the conversation.
        }
        assertFalse(state.isSettled())
    }

    @Test
    fun `two projects share one registry but keep independent markers and gates`() {
        // One registry for the whole IDE: each project's key carries its own
        // marker, and each project session holds its own runtime future.
        val registry = ProjectSkillMigrationRegistry()
        val projectA = ProjectSkillMigrationState(registry, "/projects/a")
        val projectB = ProjectSkillMigrationState(registry, "/projects/b")
        val futureA = projectA.migrationFuture { }
        val futureB = projectB.migrationFuture { it.complete(Unit) }
        assertNotSame(futureA, futureB)
        assertTrue(projectB.isSettled())
        assertFalse(projectA.isSettled())
        // B settling never marks A migrated; A still looks unsettled to its gate.
        projectB.markMigrated()
        assertFalse(projectA.isMigrated())
        assertFalse(projectA.isSettled())
    }

    @Test
    fun `registry loadState carries the persisted markers`() {
        val registry = ProjectSkillMigrationRegistry().apply {
            markMigrated("/projects/persisted")
        }
        val reloaded = ProjectSkillMigrationRegistry()
        reloaded.loadState(registry.getState())
        assertTrue(reloaded.isMigrated("/projects/persisted"))
        assertFalse(reloaded.isMigrated("/projects/other"))
        // A migrated project is settled before any future exists.
        val state = ProjectSkillMigrationState(reloaded, "/projects/persisted")
        assertTrue(state.isSettled())
        assertTrue(state.migrationFuture { fail("must short-circuit") }.isDone)
    }

    @Test
    fun `claimFailureNotification fires exactly once per project`() {
        val registry = ProjectSkillMigrationRegistry()
        val projectA = ProjectSkillMigrationState(registry, "/projects/a")
        val projectB = ProjectSkillMigrationState(registry, "/projects/b")
        assertTrue(projectA.claimFailureNotification())
        // Retries stay silent for the same project...
        assertFalse(projectA.claimFailureNotification())
        // ...while another project still gets its single balloon.
        assertTrue(projectB.claimFailureNotification())
    }
}

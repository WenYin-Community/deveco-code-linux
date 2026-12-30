package org.deveco.code.skill.market

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The corrupt-state-file policy: an unparseable file with entries is detected
 * and backed up (never wiped by the empty in-memory state).
 */
class SkillMarketStateServiceTest {

    @Test
    fun `an unparseable state file with entries is detected as unreadable`() {
        val service = SkillMarketStateService()
        try {
            // The platform could not parse the file → loadState never invoked,
            // but the file on disk has entries.
            service.stateFileHasEntriesForTest = true
            assertTrue(service.hasUnreadableStateFile())
        } finally {
            service.stateFileHasEntriesForTest = null
        }
    }

    @Test
    fun `a normally loaded file is never treated as unreadable`() {
        val service = SkillMarketStateService()
        try {
            service.stateFileHasEntriesForTest = true
            service.loadState(SkillMarketStateService.MyState())
            assertFalse(service.hasUnreadableStateFile())
        } finally {
            service.stateFileHasEntriesForTest = null
        }
    }

    @Test
    fun `a fresh install with no state file is never treated as unreadable`() {
        val service = SkillMarketStateService()
        try {
            service.stateFileHasEntriesForTest = false
            assertFalse(service.hasUnreadableStateFile())
        } finally {
            service.stateFileHasEntriesForTest = null
        }
    }

    @Test
    fun `getState survives the anomaly (backup failure included) and latches the check`() {
        val service = SkillMarketStateService()
        try {
            service.stateFileHasEntriesForTest = true
            // In plain JUnit the PathManager probe fails internally; getState must
            // never throw into the save path and latches so the check is one-shot.
            val returned = service.getState()
            assertSame(service.getState(), returned)
            assertFalse(service.hasUnreadableStateFile())
        } finally {
            service.stateFileHasEntriesForTest = null
        }
    }
}

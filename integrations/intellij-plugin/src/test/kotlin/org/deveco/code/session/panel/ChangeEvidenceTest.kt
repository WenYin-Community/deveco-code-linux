package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangeEvidenceTest {
    private fun entry(evidence: List<ChangeEvidence> = emptyList()) = ChangeEntry(
        path = "file.txt",
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 1,
        beforeText = "before\n",
        afterText = "after\n",
        hasFullSnapshot = true,
        evidence = evidence,
    )

    @Test
    fun `authoritative tool evidence wins when the same entry also has weaker sources`() {
        val tool = ChangeEvidence(
            ChangeEvidenceSource.TOOL,
            ChangeEvidenceConfidence.AUTHORITATIVE,
            ChangeEvidenceBasis.TOOL_RESULT,
            callId = "tool-1",
        )
        val observed = ChangeEvidence(
            ChangeEvidenceSource.WORKSPACE,
            ChangeEvidenceConfidence.CORRELATED,
            ChangeEvidenceBasis.DECLARED_PATH,
            callId = "tool-1",
        )
        val merged = entry().withEvidence(observed, tool, observed)

        assertEquals(ChangeEvidenceConfidence.AUTHORITATIVE, merged.evidenceConfidence)
        assertEquals(2, merged.evidence.size)
        assertNull(merged.evidenceBadgeKey)
        assertTrue(merged.allowsEvidenceBasedRevert)
    }

    @Test
    fun `turn scoped and inferred entries remain visible but do not authorize automatic writeback`() {
        val turn = entry(
            listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.TURN_DIFF,
                    ChangeEvidenceConfidence.TURN_SCOPED,
                    ChangeEvidenceBasis.TURN_DIFF,
                ),
            ),
        )
        val inferred = entry(
            listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.WORKSPACE,
                    ChangeEvidenceConfidence.INFERRED,
                    ChangeEvidenceBasis.SOLE_ACTIVE_TURN,
                    turnId = "turn-1",
                ),
            ),
        )

        assertEquals("session.turn.changes.source.turnDiff", turn.evidenceBadgeKey)
        assertEquals("session.turn.changes.source.inferred", inferred.evidenceBadgeKey)
        assertFalse(turn.allowsEvidenceBasedRevert)
        assertFalse(inferred.allowsEvidenceBasedRevert)
    }

    @Test
    fun `call correlated observation is marked but cannot authorize writeback`() {
        val correlated = entry(
            listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.WORKSPACE,
                    ChangeEvidenceConfidence.CORRELATED,
                    ChangeEvidenceBasis.SOLE_ACTIVE_CALL,
                    callId = "call-1",
                ),
            ),
        )

        assertEquals("session.turn.changes.source.observed", correlated.evidenceBadgeKey)
        assertFalse(correlated.allowsEvidenceBasedRevert)
    }
}

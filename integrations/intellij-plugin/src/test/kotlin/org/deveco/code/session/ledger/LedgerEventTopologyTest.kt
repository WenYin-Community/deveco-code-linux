package org.deveco.code.session.ledger

import org.junit.Assert.assertEquals
import org.junit.Test

internal class LedgerEventTopologyTest {
    @Test
    fun `late edit of an undone turn stays after the undo`() {
        val events = listOf(
            LedgerEvent(type = "message", sequence = 1, branchId = "main", messageId = "turn-1"),
            mutation(sequence = 2, turnId = "turn-1", before = "v0", after = "v1"),
            mutation(sequence = 4, turnId = "turn-1", role = FileMutationRole.UNDO, before = "v1", after = "v0"),
            mutation(sequence = 5, turnId = "turn-1", before = "v0", after = "v2"),
        )

        val effective = LedgerEventTopology.effectiveMutations(events, "main")

        assertEquals(listOf(2L, 4L, 5L), effective.map { it.sequence })
    }

    @Test
    fun `parent restore and rollback events after fork stay out of the child branch`() {
        val events = listOf(
            LedgerEvent(
                type = "branch",
                sequence = 1,
                branchId = "branch",
                parentBranchId = "main",
                forkSequence = 5,
                excludedTurnIds = setOf("turn-1"),
            ),
            branchEvent(sequence = 3, branchId = "main", turnId = "turn-2", role = FileMutationRole.EDIT),
            branchEvent(sequence = 6, branchId = "main", turnId = null, role = FileMutationRole.MESSAGE_RESTORE),
            branchEvent(sequence = 7, branchId = "main", turnId = null, role = FileMutationRole.MESSAGE_ROLLBACK),
            branchEvent(sequence = 8, branchId = "branch", turnId = "turn-2", role = FileMutationRole.EDIT),
        )

        val effective = LedgerEventTopology.effectiveMutations(events, "branch")

        assertEquals(listOf(3L, 8L), effective.map { it.sequence })
    }

    @Test
    fun `post fork parent operations stay out while a retained turns late edit remains`() {
        val events = listOf(
            LedgerEvent(
                type = "branch",
                sequence = 1,
                branchId = "branch",
                parentBranchId = "main",
                forkSequence = 5,
                excludedTurnIds = setOf("turn-2"),
            ),
            LedgerEvent(type = "message", sequence = 2, branchId = "main", messageId = "turn-1"),
            branchEvent(sequence = 6, branchId = "main", turnId = "turn-1", role = FileMutationRole.EDIT),
            branchEvent(sequence = 7, branchId = "main", turnId = "turn-1", role = FileMutationRole.UNDO),
            LedgerEvent(type = "message", sequence = 8, branchId = "main", messageId = "turn-3"),
            branchEvent(sequence = 9, branchId = "main", turnId = "turn-3", role = FileMutationRole.EDIT),
            branchEvent(sequence = 10, branchId = "branch", turnId = "branch-turn", role = FileMutationRole.EDIT),
        )

        val effective = LedgerEventTopology.effectiveMutations(events, "branch")

        assertEquals(listOf(6L, 10L), effective.map { it.sequence })
    }

    private fun mutation(
        sequence: Long,
        turnId: String,
        before: String,
        after: String,
        role: FileMutationRole = FileMutationRole.EDIT,
    ): LedgerEvent = LedgerEvent(
        type = "mutation",
        sequence = sequence,
        mutation = FileMutationRecord(
            mutationId = "mutation-$sequence",
            transactionId = "transaction-$sequence",
            sessionId = "session",
            branchId = "main",
            messageId = "assistant-$turnId",
            turnId = turnId,
            callId = "call-$sequence",
            sequence = sequence,
            pathRaw = "a.txt",
            operation = FileCaptureOperation.UPDATE,
            beforeVersionId = before,
            afterVersionId = after,
            captureAdapter = "edit",
            state = FileMutationState.COMMITTED,
            role = role,
        ),
    )

    private fun branchEvent(sequence: Long, branchId: String, turnId: String?, role: FileMutationRole): LedgerEvent =
        LedgerEvent(
            type = "mutation",
            sequence = sequence,
            mutation = FileMutationRecord(
                mutationId = "mutation-$sequence",
                transactionId = "transaction-$sequence",
                sessionId = "session",
                branchId = branchId,
                messageId = null,
                turnId = turnId,
                callId = "call-$sequence",
                sequence = sequence,
                pathRaw = "a.txt",
                operation = FileCaptureOperation.UPDATE,
                beforeVersionId = "v$sequence",
                afterVersionId = "v${sequence + 1}",
                captureAdapter = "edit",
                state = FileMutationState.COMMITTED,
                role = role,
            ),
        )
}

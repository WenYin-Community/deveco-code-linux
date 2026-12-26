package org.deveco.code.session.panel

/**
 * How a file change became known. Source and confidence are separate: a
 * declared path observed around one shell call is useful evidence, but it is
 * not the same thing as a successful structured edit-tool result.
 */
internal enum class ChangeEvidenceSource {
    TOOL,
    PATH_PROBE,
    WORKSPACE,
    TURN_DIFF,
}

internal enum class ChangeEvidenceConfidence {
    AUTHORITATIVE,
    CORRELATED,
    TURN_SCOPED,
    INFERRED,
}

internal enum class ChangeEvidenceBasis {
    TOOL_RESULT,
    DECLARED_PATH,
    COMMAND_PATH,
    SOLE_ACTIVE_CALL,
    RECENT_CALL,
    SOLE_ACTIVE_TURN,
    TURN_DIFF,
    UNPARSED_STORED,
}

internal data class ChangeEvidence(
    val source: ChangeEvidenceSource,
    val confidence: ChangeEvidenceConfidence,
    val basis: ChangeEvidenceBasis,
    val callId: String? = null,
    val turnId: String? = null,
)

private val evidenceConfidenceOrder = ChangeEvidenceConfidence.entries

internal val ChangeEvidence.rank: Int
    get() = evidenceConfidenceOrder.lastIndex - evidenceConfidenceOrder.indexOf(confidence)

internal fun normalizedChangeEvidence(evidence: Iterable<ChangeEvidence>): List<ChangeEvidence> =
    evidence.distinct().sortedWith(
        compareBy<ChangeEvidence>(
            { -it.rank },
            { it.source.ordinal },
            { it.basis.ordinal },
            { it.callId.orEmpty() },
            { it.turnId.orEmpty() },
        ),
    )

internal fun turnDiffEvidence(): ChangeEvidence = ChangeEvidence(
    source = ChangeEvidenceSource.TURN_DIFF,
    confidence = ChangeEvidenceConfidence.TURN_SCOPED,
    basis = ChangeEvidenceBasis.TURN_DIFF,
)

internal fun ChangeEntry.withEvidence(vararg additional: ChangeEvidence): ChangeEntry {
    val merged = normalizedChangeEvidence(evidence + additional.asIterable())
    return if (merged == evidence) this else copy(evidence = merged)
}

internal val ChangeEntry.strongestEvidence: ChangeEvidence?
    get() = evidence.maxByOrNull { it.rank }

internal val ChangeEntry.evidenceConfidence: ChangeEvidenceConfidence?
    get() = strongestEvidence?.confidence

/**
 * Legacy entries had no evidence field and keep their old undo behavior.
 * Only a successful controlled edit-tool result can authorize write-back.
 * Supplemental probes, VFS observations and turn diffs may explain a file,
 * but cannot prove that another writer did not contribute to the snapshot.
 */
internal val ChangeEntry.allowsEvidenceBasedRevert: Boolean
    get() = evidence.isEmpty() ||
        (
            evidence.none { it.basis == ChangeEvidenceBasis.UNPARSED_STORED } &&
                evidenceConfidence == ChangeEvidenceConfidence.AUTHORITATIVE
            )

internal val ChangeEntry.evidenceBadgeKey: String?
    get() = when (evidenceConfidence) {
        null, ChangeEvidenceConfidence.AUTHORITATIVE -> null
        ChangeEvidenceConfidence.CORRELATED -> "session.turn.changes.source.observed"
        ChangeEvidenceConfidence.TURN_SCOPED -> "session.turn.changes.source.turnDiff"
        ChangeEvidenceConfidence.INFERRED -> "session.turn.changes.source.inferred"
    }

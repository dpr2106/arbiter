package io.arbiter.lease;

/**
 * Persisted collision event detected between an owning agent's lease and a colliding agent's edit.
 */
public record ConflictRecord(
		String conflictId,
		String repoPath,
		String filePath,
		String ownerAgentId,
		String collidingAgentId,
		String ownerRange,
		String collidingRange,
		String ownerDiff,
		String collidingDiff,
		String status,
		String detectedAt,
		String resolvedAt,
		String conflictType,
		String symbolName,
		String relatedFilePath,
		String severity
) {

	public ConflictRecord {
		conflictType = (conflictType == null || conflictType.isBlank()) ? "LINE_HUNK" : conflictType;
		severity = (severity == null || severity.isBlank()) ? "HIGH" : severity;
	}

}

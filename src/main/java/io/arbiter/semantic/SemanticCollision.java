package io.arbiter.semantic;

/**
 * Tier-2 ({@code SAME_SYMBOL}) or Tier-3 ({@code SIGNATURE_DRIFT}) collision candidate
 * produced by {@link SemanticConflictAnalyzer}.
 */
public record SemanticCollision(
		ConflictType conflictType,
		String severity,
		String repoPath,
		String filePath,
		String relatedFilePath,
		String symbolName,
		String ownerAgentId,
		String collidingAgentId,
		String ownerRange,
		String collidingRange,
		String ownerDiff,
		String collidingDiff
) {
}

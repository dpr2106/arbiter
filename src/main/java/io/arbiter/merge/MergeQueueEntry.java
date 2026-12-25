package io.arbiter.merge;

/**
 * Persisted entry representing an agent branch queued for speculative merge verification.
 */
public record MergeQueueEntry(
		String entryId,
		String repoKey,
		String repoPath,
		String agentId,
		String branchName,
		String baseBranch,
		MergeQueueStatus status,
		int position,
		String blameReason,
		String interactingAgentId,
		String errorTail,
		String enqueuedAt,
		String updatedAt
) {
}

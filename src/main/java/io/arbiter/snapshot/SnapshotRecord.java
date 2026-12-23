package io.arbiter.snapshot;

/**
 * Persisted non-destructive Git-ref snapshot of an agent's worktree state.
 */
public record SnapshotRecord(
		String snapshotId,
		String agentId,
		String repoPath,
		String gitRef,
		String reason,
		String createdAt,
		String fileSummary
) {
}

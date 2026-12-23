package io.arbiter.snapshot;

/**
 * Optional request body for manually checkpointing an agent worktree.
 */
public record CreateSnapshotRequest(
		String reason
) {
}

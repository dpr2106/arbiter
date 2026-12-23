package io.arbiter.worktree;

/**
 * Synchronous internal Spring event published right before an agent worktree is torn down.
 */
public record AgentDeletingEvent(
		String agentId,
		String repoPath,
		String worktreePath
) {
}

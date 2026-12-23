package io.arbiter.worktree;

/**
 * Request payload for creating a new isolated agent worktree.
 */
public record CreateAgentRequest(
		String agentId,
		String repoPath,
		String baseRef
) {
}

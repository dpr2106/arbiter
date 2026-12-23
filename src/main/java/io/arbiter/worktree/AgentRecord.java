package io.arbiter.worktree;

/**
 * Persisted state of an isolated agent worktree tracked by Arbiter.
 */
public record AgentRecord(
		String agentId,
		String repoPath,
		String branchName,
		String worktreePath,
		String status,
		String createdAt
) {
}

package io.arbiter.lease;

/**
 * Persisted hunk-level or whole-file lease held by an agent.
 */
public record LeaseRecord(
		String leaseId,
		String agentId,
		String repoPath,
		String filePath,
		int startLine,
		int endLine,
		String acquiredAt,
		String updatedAt
) {
}

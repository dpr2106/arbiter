package io.arbiter.lease;

/**
 * Pre-flight lease check/acquire request payload.
 */
public record LeaseCheckRequest(
		String agentId,
		String repoPath,
		String filePath,
		Integer startLine,
		Integer endLine
) {
}

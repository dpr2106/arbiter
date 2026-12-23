package io.arbiter.semantic;

/**
 * Directed cross-file or intra-file call dependency edge observed in an active agent's worktree.
 */
public record DependencyEdge(
		String repoPath,
		String callerAgentId,
		String callerFilePath,
		String calleeFilePath,
		String symbolName,
		int argCount,
		int lineNumber
) {
}

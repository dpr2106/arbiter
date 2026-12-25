package io.arbiter.hooks;

/**
 * Request payload sent by Git hooks (or API callers) to evaluate whether a commit or push may proceed.
 */
public record HookEvaluationRequest(
		String stage,
		String repoPath,
		String worktreePath,
		String branch
) {
}

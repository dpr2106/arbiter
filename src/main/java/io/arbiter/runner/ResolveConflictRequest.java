package io.arbiter.runner;

/**
 * Request payload for {@code POST /api/conflicts/{conflictId}/resolve}.
 */
public record ResolveConflictRequest(
		String strategy
) {
}

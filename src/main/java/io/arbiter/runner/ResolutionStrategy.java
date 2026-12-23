package io.arbiter.runner;

/**
 * Supported strategies for resolving an OPEN file/hunk collision.
 */
public enum ResolutionStrategy {
	KEEP_OWNER,
	PROMOTE_COLLIDING,
	MARK_RESOLVED
}

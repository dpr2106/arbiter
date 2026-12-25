package io.arbiter.merge;

/**
 * Lifecycle state of a branch queued in Arbiter's speculative merge queue.
 */
public enum MergeQueueStatus {
	QUEUED,
	VERIFYING,
	MERGED,
	CONFLICT,
	FAILED_VERIFICATION,
	INTERACTION_FAILURE,
	CANCELLED
}

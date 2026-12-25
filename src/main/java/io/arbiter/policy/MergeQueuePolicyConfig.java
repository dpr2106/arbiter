package io.arbiter.policy;

/**
 * Repository-level speculative merge queue settings parsed from {@code arbiter.yml}'s
 * optional {@code mergeQueue} section.
 */
public record MergeQueuePolicyConfig(
		String verifyCommand,
		int verifyTimeoutSeconds,
		int maxBatchSize,
		boolean requireCleanPolicies
) {

	public static final int DEFAULT_VERIFY_TIMEOUT_SECONDS = 120;
	public static final int DEFAULT_MAX_BATCH_SIZE = 8;

	public static MergeQueuePolicyConfig defaults() {
		return new MergeQueuePolicyConfig(
				null,
				DEFAULT_VERIFY_TIMEOUT_SECONDS,
				DEFAULT_MAX_BATCH_SIZE,
				true
		);
	}

}

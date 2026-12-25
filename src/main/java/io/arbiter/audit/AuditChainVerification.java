package io.arbiter.audit;

/**
 * Result of streaming and verifying every row in the {@code audit_ledger} hash chain.
 */
public record AuditChainVerification(
		boolean valid,
		long totalEntries,
		long verifiedEntries,
		String headHash,
		Long firstBrokenSeqId,
		String failureReason
) {
}

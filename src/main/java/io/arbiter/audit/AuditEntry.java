package io.arbiter.audit;

/**
 * Immutable entry in the SHA-256 hash-chained {@code audit_ledger}.
 */
public record AuditEntry(
		long seqId,
		String entryId,
		String timestamp,
		String repoKey,
		String agentId,
		String actor,
		AuditAction action,
		String outcome,
		String resourceRef,
		String detailsJson,
		String prevHash,
		String entryHash
) {
}

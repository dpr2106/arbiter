package io.arbiter.audit;

import io.arbiter.merge.MergeRunRecord;
import io.arbiter.metrics.TelemetrySnapshot;
import io.arbiter.policy.PolicyViolationRecord;
import java.util.List;

/**
 * Aggregated post-mortem report combining telemetry, SHA-256 audit ledger verification,
 * policy firewall findings, and speculative merge queue bisection history.
 */
public record IncidentReport(
		String generatedAt,
		String repoKey,
		TelemetrySnapshot telemetry,
		AuditChainVerification auditIntegrity,
		List<PolicyViolationRecord> recentViolations,
		List<MergeRunRecord> recentMergeRuns,
		List<AuditEntry> recentAuditEntries
) {
}

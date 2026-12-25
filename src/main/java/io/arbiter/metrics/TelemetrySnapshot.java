package io.arbiter.metrics;

import io.arbiter.audit.AuditChainVerification;
import java.util.List;

/**
 * Full control-plane telemetry snapshot combining agent states, collision tiers,
 * policy enforcement metrics, merge-queue efficiency, audit ledger integrity,
 * and per-agent scorecards.
 */
public record TelemetrySnapshot(
		String generatedAt,
		String repoKey,
		int activeAgents,
		int frozenAgents,
		int completedAgents,
		int openLineConflicts,
		int openSemanticConflicts,
		PolicyMetrics policyMetrics,
		MergeQueueMetrics mergeQueueMetrics,
		AuditChainVerification auditIntegrity,
		List<AgentScorecard> agentScorecards
) {
}

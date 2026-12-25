package io.arbiter.metrics;

/**
 * Per-agent reliability scorecard aggregated from agent status, conflicts, policy violations,
 * and speculative merge queue outcomes.
 */
public record AgentScorecard(
		String agentId,
		String status,
		String worktreePath,
		int conflictsCount,
		int openViolationsCount,
		int totalViolationsCount,
		int mergesSucceeded,
		int mergesBlamed,
		int interactionFailures,
		double reliabilityScore
) {
}

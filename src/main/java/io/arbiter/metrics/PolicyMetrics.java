package io.arbiter.metrics;

/**
 * Aggregate policy firewall and loop-breaker enforcement metrics.
 */
public record PolicyMetrics(
		int totalViolations,
		int openViolations,
		int secretsBlocked,
		int protectedPathsBlocked,
		int diffBudgetsBlocked,
		int loopBreakerTriggers,
		int autoFreezes
) {
}

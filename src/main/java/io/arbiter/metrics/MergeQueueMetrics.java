package io.arbiter.metrics;

/**
 * Aggregate speculative merge queue and O(log N) bisection telemetry metrics.
 */
public record MergeQueueMetrics(
		int totalRuns,
		int totalMergedBranches,
		int totalBlamedBranches,
		int interactionFailuresCaught,
		int totalBisectSteps,
		int queuedNow
) {
}

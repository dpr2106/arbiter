package io.arbiter.merge;

import java.util.List;

/**
 * Telemetry for a single speculative verification or binary-split bisection probe step.
 */
public record BisectStepRecord(
		int stepIndex,
		List<String> candidateAgentIds,
		String outcome,
		long durationMs,
		String detail
) {

	public BisectStepRecord {
		candidateAgentIds = candidateAgentIds == null ? List.of() : List.copyOf(candidateAgentIds);
	}

}

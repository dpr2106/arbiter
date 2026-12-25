package io.arbiter.merge;

import java.util.List;

/**
 * Persisted record of a speculative merge queue run including pre-merge safety snapshot ref,
 * merged/blamed agents, and ordered bisection steps.
 */
public record MergeRunRecord(
		String runId,
		String repoKey,
		String baseBranch,
		String startedAt,
		String finishedAt,
		String verifyCommand,
		String preMergeSnapshotRef,
		List<String> mergedAgentIds,
		List<String> blamedAgentIds,
		List<BisectStepRecord> bisectSteps,
		String summary
) {

	public MergeRunRecord {
		mergedAgentIds = mergedAgentIds == null ? List.of() : List.copyOf(mergedAgentIds);
		blamedAgentIds = blamedAgentIds == null ? List.of() : List.copyOf(blamedAgentIds);
		bisectSteps = bisectSteps == null ? List.of() : List.copyOf(bisectSteps);
	}

}

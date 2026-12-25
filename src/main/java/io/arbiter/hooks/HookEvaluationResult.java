package io.arbiter.hooks;

import io.arbiter.policy.PolicyFinding;
import java.util.List;

/**
 * Structured enforcement decision returned for a Git hook evaluation.
 */
public record HookEvaluationResult(
		boolean allowed,
		int exitCode,
		HookStage stage,
		String summary,
		List<String> blockingReasons,
		List<PolicyFinding> findings
) {

	public HookEvaluationResult {
		blockingReasons = blockingReasons == null ? List.of() : List.copyOf(blockingReasons);
		findings = findings == null ? List.of() : List.copyOf(findings);
	}

}

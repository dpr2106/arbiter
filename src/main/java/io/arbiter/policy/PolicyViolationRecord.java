package io.arbiter.policy;

/**
 * Immutable persisted policy violation record matching the {@code policy_violations} table.
 */
public record PolicyViolationRecord(
		String violationId,
		String agentId,
		String repoPath,
		String filePath,
		PolicyRuleType ruleType,
		String severity,
		PolicyAction action,
		String detail,
		String redactedSnippet,
		String status,
		String fingerprint,
		String detectedAt,
		String resolvedAt
) {
}

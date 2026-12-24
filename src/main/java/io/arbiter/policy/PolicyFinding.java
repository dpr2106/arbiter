package io.arbiter.policy;

/**
 * Structured finding produced by a policy evaluator before persistence into {@code policy_violations}.
 */
public record PolicyFinding(
		PolicyRuleType ruleType,
		String severity,
		PolicyAction action,
		String filePath,
		String detail,
		String redactedSnippet,
		String fingerprint
) {
}

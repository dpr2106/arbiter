package io.arbiter.policy;

/**
 * Categories of guardrails enforced by the Arbiter policy engine.
 */
public enum PolicyRuleType {
	PROTECTED_PATH,
	DIFF_BUDGET,
	SECRET_DETECTED,
	EDIT_LOOP
}

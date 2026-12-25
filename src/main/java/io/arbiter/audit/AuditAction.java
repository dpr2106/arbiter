package io.arbiter.audit;

/**
 * Authoritative control-plane actions recorded in the tamper-evident {@code audit_ledger}.
 */
public enum AuditAction {
	AGENT_CREATED,
	AGENT_FROZEN,
	AGENT_RESUMED,
	AGENT_COMPLETED,
	POLICY_VIOLATION,
	POLICY_DISMISSED,
	FILE_ROLLED_BACK,
	SNAPSHOT_RESTORED,
	HOOK_ALLOWED,
	HOOK_BLOCKED,
	MERGE_ENQUEUED,
	MERGE_CULPRIT_BLAMED,
	MERGE_RUN_COMPLETED
}

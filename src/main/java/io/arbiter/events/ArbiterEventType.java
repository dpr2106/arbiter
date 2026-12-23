package io.arbiter.events;

/**
 * Canonical incident and lifecycle event types emitted by Arbiter.
 */
public enum ArbiterEventType {
	AGENT_CREATED,
	AGENT_FROZEN,
	AGENT_RESUMED,
	AGENT_COMPLETED,
	AGENT_KILLED,
	LEASE_ACQUIRED,
	CONFLICT_DETECTED,
	CONFLICT_RESOLVED,
	SNAPSHOT_CREATED,
	SNAPSHOT_RESTORED,
	DEMO_STARTED,
	DEMO_RESET
}

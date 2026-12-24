package io.arbiter.policy;

/**
 * Internal Spring event published when a {@code FREEZE} or {@code BLOCK} policy violation
 * requires freezing the offending agent lane and recording enforcement telemetry.
 */
public record PolicyViolationDetectedEvent(
		PolicyViolationRecord violation,
		String repoPath,
		long latencyMs,
		long scanStartNanos,
		String rollbackSnapshotId
) {
	public PolicyViolationDetectedEvent(PolicyViolationRecord violation, String repoPath, long latencyMs) {
		this(violation, repoPath, latencyMs, 0L, null);
	}

	public PolicyViolationDetectedEvent(
			PolicyViolationRecord violation,
			String repoPath,
			long latencyMs,
			long scanStartNanos
	) {
		this(violation, repoPath, latencyMs, scanStartNanos, null);
	}
}

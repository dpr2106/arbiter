package io.arbiter.events;

import java.util.Map;

/**
 * Immutable persisted incident/lifecycle event with a strictly monotonic sequence number.
 */
public record ArbiterEvent(
		String eventId,
		long seq,
		String type,
		String agentId,
		String conflictId,
		String repoPath,
		String filePath,
		String message,
		Long latencyMs,
		String timestamp,
		Map<String, Object> metadata
) {
}

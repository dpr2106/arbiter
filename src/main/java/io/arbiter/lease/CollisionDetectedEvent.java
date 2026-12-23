package io.arbiter.lease;

/**
 * Spring application event published when {@link WorktreeWatcherService} detects a new collision.
 */
public record CollisionDetectedEvent(
		ConflictRecord conflict,
		long scanStartNanos
) {
}

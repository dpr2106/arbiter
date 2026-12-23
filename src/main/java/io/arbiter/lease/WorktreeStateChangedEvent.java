package io.arbiter.lease;

/**
 * Spring application event notifying {@link WorktreeWatcherService} that an agent's worktree
 * files were modified externally (e.g., rollback or snapshot restore) and its cached diff hash
 * should be refreshed.
 */
public record WorktreeStateChangedEvent(
		String agentId
) {
}

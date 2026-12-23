package io.arbiter.worktree;

/**
 * Synchronous internal Spring event published after an agent deletion attempt completes.
 */
public record AgentDeletedEvent(
		String agentId
) {
}

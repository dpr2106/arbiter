package io.arbiter.hooks;

import io.arbiter.policy.PolicyFinding;
import java.util.List;

/**
 * Control-plane verdict returned to AI coding agent tool hooks prior to or after executing tool calls.
 */
public record ToolHookResult(
		boolean allowed,
		String decision,
		String reason,
		String systemMessage,
		String sessionKey,
		String resolvedRepoPath,
		String relativeFilePath,
		List<String> blockingReasons,
		List<PolicyFinding> findings
) {
}

package io.arbiter.hooks;

/**
 * Payload submitted by AI coding tool hook shims ({@code arbiter tool-hook claude|codex})
 * on {@code SessionStart}, {@code PreToolUse}, {@code PostToolUse}, and {@code Stop}.
 */
public record ToolHookRequest(
		String vendor,
		String event,
		String sessionId,
		String cwd,
		String toolName,
		String filePath,
		String proposedContent,
		String command
) {
}

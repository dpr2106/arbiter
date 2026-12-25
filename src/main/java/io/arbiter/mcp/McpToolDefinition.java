package io.arbiter.mcp;

import java.util.Map;

/**
 * MCP tool descriptor returned in {@code tools/list}.
 */
public record McpToolDefinition(
		String name,
		String description,
		Map<String, Object> inputSchema
) {
}

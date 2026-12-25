package io.arbiter.mcp;

/**
 * MCP resource descriptor returned in {@code resources/list}.
 */
public record McpResourceDefinition(
		String uri,
		String name,
		String description,
		String mimeType
) {
}

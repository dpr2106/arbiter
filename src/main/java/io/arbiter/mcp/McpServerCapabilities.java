package io.arbiter.mcp;

import java.util.Map;

/**
 * Advertised MCP server capabilities returned during {@code initialize}.
 */
public record McpServerCapabilities(
		Map<String, Object> tools,
		Map<String, Object> resources
) {

	public static McpServerCapabilities defaults() {
		return new McpServerCapabilities(
				Map.of("listChanged", false),
				Map.of("subscribe", false, "listChanged", false)
		);
	}

}

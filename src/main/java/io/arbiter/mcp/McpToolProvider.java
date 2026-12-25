package io.arbiter.mcp;

import java.util.List;
import java.util.Map;

/**
 * SPI for listing and invoking Arbiter MCP tools.
 */
public interface McpToolProvider {

	List<McpToolDefinition> listTools();

	Map<String, Object> callTool(String name, Map<String, Object> arguments);

}

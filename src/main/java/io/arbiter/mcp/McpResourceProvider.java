package io.arbiter.mcp;

import java.util.List;
import java.util.Map;

/**
 * SPI for listing and reading Arbiter MCP resources.
 */
public interface McpResourceProvider {

	List<McpResourceDefinition> listResources();

	Map<String, Object> readResource(String uri);

}

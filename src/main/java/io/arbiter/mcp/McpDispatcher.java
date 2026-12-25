package io.arbiter.mcp;

import io.arbiter.worktree.WorktreeException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Dispatches JSON-RPC 2.0 requests and notifications for the Model Context Protocol (MCP).
 */
@Service
public class McpDispatcher {

	public static final String PROTOCOL_VERSION = "2025-03-26";
	public static final String SERVER_NAME = "arbiter";
	public static final String SERVER_VERSION = "0.0.1";

	private final ObjectProvider<McpToolProvider> toolProvider;
	private final ObjectProvider<McpResourceProvider> resourceProvider;

	@Autowired
	public McpDispatcher(
			ObjectProvider<McpToolProvider> toolProvider,
			ObjectProvider<McpResourceProvider> resourceProvider
	) {
		this.toolProvider = toolProvider;
		this.resourceProvider = resourceProvider;
	}

	/**
	 * Dispatches a single JSON-RPC 2.0 request. Returns {@link Optional#empty()} for notifications
	 * that do not produce a JSON-RPC response body.
	 */
	public Optional<JsonRpcResponse> dispatch(JsonRpcRequest request) {
		if (request == null || !"2.0".equals(request.jsonrpc())
				|| request.method() == null || request.method().isBlank()) {
			return Optional.of(JsonRpcResponse.error(
					request != null ? request.id() : null,
					JsonRpcError.INVALID_REQUEST,
					"Invalid JSON-RPC 2.0 request"
			));
		}

		String method = request.method();
		if ("notifications/initialized".equals(method)
				|| (request.id() == null && method.startsWith("notifications/"))) {
			return Optional.empty();
		}

		try {
			Object result = switch (method) {
				case "initialize" -> handleInitialize();
				case "ping" -> Map.of();
				case "tools/list" -> handleToolsList();
				case "tools/call" -> handleToolsCall(request.params());
				case "resources/list" -> handleResourcesList();
				case "resources/read" -> handleResourcesRead(request.params());
				default -> throw new McpProtocolException(
						JsonRpcError.METHOD_NOT_FOUND,
						"Method not found: " + method
				);
			};
			if (request.id() == null) {
				return Optional.empty();
			}
			return Optional.of(JsonRpcResponse.success(request.id(), result));
		} catch (McpProtocolException ex) {
			return Optional.of(JsonRpcResponse.error(request.id(), ex.getCode(), ex.getMessage()));
		} catch (WorktreeException ex) {
			return Optional.of(JsonRpcResponse.error(request.id(), JsonRpcError.INVALID_PARAMS, ex.getMessage()));
		} catch (RuntimeException ex) {
			return Optional.of(JsonRpcResponse.error(
					request.id(),
					JsonRpcError.INTERNAL_ERROR,
					"Internal error: " + ex.getMessage()
			));
		}
	}

	private Map<String, Object> handleInitialize() {
		Map<String, Object> serverInfo = new LinkedHashMap<>();
		serverInfo.put("name", SERVER_NAME);
		serverInfo.put("version", SERVER_VERSION);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("protocolVersion", PROTOCOL_VERSION);
		result.put("capabilities", McpServerCapabilities.defaults());
		result.put("serverInfo", serverInfo);
		return result;
	}

	private Map<String, Object> handleToolsList() {
		McpToolProvider provider = toolProvider.getIfAvailable();
		List<McpToolDefinition> tools = provider != null ? provider.listTools() : List.of();
		return Map.of("tools", tools);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> handleToolsCall(Map<String, Object> params) {
		if (params == null) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "params is required for tools/call");
		}
		Object rawName = params.get("name");
		if (!(rawName instanceof String name) || name.isBlank()) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "params.name must be a non-blank string");
		}

		Map<String, Object> arguments = Map.of();
		Object rawArgs = params.get("arguments");
		if (rawArgs != null) {
			if (!(rawArgs instanceof Map<?, ?> map)) {
				throw new McpProtocolException(
						JsonRpcError.INVALID_PARAMS,
						"params.arguments must be a JSON object"
				);
			}
			arguments = (Map<String, Object>) map;
		}

		McpToolProvider provider = toolProvider.getIfAvailable();
		if (provider == null) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "Unknown tool: " + name);
		}
		return provider.callTool(name.trim(), arguments);
	}

	private Map<String, Object> handleResourcesList() {
		McpResourceProvider provider = resourceProvider.getIfAvailable();
		List<McpResourceDefinition> resources = provider != null ? provider.listResources() : List.of();
		return Map.of("resources", resources);
	}

	private Map<String, Object> handleResourcesRead(Map<String, Object> params) {
		if (params == null) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "params is required for resources/read");
		}
		Object rawUri = params.get("uri");
		if (!(rawUri instanceof String uri) || uri.isBlank()) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "params.uri must be a non-blank string");
		}

		McpResourceProvider provider = resourceProvider.getIfAvailable();
		if (provider == null) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, "Unknown resource URI: " + uri);
		}
		return provider.readResource(uri.trim());
	}

}

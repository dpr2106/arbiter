package io.arbiter.mcp;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * Streamable HTTP endpoint ({@code POST /mcp}) and client configuration helper ({@code GET /api/mcp/config})
 * exposing Arbiter's native MCP server to AI coding tools.
 */
@RestController
public class McpHttpController {

	private final McpDispatcher mcpDispatcher;
	private final ObjectMapper objectMapper;

	public McpHttpController(McpDispatcher mcpDispatcher, ObjectMapper objectMapper) {
		this.mcpDispatcher = mcpDispatcher;
		this.objectMapper = objectMapper;
	}

	@PostMapping(value = "/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<JsonRpcResponse> handleMcpRequest(
			@RequestHeader(value = "Origin", required = false) String origin,
			@RequestBody(required = false) String rawBody
	) {
		if (!isAllowedOrigin(origin)) {
			return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
					JsonRpcResponse.error(null, JsonRpcError.INVALID_REQUEST, "Invalid Origin header: " + origin)
			);
		}
		if (rawBody == null || rawBody.isBlank()) {
			return ResponseEntity.ok(
					JsonRpcResponse.error(null, JsonRpcError.INVALID_REQUEST, "Empty JSON-RPC 2.0 request")
			);
		}

		JsonRpcRequest rpcRequest;
		try {
			rpcRequest = objectMapper.readValue(rawBody, JsonRpcRequest.class);
		} catch (Exception ex) {
			return ResponseEntity.ok(
					JsonRpcResponse.error(null, JsonRpcError.PARSE_ERROR, "Parse error: " + ex.getMessage())
			);
		}

		Optional<JsonRpcResponse> response = mcpDispatcher.dispatch(rpcRequest);
		return response
				.map(ResponseEntity::ok)
				.orElseGet(() -> ResponseEntity.accepted().build());
	}

	@GetMapping("/api/mcp/config")
	public Map<String, Object> getClientConfigs(
			@RequestParam(required = false) String baseUrl,
			HttpServletRequest request
	) {
		String resolvedBase = resolveBaseUrl(baseUrl, request);
		String mcpUrl = resolvedBase + "/mcp";

		Map<String, Object> claudeCode = Map.of(
				"mcpServers", Map.of(
						"arbiter", Map.of("type", "http", "url", mcpUrl)
				),
				"cliCommand", "claude mcp add --transport http arbiter " + mcpUrl
		);
		Map<String, Object> cursor = Map.of(
				"mcpServers", Map.of(
						"arbiter", Map.of("url", mcpUrl)
				)
		);
		Map<String, Object> geminiCli = Map.of(
				"mcpServers", Map.of(
						"arbiter", Map.of("httpUrl", mcpUrl)
				)
		);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("mcpEndpoint", mcpUrl);
		result.put("protocolVersion", McpDispatcher.PROTOCOL_VERSION);
		result.put("claudeCode", claudeCode);
		result.put("cursor", cursor);
		result.put("geminiCli", geminiCli);
		return result;
	}

	private static boolean isAllowedOrigin(String origin) {
		if (origin == null || origin.isBlank()) {
			return true;
		}
		URI uri;
		try {
			uri = URI.create(origin.trim());
		} catch (IllegalArgumentException ex) {
			return false;
		}
		String scheme = uri.getScheme();
		if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
			return false;
		}
		if (uri.getUserInfo() != null
				|| (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
				|| uri.getRawQuery() != null
				|| uri.getRawFragment() != null) {
			return false;
		}
		String host = uri.getHost();
		if (host == null) {
			return false;
		}
		String lowerHost = host.toLowerCase(Locale.ROOT);
		return "localhost".equals(lowerHost)
				|| "127.0.0.1".equals(lowerHost)
				|| "[::1]".equals(lowerHost)
				|| "::1".equals(lowerHost);
	}

	private static String resolveBaseUrl(String overrideBaseUrl, HttpServletRequest request) {
		if (overrideBaseUrl != null && !overrideBaseUrl.isBlank()) {
			String trimmed = overrideBaseUrl.trim();
			while (trimmed.endsWith("/")) {
				trimmed = trimmed.substring(0, trimmed.length() - 1);
			}
			return trimmed;
		}
		if (request == null) {
			return "http://localhost:8080";
		}
		String scheme = request.getScheme();
		String host = request.getServerName();
		int port = request.getServerPort();
		boolean standardPort = ("http".equalsIgnoreCase(scheme) && port == 80)
				|| ("https".equalsIgnoreCase(scheme) && port == 443);
		return standardPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
	}

}

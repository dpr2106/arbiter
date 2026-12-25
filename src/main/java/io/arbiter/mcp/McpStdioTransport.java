package io.arbiter.mcp;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Newline-delimited JSON-RPC 2.0 stdio transport for Arbiter's native MCP server.
 * <p>
 * Reads one JSON-RPC message per line from {@code in} and writes responses strictly to {@code out}
 * without logging to stdout. Notifications suppress output.
 */
@Component
public class McpStdioTransport {

	private final McpDispatcher mcpDispatcher;
	private final ObjectMapper objectMapper;

	public McpStdioTransport(McpDispatcher mcpDispatcher, ObjectMapper objectMapper) {
		this.mcpDispatcher = mcpDispatcher;
		this.objectMapper = objectMapper;
	}

	public void processStream(InputStream in, OutputStream out) throws IOException {
		BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
		BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));

		String line;
		while ((line = reader.readLine()) != null) {
			String trimmed = line.trim();
			if (trimmed.isEmpty()) {
				continue;
			}

			JsonRpcResponse response = handleLine(trimmed);
			if (response != null) {
				String serialized = objectMapper.writeValueAsString(response);
				writer.write(serialized);
				writer.write('\n');
				writer.flush();
			}
		}
	}

	private JsonRpcResponse handleLine(String trimmedJson) {
		JsonRpcRequest request;
		try {
			request = objectMapper.readValue(trimmedJson, JsonRpcRequest.class);
		} catch (Exception ex) {
			return JsonRpcResponse.error(null, JsonRpcError.PARSE_ERROR, "Parse error: " + ex.getMessage());
		}

		Optional<JsonRpcResponse> dispatched = mcpDispatcher.dispatch(request);
		return dispatched.orElse(null);
	}

}

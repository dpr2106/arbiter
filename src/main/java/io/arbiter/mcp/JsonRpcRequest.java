package io.arbiter.mcp;

import java.util.Map;

/**
 * Incoming JSON-RPC 2.0 request or notification envelope.
 */
public record JsonRpcRequest(
		String jsonrpc,
		Object id,
		String method,
		Map<String, Object> params
) {

	public boolean isNotification() {
		return id == null && method != null && !method.isBlank();
	}

}

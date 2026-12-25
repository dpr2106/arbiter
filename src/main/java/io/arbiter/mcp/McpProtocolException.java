package io.arbiter.mcp;

/**
 * Exception carrying an explicit JSON-RPC 2.0 error code for MCP dispatch and parameter validation.
 */
public class McpProtocolException extends RuntimeException {

	private final int code;

	public McpProtocolException(int code, String message) {
		super(message);
		this.code = code;
	}

	public McpProtocolException(int code, String message, Throwable cause) {
		super(message, cause);
		this.code = code;
	}

	public int getCode() {
		return code;
	}

}

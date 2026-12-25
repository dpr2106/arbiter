package io.arbiter.cli;

/**
 * Exception thrown for structured CLI usage errors ({@code 2}) or command failures ({@code 1}).
 */
public class CliException extends RuntimeException {

	private final int exitCode;

	public CliException(int exitCode, String message) {
		super(message);
		this.exitCode = exitCode;
	}

	public CliException(int exitCode, String message, Throwable cause) {
		super(message, cause);
		this.exitCode = exitCode;
	}

	public int getExitCode() {
		return exitCode;
	}

}

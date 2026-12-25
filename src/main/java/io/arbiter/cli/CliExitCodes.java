package io.arbiter.cli;

/**
 * Standard process exit codes returned by {@code arbiter-cli}.
 */
public final class CliExitCodes {

	public static final int OK = 0;
	public static final int ERROR = 1;
	public static final int USAGE = 2;
	public static final int UNREACHABLE = 3;

	private CliExitCodes() {
	}

}

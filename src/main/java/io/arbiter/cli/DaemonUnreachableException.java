package io.arbiter.cli;

/**
 * Thrown when {@link ArbiterApiClient} cannot connect to the local Arbiter daemon.
 */
public class DaemonUnreachableException extends RuntimeException {

	private final String daemonUrl;

	public DaemonUnreachableException(String daemonUrl, Throwable cause) {
		super("Cannot reach Arbiter daemon at " + daemonUrl + ". Is it running?", cause);
		this.daemonUrl = daemonUrl;
	}

	public String getDaemonUrl() {
		return daemonUrl;
	}

}

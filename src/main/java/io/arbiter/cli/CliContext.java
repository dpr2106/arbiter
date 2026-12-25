package io.arbiter.cli;

import java.io.PrintStream;
import java.util.function.UnaryOperator;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared runtime configuration and I/O context passed to {@link CliCommand} implementations.
 */
public final class CliContext {

	public static final String DEFAULT_DAEMON_URL = "http://127.0.0.1:8080";

	private final String daemonUrl;
	private final boolean jsonOutput;
	private final boolean colorEnabled;
	private final PrintStream out;
	private final PrintStream err;
	private final ArbiterApiClient apiClient;
	private final ObjectMapper objectMapper;
	private final CliOutput output;

	public CliContext(
			String daemonUrl,
			boolean jsonOutput,
			boolean colorEnabled,
			PrintStream out,
			PrintStream err,
			ArbiterApiClient apiClient,
			ObjectMapper objectMapper
	) {
		this.daemonUrl = daemonUrl;
		this.jsonOutput = jsonOutput;
		this.colorEnabled = colorEnabled;
		this.out = out;
		this.err = err;
		this.apiClient = apiClient;
		this.objectMapper = objectMapper;
		this.output = new CliOutput(colorEnabled, out, err, objectMapper);
	}

	public static CliContext build(
			String urlOverride,
			boolean jsonOutput,
			boolean noColorFlag,
			PrintStream out,
			PrintStream err,
			UnaryOperator<String> envLookup
	) {
		String rawUrl = (urlOverride != null && !urlOverride.isBlank())
				? urlOverride.trim()
				: nonBlankOrNull(envLookup.apply("ARBITER_URL"));
		String resolvedUrl = ArbiterApiClient.normalizeBaseUrl(rawUrl != null ? rawUrl : DEFAULT_DAEMON_URL);

		String noColorEnv = envLookup.apply("NO_COLOR");
		boolean envDisablesColor = noColorEnv != null && !noColorEnv.isBlank();
		boolean colorEnabled = !noColorFlag && !envDisablesColor;

		ObjectMapper mapper = new ObjectMapper();
		ArbiterApiClient client = new ArbiterApiClient(resolvedUrl, mapper);
		return new CliContext(resolvedUrl, jsonOutput, colorEnabled, out, err, client, mapper);
	}

	private static String nonBlankOrNull(String value) {
		return (value == null || value.isBlank()) ? null : value.trim();
	}

	public String daemonUrl() {
		return daemonUrl;
	}

	public boolean jsonOutput() {
		return jsonOutput;
	}

	public boolean colorEnabled() {
		return colorEnabled;
	}

	public PrintStream out() {
		return out;
	}

	public PrintStream err() {
		return err;
	}

	public ArbiterApiClient apiClient() {
		return apiClient;
	}

	public ObjectMapper objectMapper() {
		return objectMapper;
	}

	public CliOutput output() {
		return output;
	}

}

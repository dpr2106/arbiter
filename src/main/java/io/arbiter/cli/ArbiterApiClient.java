package io.arbiter.cli;

import io.arbiter.policy.SecretFirewall;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Zero-dependency HTTP client over Java 25's {@link HttpClient} for communicating with
 * the Arbiter daemon REST API.
 */
public class ArbiterApiClient {

	private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
	private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(120);

	private final String baseUrl;
	private final HttpClient httpClient;
	private final ObjectMapper objectMapper;
	private final Duration requestTimeout;

	public ArbiterApiClient(String baseUrl, ObjectMapper objectMapper) {
		this(baseUrl, objectMapper, DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
	}

	public ArbiterApiClient(
			String baseUrl,
			ObjectMapper objectMapper,
			Duration connectTimeout,
			Duration requestTimeout
	) {
		this.baseUrl = normalizeBaseUrl(baseUrl);
		this.objectMapper = objectMapper;
		this.requestTimeout = requestTimeout;
		this.httpClient = HttpClient.newBuilder()
				.connectTimeout(connectTimeout)
				.build();
	}

	public record ApiResponse(
			int statusCode,
			String body,
			String contentType
	) {
		public boolean is2xx() {
			return statusCode >= 200 && statusCode < 300;
		}
	}

	public String getBaseUrl() {
		return baseUrl;
	}

	public ApiResponse get(String pathAndQuery) {
		HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
				.timeout(requestTimeout)
				.GET()
				.build();
		return send(request);
	}

	public ApiResponse postJson(String pathAndQuery, Object body) {
		String json = body == null ? "{}" : objectMapper.writeValueAsString(body);
		HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
				.timeout(requestTimeout)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
				.build();
		return send(request);
	}

	public ApiResponse delete(String pathAndQuery) {
		HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
				.timeout(requestTimeout)
				.DELETE()
				.build();
		return send(request);
	}

	public String requireSuccess(ApiResponse response) {
		if (response.is2xx()) {
			return response.body();
		}
		throw new CliException(CliExitCodes.ERROR, extractErrorMessage(response));
	}

	public JsonNode readTree(ApiResponse response) {
		String body = requireSuccess(response);
		return objectMapper.readTree(body);
	}

	public <T> T readValue(ApiResponse response, Class<T> type) {
		String body = requireSuccess(response);
		return objectMapper.readValue(body, type);
	}

	public String extractErrorMessage(ApiResponse response) {
		String raw = response.body();
		if (raw != null && !raw.isBlank()) {
			try {
				JsonNode node = objectMapper.readTree(raw);
				if (node.hasNonNull("message")) {
					return "HTTP " + response.statusCode() + ": "
							+ SecretFirewall.redactText(node.path("message").asText());
				}
				if (node.hasNonNull("error")) {
					return "HTTP " + response.statusCode() + ": "
							+ SecretFirewall.redactText(node.path("error").asText());
				}
			} catch (Exception ignored) {
			}
			return "HTTP " + response.statusCode() + ": " + SecretFirewall.redactText(raw.trim());
		}
		return "HTTP " + response.statusCode() + " error from daemon at " + baseUrl;
	}

	public static String withQuery(String basePath, Map<String, String> params) {
		if (params == null || params.isEmpty()) {
			return basePath;
		}
		StringBuilder sb = new StringBuilder(basePath);
		boolean first = !basePath.contains("?");
		for (Map.Entry<String, String> entry : params.entrySet()) {
			if (entry.getKey() == null || entry.getValue() == null || entry.getValue().isBlank()) {
				continue;
			}
			sb.append(first ? '?' : '&');
			first = false;
			sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
					.append('=')
					.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
		}
		return sb.toString();
	}

	private ApiResponse send(HttpRequest request) {
		try {
			HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			String ct = response.headers().firstValue("Content-Type").orElse("");
			return new ApiResponse(response.statusCode(), response.body() == null ? "" : response.body(), ct);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new CliException(CliExitCodes.ERROR, "Request interrupted: " + ex.getMessage(), ex);
		} catch (IOException ex) {
			if (isConnectionFailure(ex)) {
				throw new DaemonUnreachableException(baseUrl, ex);
			}
			throw new CliException(CliExitCodes.ERROR, "HTTP request failed: " + ex.getMessage(), ex);
		}
	}

	private static boolean isConnectionFailure(Throwable ex) {
		Throwable cur = ex;
		while (cur != null) {
			if (cur instanceof ConnectException || cur instanceof HttpConnectTimeoutException) {
				return true;
			}
			String msg = cur.getMessage();
			if (msg != null && msg.toLowerCase().contains("connection refused")) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	static String normalizeBaseUrl(String rawUrl) {
		String effective = (rawUrl == null || rawUrl.isBlank())
				? CliContext.DEFAULT_DAEMON_URL
				: rawUrl.trim();
		while (effective.endsWith("/")) {
			effective = effective.substring(0, effective.length() - 1);
		}
		URI uri;
		try {
			uri = URI.create(effective);
		} catch (IllegalArgumentException ex) {
			throw new CliException(CliExitCodes.USAGE, "Invalid daemon URL: " + rawUrl, ex);
		}
		String scheme = uri.getScheme();
		if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
				|| uri.getHost() == null) {
			throw new CliException(CliExitCodes.USAGE, "Daemon URL must be a valid http:// or https:// URL: " + rawUrl);
		}
		return effective;
	}

}

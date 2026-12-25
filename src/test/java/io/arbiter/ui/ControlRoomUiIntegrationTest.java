package io.arbiter.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ControlRoomUiIntegrationTest {

	private static final Pattern EXTERNAL_URL_PATTERN = Pattern.compile("https?://[^\\s\"'<>`]+", Pattern.CASE_INSENSITIVE);
	private static final List<String> REQUIRED_JS_ASSETS = List.of(
			"/js/app.js",
			"/js/api.js",
			"/js/sse.js",
			"/js/dom.js",
			"/js/store.js",
			"/js/toast.js",
			"/js/views/overview.js",
			"/js/views/safety.js",
			"/js/views/mergeQueue.js",
			"/js/views/audit.js",
			"/js/views/modals.js"
	);

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-ui-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	private final HttpClient httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.build();

	@Test
	void staticAssetsServeCleanlyWithExpectedContentTypes() throws Exception {
		HttpResponse<String> indexRes = get("/");
		assertThat(indexRes.statusCode()).isEqualTo(200);
		assertThat(indexRes.headers().firstValue("Content-Type").orElse("")).contains("text/html");
		assertThat(indexRes.body()).contains("Arbiter Control Room");
		assertThat(indexRes.body()).contains("/js/app.js");
		assertThat(indexRes.body()).contains("/css/arbiter.css");

		HttpResponse<String> svgRes = get("/favicon.svg");
		assertThat(svgRes.statusCode()).isEqualTo(200);
		assertThat(svgRes.headers().firstValue("Content-Type").orElse("")).contains("svg");
		assertThat(svgRes.body()).contains("<svg");

		HttpResponse<String> cssRes = get("/css/arbiter.css");
		assertThat(cssRes.statusCode()).isEqualTo(200);
		assertThat(cssRes.headers().firstValue("Content-Type").orElse("")).contains("text/css");
		assertThat(cssRes.body()).contains("--bg-canvas");

		for (String jsPath : REQUIRED_JS_ASSETS) {
			HttpResponse<String> jsRes = get(jsPath);
			assertThat(jsRes.statusCode()).as("GET %s", jsPath).isEqualTo(200);
			String ct = jsRes.headers().firstValue("Content-Type").orElse("");
			assertThat(ct).as("Content-Type for %s", jsPath).contains("javascript");
			assertThat(jsRes.body()).isNotBlank();
		}
	}

	@Test
	void staticAssetsHaveZeroExternalCdnsAndZeroUnsafeDomSinks() throws Exception {
		Path staticRoot = Path.of("src", "main", "resources", "static");
		assertThat(Files.isDirectory(staticRoot)).isTrue();

		List<Path> files;
		try (Stream<Path> walk = Files.walk(staticRoot)) {
			files = walk.filter(Files::isRegularFile).toList();
		}
		assertThat(files.size()).isGreaterThanOrEqualTo(14);

		for (Path file : files) {
			String content = Files.readString(file, StandardCharsets.UTF_8);
			Matcher urlMatcher = EXTERNAL_URL_PATTERN.matcher(content);
			while (urlMatcher.find()) {
				String url = urlMatcher.group();
				assertThat(url)
						.as("External URL found in %s", file)
						.isEqualTo("http://www.w3.org/2000/svg");
			}

			if (file.toString().endsWith(".js")) {
				String codeOnly = content
						.replaceAll("/\\*[\\s\\S]*?\\*/", " ")
						.replaceAll("(?m)//.*$", " ");
				assertThat(codeOnly)
						.as("XSS DOM sink check in %s", file)
						.doesNotContain("innerHTML")
						.doesNotContain("outerHTML")
						.doesNotContain("insertAdjacentHTML")
						.doesNotContain("document.write");
			}
		}
	}

	@Test
	void liveSseStreamReceivesDemoEventsAndControlRoomApisRespond200() throws Exception {
		HttpRequest sseReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + port + "/api/events/stream"))
				.header("Accept", "text/event-stream")
				.GET()
				.build();

		HttpResponse<InputStream> sseResponse = httpClient.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
		assertThat(sseResponse.statusCode()).isEqualTo(200);
		assertThat(sseResponse.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

		BlockingQueue<String> lines = new LinkedBlockingQueue<>();
		try (InputStream bodyStream = sseResponse.body();
				BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
			Thread readerThread = Thread.ofVirtual().start(() -> {
				try {
					String line;
					while ((line = reader.readLine()) != null) {
						lines.offer(line);
					}
				} catch (Exception ignored) {
				}
			});

			// 1. Confirm initial SSE connected frame arrives
			StringBuilder initialFrames = new StringBuilder();
			assertThat(waitForContent(lines, initialFrames, "\"status\":\"LIVE\"", Duration.ofSeconds(10)))
					.as("Initial SSE connected frame: %s", initialFrames)
					.isTrue();
			assertThat(initialFrames.toString()).contains("event:connected");

			// 2. Trigger live merge bisection demo and assert real-time SSE frames stream through
			HttpResponse<String> demoStart = postJson("/api/demo/start?scenario=merge", Map.of());
			assertThat(demoStart.statusCode()).isEqualTo(201);

			StringBuilder liveFrames = new StringBuilder();
			assertThat(waitForContent(lines, liveFrames, "event:arbiter-event", Duration.ofSeconds(10)))
					.as("Live SSE arbiter-event frames: %s", liveFrames)
					.isTrue();
			assertThat(waitForContent(lines, liveFrames, "MERGE_RUN_COMPLETED", Duration.ofSeconds(10)))
					.as("Live SSE MERGE_RUN_COMPLETED frame: %s", liveFrames)
					.isTrue();

			// 3. Verify Control Room API contracts
			HttpResponse<String> metricsRes = get("/api/metrics");
			assertThat(metricsRes.statusCode()).isEqualTo(200);
			JsonNode metricsJson = objectMapper.readTree(metricsRes.body());
			assertThat(metricsJson.path("mergeQueueMetrics").path("totalBisectSteps").asInt()).isPositive();
			assertThat(metricsJson.path("agentScorecards").size()).isPositive();

			HttpResponse<String> runsRes = get("/api/merge-queue/runs?limit=15");
			assertThat(runsRes.statusCode()).isEqualTo(200);
			JsonNode runsJson = objectMapper.readTree(runsRes.body());
			assertThat(runsJson.isArray()).isTrue();
			assertThat(runsJson.size()).isPositive();
			assertThat(runsJson.get(0).path("bisectSteps").size()).isPositive();

			HttpResponse<String> auditVerifyRes = get("/api/audit/verify");
			assertThat(auditVerifyRes.statusCode()).isEqualTo(200);
			JsonNode verifyJson = objectMapper.readTree(auditVerifyRes.body());
			assertThat(verifyJson.path("valid").asBoolean()).isTrue();

			HttpResponse<String> reportRes = get("/api/reports/incident?format=markdown&limit=50");
			assertThat(reportRes.statusCode()).isEqualTo(200);
			assertThat(reportRes.headers().firstValue("Content-Type").orElse("")).contains("text/markdown");
			assertThat(reportRes.body()).contains("# Arbiter Incident & Telemetry Report");

			HttpResponse<String> mcpConfigRes = get("/api/mcp/config");
			assertThat(mcpConfigRes.statusCode()).isEqualTo(200);
			JsonNode mcpJson = objectMapper.readTree(mcpConfigRes.body());
			assertThat(mcpJson.path("mcpEndpoint").asText()).endsWith("/mcp");
			assertThat(mcpJson.has("claudeCode")).isTrue();

			// 4. Reset demo cleanly
			HttpResponse<String> resetRes = postJson("/api/demo/reset", Map.of());
			assertThat(resetRes.statusCode()).isEqualTo(200);

			bodyStream.close();
			readerThread.join(2000);
		}
	}

	private static boolean waitForContent(
			BlockingQueue<String> lines,
			StringBuilder buffer,
			String needle,
			Duration timeout
	) throws InterruptedException {
		if (buffer.toString().contains(needle)) {
			return true;
		}
		long deadlineNanos = System.nanoTime() + timeout.toNanos();
		while (System.nanoTime() < deadlineNanos) {
			long remainingMs = Math.max(10L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
			String line = lines.poll(Math.min(remainingMs, 250L), TimeUnit.MILLISECONDS);
			if (line != null) {
				buffer.append(line).append('\n');
				if (buffer.toString().contains(needle)) {
					return true;
				}
			}
		}
		return buffer.toString().contains(needle);
	}

	private HttpResponse<String> get(String path) throws Exception {
		HttpRequest req = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + port + path))
				.GET()
				.build();
		return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> postJson(String path, Object payload) throws Exception {
		String body = objectMapper.writeValueAsString(payload);
		HttpRequest req = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + port + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

}

package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.runner.ResolveConflictRequest;
import io.arbiter.semantic.SymbolGraphSnapshot;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PathCasingHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-casing.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private WorktreeWatcherService watcherService;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void mixedCaseNestedFilePathsPreserveExactCasingAcrossLeasesConflictsAndSymbols() throws Exception {
		Path repo = initMixedCaseRepo();
		AgentRecord agentA = createAgent("case-a", repo);
		AgentRecord agentB = createAgent("case-b", repo);
		try {
			Path authA = Path.of(agentA.worktreePath(), "src", "main", "AuthService.java");
			Path orderB = Path.of(agentB.worktreePath(), "src", "main", "OrderController.java");

			String authModified = Files.readString(authA, StandardCharsets.UTF_8)
					.replace(
							"    public boolean authenticate(String user, String pass) {",
							"    public boolean authenticate(String user, String pass, boolean mfaVerified) {")
					.replace(
							"        return user != null && !user.isBlank() && pass != null;",
							"        return mfaVerified && user != null && !user.isBlank() && pass != null;");
			Files.writeString(authA, authModified, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			String orderModified = Files.readString(orderB, StandardCharsets.UTF_8).replace(
					"        return \"created:\" + sku;",
					"        boolean ok = authService.authenticate(\"alice\", \"secret123\");\n        return ok ? \"created:\" + sku : \"denied\";");
			Files.writeString(orderB, orderModified, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<LeaseRecord> leases = objectMapper.readValue(
					get("/api/leases").body(), new TypeReference<List<LeaseRecord>>() {});
			assertThat(leases)
					.extracting(LeaseRecord::filePath)
					.containsExactlyInAnyOrder("src/main/AuthService.java", "src/main/OrderController.java");

			List<ConflictRecord> conflicts = objectMapper.readValue(
					get("/api/conflicts?status=OPEN&type=SIGNATURE_DRIFT").body(),
					new TypeReference<List<ConflictRecord>>() {});
			assertThat(conflicts).hasSize(1);
			ConflictRecord conflict = conflicts.getFirst();
			assertThat(conflict.filePath()).isEqualTo("src/main/AuthService.java");
			assertThat(conflict.relatedFilePath()).isEqualTo("src/main/OrderController.java");

			SymbolGraphSnapshot graph = objectMapper.readValue(
					get("/api/symbols").body(), SymbolGraphSnapshot.class);
			assertThat(graph.symbolLeases())
					.anyMatch(s -> s.filePath().equals("src/main/AuthService.java"));
			assertThat(graph.signatureChanges())
					.anyMatch(sc -> sc.filePath().equals("src/main/AuthService.java") && sc.previousParamCount() == 2);
			assertThat(graph.dependencyEdges())
					.anyMatch(edge -> edge.callerFilePath().equals("src/main/OrderController.java")
							&& edge.calleeFilePath().equals("src/main/AuthService.java"));

			HttpResponse<String> resolveResp = post(
					"/api/conflicts/" + conflict.conflictId() + "/resolve",
					objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER")));
			assertThat(resolveResp.statusCode()).isEqualTo(200);
			assertThat(Files.readString(orderB, StandardCharsets.UTF_8)).doesNotContain("authService.authenticate");
		} finally {
			deleteAgent("case-a");
			deleteAgent("case-b");
		}
	}

	private Path initMixedCaseRepo() throws Exception {
		Path repo = tempDir.resolve("mixed-case-repo");
		Path srcMain = repo.resolve("src").resolve("main");
		Files.createDirectories(srcMain);

		String authJava = String.join("\n",
				"package com.example;",
				"",
				"public class AuthService {",
				"    public boolean authenticate(String user, String pass) {",
				"        return user != null && !user.isBlank() && pass != null;",
				"    }",
				"}") + "\n";

		String orderJava = String.join("\n",
				"package com.example;",
				"",
				"public class OrderController {",
				"    private final AuthService authService = new AuthService();",
				"",
				"    public String createOrder(String sku) {",
				"        return \"created:\" + sku;",
				"    }",
				"}") + "\n";

		Files.writeString(srcMain.resolve("AuthService.java"), authJava, StandardCharsets.UTF_8);
		Files.writeString(srcMain.resolve("OrderController.java"), orderJava, StandardCharsets.UTF_8);

		runGit(repo, "init");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "arbiter@example.com");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "initial commit");
		return repo;
	}

	private AgentRecord createAgent(String agentId, Path repo) throws Exception {
		HttpResponse<String> resp = post(
				"/api/agents",
				objectMapper.writeValueAsString(new CreateAgentRequest(agentId, repo.toString(), null)));
		assertThat(resp.statusCode()).isEqualTo(201);
		return objectMapper.readValue(resp.body(), AgentRecord.class);
	}

	private void deleteAgent(String agentId) throws Exception {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + "/api/agents/" + agentId))
				.DELETE()
				.build();
		httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> get(String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + path))
				.GET()
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, String jsonBody) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(jsonBody))
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static void runGit(Path dir, String... args) throws Exception {
		List<String> cmd = new java.util.ArrayList<>();
		cmd.add("git");
		cmd.addAll(List.of(args));
		Process process = new ProcessBuilder(cmd)
				.directory(dir.toFile())
				.redirectErrorStream(true)
				.start();
		try (InputStream is = process.getInputStream()) {
			is.readAllBytes();
		}
		boolean finished = process.waitFor(10, TimeUnit.SECONDS);
		assertThat(finished).isTrue();
		assertThat(process.exitValue()).isZero();
	}
}

package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.runner.ConflictResolutionService.ResolutionResult;
import io.arbiter.runner.ResolveConflictRequest;
import io.arbiter.simulator.DemoSimulatorService.DemoStartResponse;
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
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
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
class SemanticConflictIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-semantic-it.db"));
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

	@AfterEach
	void cleanupDemoIfPresent() throws Exception {
		post("/api/demo/reset", "");
	}

	@Test
	void sameSymbolNonOverlappingEditsTriggerConflictAndAutoFreeze() throws Exception {
		Path repo = initSampleRepo("same-symbol-repo");
		AgentRecord agentA = createAgent("sem-a", repo);
		AgentRecord agentB = createAgent("sem-b", repo);
		try {
			Path fileA = Path.of(agentA.worktreePath(), "src", "AuthService.java");
			Path fileB = Path.of(agentB.worktreePath(), "src", "AuthService.java");

			String original = Files.readString(fileA, StandardCharsets.UTF_8);
			// Agent A edits top lines of authenticate (line 7)
			String editA = original.replace(
					"        String normalized = user == null ? \"\" : user.trim();",
					"        String normalized = user == null ? \"\" : user.strip().toLowerCase();");
			Files.writeString(fileA, editA, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			assertThat(getConflictsForRepo(repo, "OPEN", null)).isEmpty();

			// Agent B edits non-overlapping bottom lines of authenticate (line 13)
			String editB = original.replace(
					"        boolean ok = !normalized.isEmpty() && pass != null && pass.length() >= 8;",
					"        boolean ok = !normalized.isEmpty() && pass != null && pass.length() >= 12;");
			Files.writeString(fileB, editB, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<ConflictRecord> conflicts = getConflictsForRepo(repo, "OPEN", "SAME_SYMBOL");
			assertThat(conflicts).hasSize(1);
			ConflictRecord conflict = conflicts.getFirst();
			assertThat(conflict.conflictType()).isEqualTo("SAME_SYMBOL");
			assertThat(conflict.filePath()).isEqualToIgnoringCase("src/AuthService.java");
			assertThat(conflict.ownerAgentId()).isEqualTo("sem-a");
			assertThat(conflict.collidingAgentId()).isEqualTo("sem-b");
			assertThat(conflict.symbolName()).contains("authenticate");
			assertThat(conflict.ownerDiff()).isNotBlank();
			assertThat(conflict.collidingDiff()).isNotBlank();

			Map<String, AgentRecord> agents = listAgentsById();
			assertThat(agents.get("sem-a").status()).isEqualTo("ACTIVE");
			assertThat(agents.get("sem-b").status()).isEqualTo("FROZEN");
		} finally {
			deleteAgent("sem-a");
			deleteAgent("sem-b");
		}
	}

	@Test
	void signatureDriftDetectedAcrossFilesAndKeepOwnerResolvesWithoutReopening() throws Exception {
		Path repo = initSampleRepo("sig-drift-repo");
		AgentRecord agentA = createAgent("drift-a", repo);
		AgentRecord agentB = createAgent("drift-b", repo);
		try {
			Path authA = Path.of(agentA.worktreePath(), "src", "AuthService.java");
			Path orderB = Path.of(agentB.worktreePath(), "src", "OrderController.java");

			String authOriginal = Files.readString(authA, StandardCharsets.UTF_8);
			String authModified = authOriginal.replace(
					"    public boolean authenticate(String user, String pass) {",
					"    public boolean authenticate(String user, String pass, boolean mfaVerified) {")
					.replace(
							"        boolean ok = !normalized.isEmpty() && pass != null && pass.length() >= 8;",
							"        boolean ok = mfaVerified && !normalized.isEmpty() && pass != null && pass.length() >= 8;");
			Files.writeString(authA, authModified, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			assertThat(getConflictsForRepo(repo, "OPEN", null)).isEmpty();

			String orderOriginal = Files.readString(orderB, StandardCharsets.UTF_8);
			String orderModified = orderOriginal.replace(
					"        return \"created:\" + sku;",
					"        boolean ok = authService.authenticate(\"alice\", \"secret123\");\n        return ok ? \"created:\" + sku : \"denied\";");
			Files.writeString(orderB, orderModified, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<ConflictRecord> driftConflicts = getConflictsForRepo(repo, "OPEN", "SIGNATURE_DRIFT");
			assertThat(driftConflicts).hasSize(1);
			ConflictRecord conflict = driftConflicts.getFirst();
			assertThat(conflict.conflictType()).isEqualTo("SIGNATURE_DRIFT");
			assertThat(conflict.severity()).isEqualTo("CRITICAL");
			assertThat(conflict.filePath()).isEqualToIgnoringCase("src/AuthService.java");
			assertThat(conflict.relatedFilePath()).isEqualToIgnoringCase("src/OrderController.java");
			assertThat(conflict.ownerAgentId()).isEqualTo("drift-a");
			assertThat(conflict.collidingAgentId()).isEqualTo("drift-b");
			assertThat(conflict.symbolName()).contains("authenticate");
			assertThat(conflict.ownerDiff()).isNotBlank();
			assertThat(conflict.collidingDiff()).isNotBlank();

			Map<String, AgentRecord> agents = listAgentsById();
			assertThat(agents.get("drift-a").status()).isEqualTo("ACTIVE");
			assertThat(agents.get("drift-b").status()).isEqualTo("FROZEN");

			// Resolve with KEEP_OWNER: snapshots drift-b and rolls back OrderController.java
			HttpResponse<String> resolveResp = post(
					"/api/conflicts/" + conflict.conflictId() + "/resolve",
					objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER")));
			assertThat(resolveResp.statusCode()).isEqualTo(200);
			ResolutionResult resolution = objectMapper.readValue(resolveResp.body(), ResolutionResult.class);
			assertThat(resolution.conflict().status()).isEqualTo("RESOLVED");
			assertThat(resolution.snapshot()).isNotNull();
			assertThat(resolution.snapshot().agentId()).isEqualTo("drift-b");

			String orderAfterRollback = Files.readString(orderB, StandardCharsets.UTF_8);
			assertThat(orderAfterRollback).doesNotContain("authService.authenticate");

			// Subsequent scans must not reopen the resolved conflict
			watcherService.triggerScan();
			assertThat(getConflictsForRepo(repo, "OPEN", null)).isEmpty();
		} finally {
			deleteAgent("drift-a");
			deleteAgent("drift-b");
		}
	}

	@Test
	void negativeCasesDifferentMethodAndUpdatedArityDoNotConflict() throws Exception {
		Path repo = initSampleRepo("negative-repo");
		AgentRecord agentA = createAgent("neg-a", repo);
		AgentRecord agentB = createAgent("neg-b", repo);
		try {
			Path authA = Path.of(agentA.worktreePath(), "src", "AuthService.java");
			Path authB = Path.of(agentB.worktreePath(), "src", "AuthService.java");
			Path orderB = Path.of(agentB.worktreePath(), "src", "OrderController.java");

			// Agent A changes authenticate (2 -> 3 args)
			String authModifiedA = Files.readString(authA, StandardCharsets.UTF_8)
					.replace(
							"    public boolean authenticate(String user, String pass) {",
							"    public boolean authenticate(String user, String pass, boolean mfaVerified) {")
					.replace(
							"        boolean ok = !normalized.isEmpty() && pass != null && pass.length() >= 8;",
							"        boolean ok = mfaVerified && !normalized.isEmpty() && pass != null && pass.length() >= 8;");
			Files.writeString(authA, authModifiedA, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			// Agent B edits a DIFFERENT method (helperCheck) AND calls the NEW 3-arg authenticate
			String authModifiedB = Files.readString(authB, StandardCharsets.UTF_8).replace(
					"        return token != null && !token.isBlank();",
					"        return token != null && token.length() > 4;");
			Files.writeString(authB, authModifiedB, StandardCharsets.UTF_8);

			String orderModifiedB = Files.readString(orderB, StandardCharsets.UTF_8).replace(
					"        return \"created:\" + sku;",
					"        boolean ok = authService.authenticate(\"alice\", \"secret123\", true);\n        return ok ? \"created:\" + sku : \"denied\";");
			Files.writeString(orderB, orderModifiedB, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			assertThat(getConflictsForRepo(repo, "OPEN", null)).isEmpty();
			assertThat(listAgentsById().get("neg-b").status()).isEqualTo("ACTIVE");
		} finally {
			deleteAgent("neg-a");
			deleteAgent("neg-b");
		}
	}

	@Test
	void semanticDemoEndpointProducesSymbolGraphDriftConflictAndCleanReset() throws Exception {
		// Invalid query parameters should cleanly return 400
		assertThat(post("/api/demo/start?scenario=bogus", "").statusCode()).isEqualTo(400);
		assertThat(get("/api/conflicts?type=BOGUS").statusCode()).isEqualTo(400);

		HttpResponse<String> startResp = post("/api/demo/start?scenario=semantic", "");
		assertThat(startResp.statusCode()).isEqualTo(201);

		DemoStartResponse demo = objectMapper.readValue(startResp.body(), DemoStartResponse.class);
		Map<String, AgentRecord> byId = demo.agents().stream()
				.collect(Collectors.toMap(AgentRecord::agentId, Function.identity()));

		assertThat(byId.get("agent-gamma").status()).isEqualTo("COMPLETED");
		assertThat(byId.get("agent-alpha").status()).isEqualTo("ACTIVE");
		assertThat(byId.get("agent-beta").status()).isEqualTo("FROZEN");

		List<ConflictRecord> driftConflicts = getConflictsForRepo(demo.sandboxPath(), "OPEN", "SIGNATURE_DRIFT");
		assertThat(driftConflicts).hasSize(1);
		ConflictRecord conflict = driftConflicts.getFirst();
		assertThat(conflict.filePath()).isEqualToIgnoringCase("AuthService.java");
		assertThat(conflict.relatedFilePath()).isEqualToIgnoringCase("OrderController.java");
		assertThat(conflict.symbolName()).contains("authenticate");
		assertThat(conflict.ownerAgentId()).isEqualTo("agent-alpha");
		assertThat(conflict.collidingAgentId()).isEqualTo("agent-beta");

		HttpResponse<String> symbolsResp = get("/api/symbols");
		assertThat(symbolsResp.statusCode()).isEqualTo(200);
		SymbolGraphSnapshot graph = objectMapper.readValue(symbolsResp.body(), SymbolGraphSnapshot.class);
		assertThat(graph.symbolLeases()).isNotEmpty();
		assertThat(graph.signatureChanges())
				.anyMatch(change -> change.symbolName().contains("authenticate") && change.previousParamCount() == 2);
		assertThat(graph.dependencyEdges())
				.anyMatch(edge -> edge.callerFilePath().equalsIgnoreCase("OrderController.java")
						&& edge.calleeFilePath().equalsIgnoreCase("AuthService.java")
						&& edge.argCount() == 2);

		// Resolve with KEEP_OWNER
		HttpResponse<String> resolveResp = post(
				"/api/conflicts/" + conflict.conflictId() + "/resolve",
				objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER")));
		assertThat(resolveResp.statusCode()).isEqualTo(200);
		assertThat(getConflictsForRepo(demo.sandboxPath(), "OPEN", "SIGNATURE_DRIFT")).isEmpty();

		// Reset demo cleanly
		HttpResponse<String> resetResp = post("/api/demo/reset", "");
		assertThat(resetResp.statusCode()).isEqualTo(200);
		SymbolGraphSnapshot afterReset = objectMapper.readValue(get("/api/symbols").body(), SymbolGraphSnapshot.class);
		assertThat(afterReset.symbolLeases()).isEmpty();
		assertThat(afterReset.signatureChanges()).isEmpty();
		assertThat(afterReset.dependencyEdges()).isEmpty();
	}

	private Path initSampleRepo(String folderName) throws Exception {
		Path repo = tempDir.resolve(folderName);
		Path src = repo.resolve("src");
		Files.createDirectories(src);

		String authJava = String.join("\n",
				"package com.example;",
				"",
				"public class AuthService {",
				"    public boolean authenticate(String user, String pass) {",
				"        if (user == null) {",
				"            return false;",
				"        }",
				"        String normalized = user == null ? \"\" : user.trim();",
				"        String auditKey = normalized + \":login\";",
				"        if (auditKey.isBlank()) {",
				"            return false;",
				"        }",
				"        boolean ok = !normalized.isEmpty() && pass != null && pass.length() >= 8;",
				"        return ok;",
				"    }",
				"",
				"    public boolean helperCheck(String token) {",
				"        return token != null && !token.isBlank();",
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

		Files.writeString(src.resolve("AuthService.java"), authJava, StandardCharsets.UTF_8);
		Files.writeString(src.resolve("OrderController.java"), orderJava, StandardCharsets.UTF_8);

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

	private Map<String, AgentRecord> listAgentsById() throws Exception {
		List<AgentRecord> agents = objectMapper.readValue(
				get("/api/agents").body(), new TypeReference<List<AgentRecord>>() {});
		return agents.stream().collect(Collectors.toMap(AgentRecord::agentId, Function.identity()));
	}

	private List<ConflictRecord> getConflictsForRepo(Path repo, String status, String type) throws Exception {
		return getConflictsForRepo(repo.toString(), status, type);
	}

	private List<ConflictRecord> getConflictsForRepo(String repoPath, String status, String type) throws Exception {
		String normalizedRepo = repoPath.replace('\\', '/').toLowerCase();
		return getConflicts(status, type).stream()
				.filter(c -> c.repoPath() != null && c.repoPath().replace('\\', '/').equalsIgnoreCase(normalizedRepo))
				.toList();
	}

	private List<ConflictRecord> getConflicts(String status, String type) throws Exception {
		StringBuilder path = new StringBuilder("/api/conflicts");
		boolean hasQuery = false;
		if (status != null) {
			path.append("?status=").append(status);
			hasQuery = true;
		}
		if (type != null) {
			path.append(hasQuery ? "&" : "?").append("type=").append(type);
		}
		HttpResponse<String> resp = get(path.toString());
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<List<ConflictRecord>>() {});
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

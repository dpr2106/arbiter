package io.arbiter.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.events.ArbiterEvent;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.LeaseRecord;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.runner.ConflictResolutionService.ResolutionResult;
import io.arbiter.runner.LogRingBuffer.LogEntry;
import io.arbiter.runner.ResolveConflictRequest;
import io.arbiter.simulator.DemoSimulatorService.DemoStartResponse;
import io.arbiter.snapshot.SnapshotRecord;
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
class SimulatorAndResolutionIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-sim-test.db"));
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
	void cleanDemo() throws Exception {
		post("/api/demo/reset", "");
	}

	@Test
	void simulatorProducesDeterministicCollisionKeepOwnerSnapshotRestoreAndReset() throws Exception {
		HttpResponse<String> startResp = post("/api/demo/start", "");
		assertThat(startResp.statusCode()).isEqualTo(201);

		// Second start while active must return 409 Conflict.
		assertThat(post("/api/demo/start", "").statusCode()).isEqualTo(409);

		DemoStartResponse demo = objectMapper.readValue(startResp.body(), DemoStartResponse.class);
		Map<String, AgentRecord> byId = demo.agents().stream()
				.collect(Collectors.toMap(AgentRecord::agentId, Function.identity()));

		assertThat(byId.get("agent-gamma").status()).isEqualTo("COMPLETED");
		assertThat(byId.get("agent-alpha").status()).isEqualTo("ACTIVE");
		assertThat(byId.get("agent-beta").status()).isEqualTo("FROZEN");

		assertThat(demo.conflicts()).hasSize(1);
		ConflictRecord conflict = demo.conflicts().getFirst();
		assertThat(conflict.ownerAgentId()).isEqualTo("agent-alpha");
		assertThat(conflict.collidingAgentId()).isEqualTo("agent-beta");
		assertThat(conflict.ownerRange()).isEqualTo("10-25");
		assertThat(conflict.collidingRange()).isEqualTo("18-30");
		assertThat(conflict.ownerDiff()).isNotBlank();
		assertThat(conflict.collidingDiff()).isNotBlank();
		assertThat(conflict.status()).isEqualTo("OPEN");

		// Verify CONFLICT_DETECTED event with latencyMs >= 0 and non-empty agent logs.
		List<ArbiterEvent> events = objectMapper.readValue(
				get("/api/events?limit=50").body(),
				new TypeReference<>() {}
		);
		ArbiterEvent conflictEvent = events.stream()
				.filter(e -> "CONFLICT_DETECTED".equals(e.type()))
				.findFirst()
				.orElseThrow();
		assertThat(conflictEvent.latencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);

		for (String id : List.of("agent-alpha", "agent-beta", "agent-gamma")) {
			List<LogEntry> logs = objectMapper.readValue(
					get("/api/agents/" + id + "/logs?limit=50").body(),
					new TypeReference<>() {}
			);
			assertThat(logs).isNotEmpty();
		}

		// Resolve with KEEP_OWNER -> snapshot beta, rollback beta, keep beta FROZEN.
		HttpResponse<String> resolveResp = post(
				"/api/conflicts/" + conflict.conflictId() + "/resolve",
				objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER"))
		);
		assertThat(resolveResp.statusCode()).isEqualTo(200);
		ResolutionResult resolved = objectMapper.readValue(resolveResp.body(), ResolutionResult.class);
		assertThat(resolved.conflict().status()).isEqualTo("RESOLVED");
		assertThat(resolved.snapshot()).isNotNull();

		Path betaAuth = Path.of(byId.get("agent-beta").worktreePath()).resolve("AuthService.java");
		assertThat(Files.readString(betaAuth)).doesNotContain("[agent-beta]");

		// Re-resolving must return 409 Conflict.
		assertThat(post(
				"/api/conflicts/" + conflict.conflictId() + "/resolve",
				objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER"))
		).statusCode()).isEqualTo(409);

		// Restoring beta's snapshot brings back beta's discarded code.
		HttpResponse<String> restoreResp = post(
				"/api/agents/agent-beta/snapshots/" + resolved.snapshot().snapshotId() + "/restore",
				""
		);
		assertThat(restoreResp.statusCode()).isEqualTo(200);
		assertThat(Files.readString(betaAuth)).contains("[agent-beta]");

		// Resuming beta transitions it back to ACTIVE.
		HttpResponse<String> resumeResp = post("/api/agents/agent-beta/resume", "");
		assertThat(resumeResp.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readValue(resumeResp.body(), AgentRecord.class).status()).isEqualTo("ACTIVE");

		// Reset clears agents, leases, conflicts, snapshots, worktrees, and sandbox directory.
		assertThat(post("/api/demo/reset", "").statusCode()).isEqualTo(200);
		assertThat(objectMapper.readValue(get("/api/agents").body(), new TypeReference<List<AgentRecord>>() {}))
				.isEmpty();
		assertThat(objectMapper.readValue(get("/api/leases").body(), new TypeReference<List<LeaseRecord>>() {}))
				.isEmpty();
		assertThat(objectMapper.readValue(get("/api/conflicts").body(), new TypeReference<List<ConflictRecord>>() {}))
				.isEmpty();
		assertThat(Files.exists(tempDir.resolve("demo-sandbox"))).isFalse();
	}

	@Test
	void promoteCollidingAndMarkResolvedStrategiesWorkAsSpecified(@TempDir Path customRepo) throws Exception {
		Files.createDirectories(customRepo);
		runGit(customRepo, "init");
		runGit(customRepo, "config", "user.email", "res@arbiter.local");
		runGit(customRepo, "config", "user.name", "Resolution Test");
		Files.writeString(customRepo.resolve("Shared.java"), "line1\nline2\nline3\n");
		Files.writeString(customRepo.resolve("Second.java"), "a1\na2\na3\n");
		runGit(customRepo, "add", ".");
		runGit(customRepo, "commit", "-m", "chore: initial");

		AgentRecord owner = createAgent("res-owner", customRepo);
		AgentRecord collider = createAgent("res-collider", customRepo);

		// Collision 1 -> PROMOTE_COLLIDING
		Files.writeString(Path.of(owner.worktreePath()).resolve("Shared.java"), "owner-v1\nline2\nline3\n");
		watcherService.triggerScan();
		Files.writeString(Path.of(collider.worktreePath()).resolve("Shared.java"), "collider-v1\nline2\nline3\n");
		watcherService.triggerScan();

		List<ConflictRecord> open1 = objectMapper.readValue(
				get("/api/conflicts?status=OPEN").body(),
				new TypeReference<>() {}
		);
		assertThat(open1).hasSize(1);
		ConflictRecord c1 = open1.getFirst();

		HttpResponse<String> promoteResp = post(
				"/api/conflicts/" + c1.conflictId() + "/resolve",
				objectMapper.writeValueAsString(new ResolveConflictRequest("PROMOTE_COLLIDING"))
		);
		assertThat(promoteResp.statusCode()).isEqualTo(200);
		ResolutionResult promoteResult = objectMapper.readValue(promoteResp.body(), ResolutionResult.class);
		assertThat(promoteResult.conflict().status()).isEqualTo("RESOLVED");
		assertThat(promoteResult.snapshot().agentId()).isEqualTo("res-owner");
		assertThat(Files.readString(Path.of(owner.worktreePath()).resolve("Shared.java"))).startsWith("line1");

		List<AgentRecord> agentsAfterPromote = objectMapper.readValue(
				get("/api/agents").body(),
				new TypeReference<>() {}
		);
		Map<String, AgentRecord> byId = agentsAfterPromote.stream()
				.collect(Collectors.toMap(AgentRecord::agentId, Function.identity()));
		assertThat(byId.get("res-owner").status()).isEqualTo("FROZEN");
		assertThat(byId.get("res-collider").status()).isEqualTo("ACTIVE");

		// Resume res-owner so both agents can test MARK_RESOLVED on Second.java.
		assertThat(post("/api/agents/res-owner/resume", "").statusCode()).isEqualTo(200);

		Files.writeString(Path.of(owner.worktreePath()).resolve("Second.java"), "owner-2\na2\na3\n");
		watcherService.triggerScan();
		Files.writeString(Path.of(collider.worktreePath()).resolve("Second.java"), "collider-2\na2\na3\n");
		watcherService.triggerScan();

		List<ConflictRecord> open2 = objectMapper.readValue(
				get("/api/conflicts?status=OPEN").body(),
				new TypeReference<>() {}
		);
		assertThat(open2).hasSize(1);
		ConflictRecord c2 = open2.getFirst();

		HttpResponse<String> markResp = post(
				"/api/conflicts/" + c2.conflictId() + "/resolve",
				objectMapper.writeValueAsString(new ResolveConflictRequest("MARK_RESOLVED"))
		);
		assertThat(markResp.statusCode()).isEqualTo(200);

		// Neither worktree was rolled back, and unchanged diffs do not reopen on subsequent scans.
		assertThat(Files.readString(Path.of(owner.worktreePath()).resolve("Second.java"))).startsWith("owner-2");
		assertThat(Files.readString(Path.of(collider.worktreePath()).resolve("Second.java"))).startsWith("collider-2");
		assertThat(post("/api/agents/res-collider/resume", "").statusCode()).isEqualTo(200);
		watcherService.triggerScan();

		List<ConflictRecord> stillOpen = objectMapper.readValue(
				get("/api/conflicts?status=OPEN").body(),
				new TypeReference<>() {}
		);
		assertThat(stillOpen).isEmpty();

		assertThat(delete("/api/agents/res-owner").statusCode()).isEqualTo(204);
		assertThat(delete("/api/agents/res-collider").statusCode()).isEqualTo(204);
	}

	private AgentRecord createAgent(String agentId, Path repo) throws Exception {
		HttpResponse<String> response = post("/api/agents", objectMapper.writeValueAsString(
				new CreateAgentRequest(agentId, repo.toString(), null)
		));
		assertThat(response.statusCode()).isEqualTo(201);
		return objectMapper.readValue(response.body(), AgentRecord.class);
	}

	private HttpResponse<String> get(String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.GET()
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, String jsonBody) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (jsonBody != null && !jsonBody.isEmpty()) {
			builder.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(jsonBody));
		} else {
			builder.POST(HttpRequest.BodyPublishers.noBody());
		}
		return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> delete(String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.DELETE()
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static void runGit(Path repoDir, String... args) throws Exception {
		String[] command = new String[args.length + 1];
		command[0] = "git";
		System.arraycopy(args, 0, command, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(command);
		pb.directory(repoDir.toFile());
		pb.redirectErrorStream(true);
		Process process = pb.start();
		String output;
		try (InputStream is = process.getInputStream()) {
			output = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
		}
		boolean finished = process.waitFor(10, TimeUnit.SECONDS);
		if (!finished || process.exitValue() != 0) {
			throw new IllegalStateException("git failed: " + output);
		}
	}

}

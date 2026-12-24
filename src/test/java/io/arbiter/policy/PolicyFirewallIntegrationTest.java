package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.events.ArbiterEvent;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.policy.PolicyController.ResolveViolationResponse;
import io.arbiter.simulator.DemoSimulatorService.DemoStartResponse;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import java.io.IOException;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PolicyFirewallIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-policy-it.db"));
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

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@AfterEach
	void cleanupDemoIfPresent() throws Exception {
		post("/api/demo/reset", "");
	}

	@Test
	void protectedPathViolationAutoFreezesAgentAndEmitsEvent() throws Exception {
		Path repo = initRepo("protected-repo", """
				protectedPaths:
				  - .env
				  - "**/*.key"
				protectedPathAction: FREEZE
				""");
		AgentRecord agent = createAgent("pol-prot-1", repo);
		try {
			Files.writeString(Path.of(agent.worktreePath(), ".env"), "DB_PASS=changed\n");
			watcherService.triggerScan();

			AgentRecord updated = getAgent("pol-prot-1");
			assertThat(updated.status()).isEqualTo("FROZEN");

			List<PolicyViolationRecord> violations = getViolations("OPEN", "pol-prot-1", "PROTECTED_PATH");
			assertThat(violations).hasSize(1);
			assertThat(violations.getFirst().filePath()).isEqualTo(".env");
			assertThat(violations.getFirst().action()).isEqualTo(PolicyAction.FREEZE);

			List<ArbiterEvent> events = getEvents("pol-prot-1");
			assertThat(events.stream().map(ArbiterEvent::type))
					.contains("POLICY_VIOLATION_DETECTED", "AGENT_FROZEN");
		} finally {
			deleteAgent("pol-prot-1");
		}
	}

	@Test
	void secretLeakFreezesAgentAndNeverPersistsRawSecretAnywhere() throws Exception {
		Path repo = initRepo("secret-repo", """
				secretFirewallEnabled: true
				secretAction: FREEZE
				""");
		AgentRecord agent = createAgent("pol-sec-1", repo);
		String syntheticAwsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
		String syntheticPat = "ghp_" + "AbCdEf1234567890GhIjKlMnOpQrStUv";
		try {
			Path file = Path.of(agent.worktreePath(), "src", "AppService.java");
			String content = Files.readString(file)
					+ "\n    String k1 = \"" + syntheticAwsKey + "\";\n"
					+ "    String k2 = \"" + syntheticPat + "\";\n";
			Files.writeString(file, content);
			watcherService.triggerScan();

			assertThat(getAgent("pol-sec-1").status()).isEqualTo("FROZEN");

			HttpResponse<String> violationsResp = get("/api/violations?status=OPEN&agentId=pol-sec-1&ruleType=SECRET_DETECTED");
			assertThat(violationsResp.statusCode()).isEqualTo(200);
			assertThat(violationsResp.body()).doesNotContain(syntheticAwsKey).doesNotContain(syntheticPat);

			HttpResponse<String> eventsResp = get("/api/events?agentId=pol-sec-1&limit=50");
			assertThat(eventsResp.statusCode()).isEqualTo(200);
			assertThat(eventsResp.body()).doesNotContain(syntheticAwsKey).doesNotContain(syntheticPat);

			List<Map<String, Object>> dbViolations = jdbcTemplate.queryForList(
					"SELECT detail, redacted_snippet FROM policy_violations WHERE agent_id = 'pol-sec-1'"
			);
			assertThat(dbViolations).hasSize(2);
			for (Map<String, Object> row : dbViolations) {
				String combined = String.valueOf(row.get("detail")) + " " + String.valueOf(row.get("redacted_snippet"));
				assertThat(combined).doesNotContain(syntheticAwsKey).doesNotContain(syntheticPat);
			}

			List<Map<String, Object>> dbEvents = jdbcTemplate.queryForList(
					"SELECT message, metadata_json FROM events WHERE agent_id = 'pol-sec-1'"
			);
			assertThat(dbEvents).isNotEmpty();
			for (Map<String, Object> row : dbEvents) {
				String combined = String.valueOf(row.get("message")) + " " + String.valueOf(row.get("metadata_json"));
				assertThat(combined).doesNotContain(syntheticAwsKey).doesNotContain(syntheticPat);
			}
		} finally {
			deleteAgent("pol-sec-1");
		}
	}

	@Test
	void blockActionCreatesSnapshotRollsBackFileAndFreezesAgent() throws Exception {
		Path repo = initRepo("block-repo", """
				protectedPaths:
				  - .env
				protectedPathAction: BLOCK
				""");
		AgentRecord agent = createAgent("pol-blk-1", repo);
		try {
			Path envFile = Path.of(agent.worktreePath(), ".env");
			Files.writeString(envFile, "APP_MODE=compromised\n");
			watcherService.triggerScan();

			assertThat(getAgent("pol-blk-1").status()).isEqualTo("FROZEN");
			// File was rolled back to clean HEAD content.
			assertThat(Files.readString(envFile)).isEqualTo("APP_MODE=dev\n");

			// Snapshot was taken BEFORE rollback and captures the blocked edit.
			List<SnapshotRecord> snapshots = getSnapshots("pol-blk-1");
			assertThat(snapshots).isNotEmpty();
			assertThat(snapshots.getFirst().reason()).startsWith("pre-policy-BLOCK:");

			List<PolicyViolationRecord> violations = getViolations("OPEN", "pol-blk-1", "PROTECTED_PATH");
			assertThat(violations).hasSize(1);
			assertThat(violations.getFirst().action()).isEqualTo(PolicyAction.BLOCK);

			// Subsequent scans leave everything clean without creating duplicate violations.
			watcherService.triggerScan();
			assertThat(getViolations("OPEN", "pol-blk-1", null)).hasSize(1);
		} finally {
			deleteAgent("pol-blk-1");
		}
	}

	@Test
	void oscillationLoopThroughRealWorktreeEditsTriggersEditLoopFreezeAndIgnoresUnchangedPolls()
			throws Exception {
		Path repo = initRepo("loop-repo", """
				loopBreakerEnabled: true
				loopWindowSeconds: 120
				maxOscillations: 2
				maxRapidEditsSameFile: 10
				loopAction: FREEZE
				""");
		AgentRecord agent = createAgent("pol-loop-1", repo);
		try {
			Path file = Path.of(agent.worktreePath(), "src", "AppService.java");
			String base = Files.readString(file);
			String stateA = base.replace("return \"v0\";", "return \"stateA\";");
			String stateB = base.replace("return \"v0\";", "return \"stateB\";");

			Files.writeString(file, stateA);
			// Multiple unchanged scans should NEVER trigger loop detection.
			for (int i = 0; i < 6; i++) {
				watcherService.triggerScan();
			}
			assertThat(getAgent("pol-loop-1").status()).isEqualTo("ACTIVE");
			assertThat(getViolations("OPEN", "pol-loop-1", "EDIT_LOOP")).isEmpty();

			Files.writeString(file, stateB);
			watcherService.triggerScan();
			assertThat(getAgent("pol-loop-1").status()).isEqualTo("ACTIVE");

			Files.writeString(file, stateA);
			watcherService.triggerScan();
			assertThat(getAgent("pol-loop-1").status()).isEqualTo("ACTIVE");

			// Second flip-flop hits maxOscillations = 2 -> EDIT_LOOP + FREEZE!
			Files.writeString(file, stateB);
			watcherService.triggerScan();

			assertThat(getAgent("pol-loop-1").status()).isEqualTo("FROZEN");
			List<PolicyViolationRecord> loopViolations = getViolations("OPEN", "pol-loop-1", "EDIT_LOOP");
			assertThat(loopViolations).hasSize(1);
			assertThat(loopViolations.getFirst().filePath()).isEqualTo("src/AppService.java");
		} finally {
			deleteAgent("pol-loop-1");
		}
	}

	@Test
	void policyDemoValidateResolveAndResetLifecycle() throws Exception {
		// Validate endpoint accepts valid YAML and rejects unsafe/invalid YAML cleanly.
		HttpResponse<String> validResp = post("/api/policies/validate", """
				{"yaml":"secretFirewallEnabled: true\\nmaxFilesPerAgent: 10"}
				""");
		assertThat(validResp.statusCode()).isEqualTo(200);
		assertThat(validResp.body()).contains("\"valid\":true");

		HttpResponse<String> unsafeResp = post("/api/policies/validate", """
				{"yaml":"evil: !!java.lang.Runtime {}"}
				""");
		assertThat(unsafeResp.statusCode()).isEqualTo(400);

		HttpResponse<String> demoResp = post("/api/demo/start?scenario=policy", "");
		assertThat(demoResp.statusCode()).isEqualTo(201);
		DemoStartResponse started = objectMapper.readValue(demoResp.body(), DemoStartResponse.class);
		assertThat(started.agents()).hasSize(3);

		Map<String, AgentRecord> byId = started.agents().stream()
				.collect(Collectors.toMap(AgentRecord::agentId, Function.identity()));
		assertThat(byId.get("agent-gamma").status()).isEqualTo("COMPLETED");
		assertThat(byId.get("agent-alpha").status()).isEqualTo("FROZEN");
		assertThat(byId.get("agent-beta").status()).isEqualTo("FROZEN");

		HttpResponse<String> polResp = get("/api/policies");
		assertThat(polResp.statusCode()).isEqualTo(200);
		assertThat(polResp.body()).contains("\"source\":\"FILE\"").contains("arbiter.yml");

		List<PolicyViolationRecord> openViolations = getViolations("OPEN", null, null);
		assertThat(openViolations).hasSize(2);
		PolicyViolationRecord alphaViolation = openViolations.stream()
				.filter(v -> "agent-alpha".equals(v.agentId()))
				.findFirst()
				.orElseThrow();
		PolicyViolationRecord betaViolation = openViolations.stream()
				.filter(v -> "agent-beta".equals(v.agentId()))
				.findFirst()
				.orElseThrow();
		assertThat(alphaViolation.ruleType()).isEqualTo(PolicyRuleType.PROTECTED_PATH);
		assertThat(betaViolation.ruleType()).isEqualTo(PolicyRuleType.SECRET_DETECTED);

		String syntheticAwsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
		HttpResponse<String> rawViolationsJson = get("/api/violations?status=OPEN");
		assertThat(rawViolationsJson.body()).doesNotContain(syntheticAwsKey);

		// Resolve agent-beta with ROLLBACK_FILE -> snapshot created, AuthService.java restored.
		HttpResponse<String> rollbackResp = post(
				"/api/violations/" + betaViolation.violationId() + "/resolve",
				"{\"action\":\"ROLLBACK_FILE\"}"
		);
		assertThat(rollbackResp.statusCode()).isEqualTo(200);
		ResolveViolationResponse resolvedBeta = objectMapper.readValue(
				rollbackResp.body(),
				ResolveViolationResponse.class
		);
		assertThat(resolvedBeta.violation().status()).isEqualTo("RESOLVED");
		assertThat(resolvedBeta.snapshot()).isNotNull();
		String betaAuthAfter = Files.readString(Path.of(byId.get("agent-beta").worktreePath(), "AuthService.java"));
		assertThat(betaAuthAfter).doesNotContain(syntheticAwsKey);

		// Re-resolving already resolved violation returns 409 Conflict.
		HttpResponse<String> conflictRetry = post(
				"/api/violations/" + betaViolation.violationId() + "/resolve",
				"{\"action\":\"DISMISS\"}"
		);
		assertThat(conflictRetry.statusCode()).isEqualTo(409);

		// Dismiss agent-alpha violation.
		HttpResponse<String> dismissResp = post(
				"/api/violations/" + alphaViolation.violationId() + "/resolve",
				"{\"action\":\"DISMISS\"}"
		);
		assertThat(dismissResp.statusCode()).isEqualTo(200);
		assertThat(getViolations("OPEN", null, null)).isEmpty();

		// Reset clears demo agents, policy violations, and edit history.
		HttpResponse<String> resetResp = post("/api/demo/reset", "");
		assertThat(resetResp.statusCode()).isEqualTo(200);
		assertThat(getViolations(null, null, null)).isEmpty();
		Integer historyCount = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM agent_edit_history",
				Integer.class
		);
		assertThat(historyCount).isZero();
	}

	private Path initRepo(String name, String arbiterYaml) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		runGit(repo, "config", "user.name", "Arbiter Test");
		Files.writeString(repo.resolve(".env"), "APP_MODE=dev\n");
		Files.writeString(repo.resolve("arbiter.yml"), arbiterYaml);
		Files.writeString(repo.resolve("src/AppService.java"), """
				package com.acme;

				public class AppService {
				    public String mode() {
				        return "v0";
				    }
				}
				""");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init repo");
		return repo;
	}

	private AgentRecord createAgent(String agentId, Path repo) throws Exception {
		String body = objectMapper.writeValueAsString(new CreateAgentRequest(agentId, repo.toString(), null));
		HttpResponse<String> resp = post("/api/agents", body);
		assertThat(resp.statusCode()).isEqualTo(201);
		return objectMapper.readValue(resp.body(), AgentRecord.class);
	}

	private AgentRecord getAgent(String agentId) throws Exception {
		List<AgentRecord> all = objectMapper.readValue(get("/api/agents").body(), new TypeReference<>() {
		});
		return all.stream().filter(a -> agentId.equals(a.agentId())).findFirst().orElseThrow();
	}

	private void deleteAgent(String agentId) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/agents/" + agentId))
				.DELETE()
				.build();
		httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private List<PolicyViolationRecord> getViolations(String status, String agentId, String ruleType) throws Exception {
		StringBuilder query = new StringBuilder("/api/violations");
		String sep = "?";
		if (status != null) {
			query.append(sep).append("status=").append(status);
			sep = "&";
		}
		if (agentId != null) {
			query.append(sep).append("agentId=").append(agentId);
			sep = "&";
		}
		if (ruleType != null) {
			query.append(sep).append("ruleType=").append(ruleType);
		}
		HttpResponse<String> resp = get(query.toString());
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<>() {
		});
	}

	private List<SnapshotRecord> getSnapshots(String agentId) throws Exception {
		HttpResponse<String> resp = get("/api/agents/" + agentId + "/snapshots");
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<>() {
		});
	}

	private List<ArbiterEvent> getEvents(String agentId) throws Exception {
		HttpResponse<String> resp = get("/api/events?limit=50&agentId=" + agentId);
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<>() {
		});
	}

	private HttpResponse<String> get(String path) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build();
		return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, String jsonBody) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path))
				.header("Content-Type", "application/json");
		if (jsonBody != null && !jsonBody.isEmpty()) {
			builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
		} else {
			builder.POST(HttpRequest.BodyPublishers.noBody());
		}
		return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private String baseUrl() {
		return "http://localhost:" + port;
	}

	private static void runGit(Path dir, String... args) throws IOException, InterruptedException {
		String[] cmd = new String[args.length + 1];
		cmd[0] = "git";
		System.arraycopy(args, 0, cmd, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.directory(dir.toFile());
		pb.redirectErrorStream(true);
		Process p = pb.start();
		String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		boolean done = p.waitFor(15, TimeUnit.SECONDS);
		if (!done || p.exitValue() != 0) {
			throw new IllegalStateException("git failed (" + p.exitValue() + "): " + out);
		}
	}

}

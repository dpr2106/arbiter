package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.WorktreeWatcherService;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
class EditLoopBreakerHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-loop-hardening-it.db"));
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

	@Test
	void rollbackFileDoesNotCauseFalseOscillationOnResumeAndNextValidEdit() throws Exception {
		Path repo = initRepo("rollback-no-loop", """
				secretFirewallEnabled: true
				secretAction: FREEZE
				loopBreakerEnabled: true
				loopWindowSeconds: 120
				maxOscillations: 1
				maxRapidEditsSameFile: 8
				loopAction: FREEZE
				""");
		AgentRecord agent = createAgent("pol-lb-1", repo);
		try {
			Path svc = Path.of(agent.worktreePath(), "src", "Service.java");
			String cleanEditA = "class Service {\n    String ver() { return \"A\"; }\n}\n";
			String badSecretB = "class Service {\n    String key = \"" + "AKIA" + "9X7M4K2P8Q5R3T6W\";\n}\n";

			// Edit A cleanly.
			Files.writeString(svc, cleanEditA);
			watcherService.triggerScan();
			assertThat(getAgent("pol-lb-1").status()).isEqualTo("ACTIVE");

			// Edit B leaks secret -> frozen by SECRET_DETECTED.
			Files.writeString(svc, badSecretB);
			watcherService.triggerScan();
			assertThat(getAgent("pol-lb-1").status()).isEqualTo("FROZEN");

			List<PolicyViolationRecord> open = getViolations("OPEN", "pol-lb-1");
			assertThat(open).hasSize(1);
			assertThat(open.getFirst().ruleType()).isEqualTo(PolicyRuleType.SECRET_DETECTED);

			// User rolls back offending file via API and resumes agent.
			HttpResponse<String> rollbackResp = post(
					"/api/violations/" + open.getFirst().violationId() + "/resolve",
					"{\"action\":\"ROLLBACK_FILE\"}"
			);
			assertThat(rollbackResp.statusCode()).isEqualTo(200);
			assertThat(post("/api/agents/pol-lb-1/resume", "").statusCode()).isEqualTo("200".equals("200") ? 200 : 200);

			// Agent applies cleanEditA again -> MUST NOT falsely trigger EDIT_LOOP due to earlier rolled-back edit!
			Files.writeString(svc, cleanEditA);
			watcherService.triggerScan();
			assertThat(getAgent("pol-lb-1").status()).isEqualTo("ACTIVE");
			assertThat(getViolations("OPEN", "pol-lb-1")).isEmpty();
		} finally {
			deleteAgent("pol-lb-1");
		}
	}

	@Test
	void deletingTrackedFileCompletesCleanlyWithoutCrashingWatcherOrLoopBreaker() throws Exception {
		Path repo = initRepo("deleted-file-repo", """
				loopBreakerEnabled: true
				""");
		AgentRecord agent = createAgent("pol-del-1", repo);
		try {
			Files.delete(Path.of(agent.worktreePath(), "src", "Service.java"));
			watcherService.triggerScan();
			assertThat(getAgent("pol-del-1").status()).isEqualTo("ACTIVE");
			assertThat(getViolations("OPEN", "pol-del-1")).isEmpty();
		} finally {
			deleteAgent("pol-del-1");
		}
	}

	@Test
	void prunesExpiredRowsFromSqliteTableEvenAcrossDifferentFiles() {
		MutableClock clock = new MutableClock(Instant.parse("2026-12-24T15:00:00Z"));
		EditLoopBreaker loopBreaker = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.FREEZE,
				true, 30, 2, 8, PolicyAction.FREEZE
		);

		loopBreaker.recordAndEvaluate("agent-prune", "c:/prune-repo", "Old1.java", "H1", 2, config);
		loopBreaker.recordAndEvaluate("agent-prune", "c:/prune-repo", "Old2.java", "H2", 2, config);

		clock.advanceSeconds(45);
		// Editing a completely different file later should prune expired Old1/Old2 rows from SQLite too.
		loopBreaker.recordAndEvaluate("agent-prune", "c:/prune-repo", "Fresh.java", "H3", 2, config);

		Integer rowsLeft = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM agent_edit_history WHERE agent_id = 'agent-prune'",
				Integer.class
		);
		assertThat(rowsLeft).isEqualTo(1);
		loopBreaker.purgeAgent("agent-prune");
	}

	private Path initRepo(String name, String yaml) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		runGit(repo, "config", "user.name", "Arbiter Test");
		Files.writeString(repo.resolve("arbiter.yml"), yaml);
		Files.writeString(repo.resolve("src/Service.java"), "class Service {\n    String ver() { return \"v0\"; }\n}\n");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init");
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
		httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + "/api/agents/" + agentId)).DELETE().build(),
				HttpResponse.BodyHandlers.ofString()
		);
	}

	private List<PolicyViolationRecord> getViolations(String status, String agentId) throws Exception {
		HttpResponse<String> resp = get("/api/violations?status=" + status + "&agentId=" + agentId);
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<>() {
		});
	}

	private HttpResponse<String> get(String path) throws Exception {
		return httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
				HttpResponse.BodyHandlers.ofString()
		);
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

	private static final class MutableClock extends Clock {
		private final AtomicReference<Instant> current;

		private MutableClock(Instant initial) {
			this.current = new AtomicReference<>(initial);
		}

		void advanceSeconds(long seconds) {
			current.updateAndGet(t -> t.plusSeconds(seconds));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}
	}

}

package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.junit.jupiter.api.BeforeEach;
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
class LeaseAndConflictIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-lease-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private WorktreeWatcherService watcherService;

	private final HttpClient httpClient = HttpClient.newHttpClient();
	private Path sandboxRepo;

	@BeforeEach
	void setUp(@TempDir Path testTempDir) throws Exception {
		jdbcTemplate.update("DELETE FROM conflicts");
		jdbcTemplate.update("DELETE FROM leases");
		jdbcTemplate.update("DELETE FROM agents");

		sandboxRepo = testTempDir.resolve("sandbox-repo");
		Files.createDirectories(sandboxRepo);
		runGit(sandboxRepo, "init");
		runGit(sandboxRepo, "config", "user.email", "test@arbiter.local");
		runGit(sandboxRepo, "config", "user.name", "Arbiter Test");
		Files.writeString(sandboxRepo.resolve("README.md"), "line1\nline2\nline3\nline4\nline5\n");
		runGit(sandboxRepo, "add", ".");
		runGit(sandboxRepo, "commit", "-m", "chore: initial commit");
	}

	@Test
	void leaseCheckWatcherCollisionAndAgentDeleteCleanup() throws Exception {
		AgentRecord agent1 = createAgent("agent-1");
		AgentRecord agent2 = createAgent("agent-2");

		// Pre-flight lease check: non-overlapping allowed, overlapping returns 409 CONFLICT.
		HttpResponse<String> check1 = post("/api/leases/check", objectMapper.writeValueAsString(
				new LeaseCheckRequest("agent-1", sandboxRepo.toString(), "src/Api.java", 1, 10)
		));
		assertThat(check1.statusCode()).isEqualTo(200);
		LeaseCheckResponse allowed1 = objectMapper.readValue(check1.body(), LeaseCheckResponse.class);
		assertThat(allowed1.decision()).isEqualTo("ALLOWED");

		HttpResponse<String> check2 = post("/api/leases/check", objectMapper.writeValueAsString(
				new LeaseCheckRequest("agent-2", sandboxRepo.toString(), "src/Api.java", 20, 30)
		));
		assertThat(check2.statusCode()).isEqualTo(200);

		HttpResponse<String> overlap = post("/api/leases/check", objectMapper.writeValueAsString(
				new LeaseCheckRequest("agent-2", sandboxRepo.toString(), "src/Api.java", 5, 12)
		));
		assertThat(overlap.statusCode()).isEqualTo(409);
		LeaseCheckResponse conflictResp = objectMapper.readValue(overlap.body(), LeaseCheckResponse.class);
		assertThat(conflictResp.decision()).isEqualTo("CONFLICT");
		assertThat(conflictResp.conflict().ownerAgentId()).isEqualTo("agent-1");
		assertThat(conflictResp.conflict().ownerRange()).isEqualTo("1-10");

		// Real worktree edit in agent-1 followed by colliding edit in agent-2 detected by watcher.
		Files.writeString(Path.of(agent1.worktreePath()).resolve("README.md"),
				"agent-1-edit\nline2\nline3\nline4\nline5\n");
		watcherService.pollOnce();

		Files.writeString(Path.of(agent2.worktreePath()).resolve("README.md"),
				"agent-2-edit\nline2\nline3\nline4\nline5\n");
		watcherService.pollOnce();
		// Second poll on unchanged worktrees should not create duplicate OPEN conflict rows.
		watcherService.pollOnce();

		HttpResponse<String> conflictsResp = get("/api/conflicts?status=OPEN");
		assertThat(conflictsResp.statusCode()).isEqualTo(200);
		List<ConflictRecord> conflicts = objectMapper.readValue(conflictsResp.body(), new TypeReference<>() {});
		assertThat(conflicts).hasSize(1);
		assertThat(conflicts.getFirst().ownerAgentId()).isEqualTo("agent-1");
		assertThat(conflicts.getFirst().collidingAgentId()).isEqualTo("agent-2");
		assertThat(conflicts.getFirst().filePath()).isEqualTo("README.md");
		assertThat(conflicts.getFirst().status()).isEqualTo("OPEN");

		// Deleting both agents purges both SQLite and in-memory leases.
		assertThat(delete("/api/agents/agent-1").statusCode()).isEqualTo(204);
		assertThat(delete("/api/agents/agent-2").statusCode()).isEqualTo(204);

		HttpResponse<String> leasesAfterDelete = get("/api/leases");
		assertThat(leasesAfterDelete.statusCode()).isEqualTo(200);
		List<LeaseRecord> remainingLeases = objectMapper.readValue(leasesAfterDelete.body(), new TypeReference<>() {});
		assertThat(remainingLeases).isEmpty();
	}

	private AgentRecord createAgent(String agentId) throws Exception {
		HttpResponse<String> response = post("/api/agents", objectMapper.writeValueAsString(
				new CreateAgentRequest(agentId, sandboxRepo.toString(), null)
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
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(jsonBody))
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> delete(String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.DELETE()
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static String runGit(Path repoDir, String... args) throws Exception {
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
			throw new IllegalStateException("git command failed: " + String.join(" ", command) + " -> " + output);
		}
		return output;
	}

}

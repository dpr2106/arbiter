package io.arbiter.worktree;

import static org.assertj.core.api.Assertions.assertThat;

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
class AgentControllerIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-api-test.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	private final HttpClient httpClient = HttpClient.newHttpClient();
	private Path sandboxRepo;

	@BeforeEach
	void setUp(@TempDir Path testTempDir) throws Exception {
		jdbcTemplate.update("DELETE FROM agents");
		sandboxRepo = testTempDir.resolve("sandbox-repo");
		Files.createDirectories(sandboxRepo);
		runGit(sandboxRepo, "init");
		runGit(sandboxRepo, "config", "user.email", "test@arbiter.local");
		runGit(sandboxRepo, "config", "user.name", "Arbiter Test");
		Files.writeString(sandboxRepo.resolve("README.md"), "# Sandbox\n");
		Files.createDirectories(sandboxRepo.resolve("sub"));
		Files.writeString(sandboxRepo.resolve("sub").resolve("file.txt"), "hello\n");
		runGit(sandboxRepo, "add", ".");
		runGit(sandboxRepo, "commit", "-m", "chore: initial commit");
	}

	@Test
	void healthReportsJava25AndVirtualThread() throws Exception {
		HttpResponse<String> response = get("/api/health");
		assertThat(response.statusCode()).isEqualTo(200);

		Map<String, Object> body = objectMapper.readValue(response.body(), new TypeReference<>() {});
		assertThat(body.get("status")).isEqualTo("UP");
		assertThat(String.valueOf(body.get("javaVersion"))).startsWith("25");
		assertThat(body.get("virtualThread")).isEqualTo(true);
	}

	@Test
	void createListAndDeleteAgentWorktreeLifecycle() throws Exception {
		HttpResponse<String> initialList = get("/api/agents");
		assertThat(initialList.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readValue(initialList.body(), new TypeReference<List<AgentRecord>>() {})).isEmpty();

		// Pass a subdirectory inside the repo to verify canonical top-level root resolution.
		String payload1 = objectMapper.writeValueAsString(
				new CreateAgentRequest("agent-1", sandboxRepo.resolve("sub").toString(), null)
		);
		HttpResponse<String> create1 = post("/api/agents", payload1);
		assertThat(create1.statusCode()).isEqualTo(201);

		AgentRecord created1 = objectMapper.readValue(create1.body(), AgentRecord.class);
		assertThat(created1.agentId()).isEqualTo("agent-1");
		assertThat(created1.repoPath()).isEqualTo(sandboxRepo.toRealPath().toString());
		assertThat(created1.branchName()).isEqualTo("arbiter/agent-1");
		assertThat(created1.status()).isEqualTo("ACTIVE");
		assertThat(Path.of(created1.worktreePath())).isDirectory();
		assertThat(Path.of(created1.worktreePath()).startsWith(tempDir.resolve("worktrees").toAbsolutePath())).isTrue();
		assertThat(Files.exists(Path.of(created1.worktreePath()).resolve("README.md"))).isTrue();

		// Wait briefly so created_at timestamps are strictly ordered.
		Thread.sleep(15);

		String payload2 = objectMapper.writeValueAsString(
				new CreateAgentRequest("agent_2", sandboxRepo.toString(), "HEAD")
		);
		HttpResponse<String> create2 = post("/api/agents", payload2);
		assertThat(create2.statusCode()).isEqualTo(201);

		HttpResponse<String> listAfterCreate = get("/api/agents");
		assertThat(listAfterCreate.statusCode()).isEqualTo(200);
		List<AgentRecord> agents = objectMapper.readValue(listAfterCreate.body(), new TypeReference<>() {});
		assertThat(agents).extracting(AgentRecord::agentId).containsExactly("agent_2", "agent-1");

		// Delete agent-1 and verify worktree, branch, and SQLite row are removed.
		HttpResponse<String> delete1 = delete("/api/agents/agent-1");
		assertThat(delete1.statusCode()).isEqualTo(204);
		assertThat(Files.exists(Path.of(created1.worktreePath()))).isFalse();
		assertThat(runGit(sandboxRepo, "branch", "--list", "arbiter/agent-1")).isEmpty();

		HttpResponse<String> listAfterDelete = get("/api/agents");
		List<AgentRecord> remaining = objectMapper.readValue(listAfterDelete.body(), new TypeReference<>() {});
		assertThat(remaining).extracting(AgentRecord::agentId).containsExactly("agent_2");

		// Clean up second agent.
		assertThat(delete("/api/agents/agent_2").statusCode()).isEqualTo(204);
	}

	@Test
	void rejectsInvalidInputsWith400() throws Exception {
		String badId = objectMapper.writeValueAsString(
				new CreateAgentRequest("bad/id", sandboxRepo.toString(), null)
		);
		assertThat(post("/api/agents", badId).statusCode()).isEqualTo(400);

		String flagRef = objectMapper.writeValueAsString(
				new CreateAgentRequest("agent-flag", sandboxRepo.toString(), "--upload-pack=evil")
		);
		assertThat(post("/api/agents", flagRef).statusCode()).isEqualTo(400);

		String nonGitDir = objectMapper.writeValueAsString(
				new CreateAgentRequest("agent-nongit", tempDir.toString(), null)
		);
		assertThat(post("/api/agents", nonGitDir).statusCode()).isEqualTo(400);

		assertThat(delete("/api/agents/bad$id").statusCode()).isEqualTo(400);
	}

	@Test
	void returns404WhenDeletingUnknownAgentAnd409OnDuplicatesOrBranchConflict() throws Exception {
		assertThat(delete("/api/agents/missing-agent").statusCode()).isEqualTo(404);

		String payload = objectMapper.writeValueAsString(
				new CreateAgentRequest("dup-agent", sandboxRepo.toString(), null)
		);
		assertThat(post("/api/agents", payload).statusCode()).isEqualTo(201);
		assertThat(post("/api/agents", payload).statusCode()).isEqualTo(409);

		// Pre-existing branch conflict in repo.
		runGit(sandboxRepo, "branch", "arbiter/branch-exists");
		String conflictPayload = objectMapper.writeValueAsString(
				new CreateAgentRequest("branch-exists", sandboxRepo.toString(), null)
		);
		assertThat(post("/api/agents", conflictPayload).statusCode()).isEqualTo(409);

		assertThat(delete("/api/agents/dup-agent").statusCode()).isEqualTo(204);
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

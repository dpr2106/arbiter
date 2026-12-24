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
class LeasePathSecurityHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-sec.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void rejectsTraversalOutsideAbsolutePathsBlankAndInvalidRangesWith400WithoutPollutingLeases() throws Exception {
		Path repo = initRepo();
		AgentRecord agent = createAgent("sec-agent", repo);
		try {
			List<LeaseCheckRequest> invalidRequests = List.of(
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "../../etc/passwd", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "..\\outside.txt", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "src/../../outside.txt", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "C:\\Windows\\win.ini", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "C:outside.txt", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "/etc/passwd", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "\\\\server\\share\\secret.txt", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), repo.resolve("..\\outside.txt").toString(), 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "   ", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "", 1, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "src/App.java", 0, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "src/App.java", -3, 5),
					new LeaseCheckRequest(agent.agentId(), repo.toString(), "src/App.java", 10, 5)
			);

			for (LeaseCheckRequest req : invalidRequests) {
				HttpResponse<String> resp = post("/api/leases/check", objectMapper.writeValueAsString(req));
				assertThat(resp.statusCode())
						.withFailMessage("Expected 400 for request %s but got %d (%s)", req, resp.statusCode(), resp.body())
						.isEqualTo(400);
			}

			List<LeaseRecord> leases = objectMapper.readValue(
					get("/api/leases").body(), new TypeReference<List<LeaseRecord>>() {});
			assertThat(leases).isEmpty();
		} finally {
			deleteAgent(agent.agentId());
		}
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("sec-repo");
		Files.createDirectories(repo.resolve("src"));
		Files.writeString(repo.resolve("src").resolve("App.java"), "class App {}\n", StandardCharsets.UTF_8);
		runGit(repo, "init");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "arbiter@example.com");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init");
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

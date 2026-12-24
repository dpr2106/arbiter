package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.semantic.SemanticConflictAnalyzer;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import java.io.IOException;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DismissedViolationSuppressionHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-dismiss-it.db"));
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
	private PolicyViolationRegistry violationRegistry;

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private LeaseRegistry leaseRegistry;

	@Autowired
	private SemanticConflictAnalyzer semanticConflictAnalyzer;

	@Autowired
	private PolicyEnforcementService policyEnforcementService;

	@Autowired
	private ApplicationEventPublisher eventPublisher;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void dismissedViolationDoesNotReopenOnResumeRescanOrRestartButNewViolationStillTriggers() throws Exception {
		Path repo = tempDir.resolve("dismiss-repo");
		Files.createDirectories(repo);
		runGit(repo, "init");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		runGit(repo, "config", "user.name", "Arbiter Test");
		Files.writeString(repo.resolve(".env"), "MODE=dev\n");
		Files.writeString(repo.resolve("pom.xml"), "<project/>\n");
		Files.writeString(repo.resolve("arbiter.yml"), """
				protectedPaths:
				  - .env
				  - pom.xml
				protectedPathAction: FREEZE
				""");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init");

		String body = objectMapper.writeValueAsString(new CreateAgentRequest("pol-dis-1", repo.toString(), null));
		HttpResponse<String> created = post("/api/agents", body);
		assertThat(created.statusCode()).isEqualTo(201);
		AgentRecord agent = objectMapper.readValue(created.body(), AgentRecord.class);

		try {
			Files.writeString(Path.of(agent.worktreePath(), ".env"), "MODE=override\n");
			watcherService.triggerScan();
			assertThat(getAgent("pol-dis-1").status()).isEqualTo("FROZEN");

			List<PolicyViolationRecord> open = getViolations("OPEN", "pol-dis-1");
			assertThat(open).hasSize(1);
			String violationId = open.getFirst().violationId();

			// Dismiss via API, then resume agent while .env edit remains on disk.
			HttpResponse<String> dismissResp = post(
					"/api/violations/" + violationId + "/resolve",
					"{\"action\":\"DISMISS\"}"
			);
			assertThat(dismissResp.statusCode()).isEqualTo(200);
			assertThat(post("/api/agents/pol-dis-1/resume", "").statusCode()).isEqualTo(200);
			assertThat(getAgent("pol-dis-1").status()).isEqualTo("ACTIVE");

			// Watcher rescan (and simulated restart hydration + fresh watcher) must NOT reopen dismissed violation.
			watcherService.resyncAgent("pol-dis-1");
			assertThat(getViolations("OPEN", "pol-dis-1")).isEmpty();
			assertThat(getAgent("pol-dis-1").status()).isEqualTo("ACTIVE");

			violationRegistry.hydrateFromDatabase();
			WorktreeWatcherService restartedWatcher = new WorktreeWatcherService(
					gitWorktreeService,
					leaseRegistry,
					semanticConflictAnalyzer,
					policyEnforcementService,
					eventPublisher,
					2000L,
					false
			);
			restartedWatcher.triggerScan();
			assertThat(getViolations("OPEN", "pol-dis-1")).isEmpty();
			assertThat(getAgent("pol-dis-1").status()).isEqualTo("ACTIVE");

			// A NEW distinct violation (editing pom.xml) must still trigger and freeze cleanly.
			Files.writeString(Path.of(agent.worktreePath(), "pom.xml"), "<project><name>changed</name></project>\n");
			restartedWatcher.triggerScan();
			List<PolicyViolationRecord> newOpen = getViolations("OPEN", "pol-dis-1");
			assertThat(newOpen).hasSize(1);
			assertThat(newOpen.getFirst().filePath()).isEqualTo("pom.xml");
			assertThat(getAgent("pol-dis-1").status()).isEqualTo("FROZEN");
		} finally {
			HttpRequest del = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/agents/pol-dis-1"))
					.DELETE()
					.build();
			httpClient.send(del, HttpResponse.BodyHandlers.ofString());
		}
	}

	private AgentRecord getAgent(String agentId) throws Exception {
		List<AgentRecord> all = objectMapper.readValue(get("/api/agents").body(), new TypeReference<>() {
		});
		return all.stream().filter(a -> agentId.equals(a.agentId())).findFirst().orElseThrow();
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

}

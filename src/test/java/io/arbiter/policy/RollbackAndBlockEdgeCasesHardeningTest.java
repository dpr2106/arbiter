package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.policy.PolicyController.ResolveViolationResponse;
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
class RollbackAndBlockEdgeCasesHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-rollback-it.db"));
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
	void rollbackFileReturns400OnRepoLevelDiffBudgetWithoutFilePath() throws Exception {
		Path repo = initRepo("budget-null-file", """
				maxFilesPerAgent: 1
				diffBudgetAction: FREEZE
				""");
		AgentRecord agent = createAgent("pol-bud-1", repo);
		try {
			Path srcDir = Path.of(agent.worktreePath(), "src");
			Files.createDirectories(srcDir);
			Files.writeString(srcDir.resolve("One.java"), "class One {}\n");
			Files.writeString(srcDir.resolve("Two.java"), "class Two {}\n");
			watcherService.triggerScan();

			List<PolicyViolationRecord> open = getViolations("OPEN", "pol-bud-1");
			PolicyViolationRecord repoBudget = open.stream()
					.filter(v -> v.ruleType() == PolicyRuleType.DIFF_BUDGET && v.filePath() == null)
					.findFirst()
					.orElseThrow();

			HttpResponse<String> resp = post(
					"/api/violations/" + repoBudget.violationId() + "/resolve",
					"{\"action\":\"ROLLBACK_FILE\"}"
			);
			assertThat(resp.statusCode()).isEqualTo(400);
			assertThat(resp.body()).containsIgnoringCase("file");
			assertThat(getViolations("OPEN", "pol-bud-1")).hasSize(1);
		} finally {
			deleteAgent("pol-bud-1");
		}
	}

	@Test
	void blockUnstagesAndDeletesStagedNewSecretFileLeavingCleanGitStatus() throws Exception {
		Path repo = initRepo("staged-secret-repo", """
				protectedPaths:
				  - "*.env"
				  - ".env"
				protectedPathAction: BLOCK
				secretFirewallEnabled: true
				secretAction: BLOCK
				""");
		AgentRecord agent = createAgent("pol-stg-1", repo);
		try {
			Path wt = Path.of(agent.worktreePath());
			Path leaked = wt.resolve("leaked.env");
			String key = "AKIA" + "9X7M4K2P8Q5R3T6W";
			Files.writeString(leaked, "KEY=" + key + "\n");
			runGit(wt, "add", "leaked.env");

			watcherService.triggerScan();

			assertThat(Files.exists(leaked)).isFalse();
			String gitStatus = runGitOutput(wt, "status", "--porcelain", "-uall");
			assertThat(gitStatus.trim()).isEmpty();
			assertThat(getAgent("pol-stg-1").status()).isEqualTo("FROZEN");
		} finally {
			deleteAgent("pol-stg-1");
		}
	}

	@Test
	void rollbackFileHandlesPathsWithSpacesAndUtf8() throws Exception {
		Path repo = initRepo("space-utf8-repo", """
				protectedPaths:
				  - "src/*"
				protectedPathAction: FREEZE
				""");
		Path weird = repo.resolve("src").resolve("User Config café.java");
		Files.writeString(weird, "class Config { int v = 1; }\n", StandardCharsets.UTF_8);
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "add spaced utf8 file");

		AgentRecord agent = createAgent("pol-spc-1", repo);
		try {
			Path wtFile = Path.of(agent.worktreePath(), "src", "User Config café.java");
			Files.writeString(wtFile, "class Config { int v = 999; }\n", StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<PolicyViolationRecord> open = getViolations("OPEN", "pol-spc-1");
			assertThat(open).hasSize(1);

			HttpResponse<String> resp = post(
					"/api/violations/" + open.getFirst().violationId() + "/resolve",
					"{\"action\":\"ROLLBACK_FILE\"}"
			);
			assertThat(resp.statusCode()).isEqualTo(200);
			ResolveViolationResponse resolved = objectMapper.readValue(resp.body(), ResolveViolationResponse.class);
			assertThat(resolved.snapshot()).isNotNull();
			assertThat(resolved.violation().status()).isEqualTo("RESOLVED");
			assertThat(Files.readString(wtFile, StandardCharsets.UTF_8)).isEqualTo("class Config { int v = 1; }\n");
		} finally {
			deleteAgent("pol-spc-1");
		}
	}

	private Path initRepo(String name, String yaml) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		runGit(repo, "config", "user.name", "Arbiter Test");
		Files.writeString(repo.resolve("arbiter.yml"), yaml);
		Files.writeString(repo.resolve("README.md"), "# repo\n");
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
		runGitOutput(dir, args);
	}

	private static String runGitOutput(Path dir, String... args) throws IOException, InterruptedException {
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
		return out;
	}

}

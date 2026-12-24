package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.runner.ResolveConflictRequest;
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
class GitPathEdgeCasesHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-git-edge.db"));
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
	void spacesUnicodeLeadingDashRenameAndDeleteWorkCleanlyThroughWatcherAndRollback() throws Exception {
		Path repo = initEdgeCaseRepo();
		AgentRecord agentA = createAgent("edge-a", repo);
		AgentRecord agentB = createAgent("edge-b", repo);
		AgentRecord agentC = createAgent("edge-c", repo);
		try {
			// 1. Filenames with spaces and leading dashes: collision + KEEP_OWNER rollback
			Path spaceA = Path.of(agentA.worktreePath(), "src", "User Auth.java");
			Path spaceB = Path.of(agentB.worktreePath(), "src", "User Auth.java");
			Files.writeString(spaceA, Files.readString(spaceA, StandardCharsets.UTF_8)
					.replace("return user != null;", "return user != null && !user.isBlank();"), StandardCharsets.UTF_8);

			Path dashA = Path.of(agentA.worktreePath(), "-weird.java");
			Path dashB = Path.of(agentB.worktreePath(), "-weird.java");
			Files.writeString(dashA, Files.readString(dashA, StandardCharsets.UTF_8)
					.replace("return 1;", "return 2;"), StandardCharsets.UTF_8);

			// 2. Unicode filename edit in agentA (untracked new file)
			Path unicodeA = Path.of(agentA.worktreePath(), "src", "CaféService.java");
			Files.writeString(unicodeA, "public class CaféService {\n    int ok() { return 1; }\n}\n",
					StandardCharsets.UTF_8);

			watcherService.triggerScan();

			List<LeaseRecord> leasesA = getLeases().stream()
					.filter(l -> l.agentId().equals("edge-a"))
					.toList();
			assertThat(leasesA)
					.extracting(LeaseRecord::filePath)
					.containsExactlyInAnyOrder("src/User Auth.java", "-weird.java", "src/CaféService.java");

			// Agent B edits colliding lines in "src/User Auth.java" and "-weird.java"
			Files.writeString(spaceB, Files.readString(spaceB, StandardCharsets.UTF_8)
					.replace("return user != null;", "return user != null && user.length() > 1;"), StandardCharsets.UTF_8);
			Files.writeString(dashB, Files.readString(dashB, StandardCharsets.UTF_8)
					.replace("return 1;", "return 3;"), StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<ConflictRecord> openConflicts = getOpenConflictsForRepo(repo);
			assertThat(openConflicts).hasSize(2);
			assertThat(openConflicts)
					.extracting(ConflictRecord::filePath)
					.containsExactlyInAnyOrder("src/User Auth.java", "-weird.java");

			for (ConflictRecord conflict : openConflicts) {
				HttpResponse<String> resolveResp = post(
						"/api/conflicts/" + conflict.conflictId() + "/resolve",
						objectMapper.writeValueAsString(new ResolveConflictRequest("KEEP_OWNER")));
				assertThat(resolveResp.statusCode()).isEqualTo(200);
			}
			assertThat(Files.readString(spaceB, StandardCharsets.UTF_8)).contains("return user != null;");
			assertThat(Files.readString(dashB, StandardCharsets.UTF_8)).contains("return 1;");

			// 3. Renamed file (git mv) and deleted file in agentC (must not crash watcher or analyzer)
			Path wtC = Path.of(agentC.worktreePath());
			runGit(wtC, "mv", "src/Old Name.java", "src/New Name.java");
			Files.deleteIfExists(wtC.resolve("src").resolve("ToDelete.java"));
			watcherService.triggerScan();

			List<LeaseRecord> leasesC = getLeases().stream()
					.filter(l -> l.agentId().equals("edge-c"))
					.toList();
			assertThat(leasesC).extracting(LeaseRecord::filePath)
					.contains("src/New Name.java", "src/ToDelete.java");
		} finally {
			deleteAgent("edge-a");
			deleteAgent("edge-b");
			deleteAgent("edge-c");
		}
	}

	private Path initEdgeCaseRepo() throws Exception {
		Path repo = tempDir.resolve("edge-case-repo");
		Path src = repo.resolve("src");
		Files.createDirectories(src);

		Files.writeString(src.resolve("User Auth.java"),
				"public class UserAuth {\n    public boolean check(String user) {\n        return user != null;\n    }\n}\n",
				StandardCharsets.UTF_8);
		Files.writeString(repo.resolve("-weird.java"),
				"public class Weird {\n    public int val() {\n        return 1;\n    }\n}\n",
				StandardCharsets.UTF_8);
		Files.writeString(src.resolve("Old Name.java"),
				"public class OldName {\n    public void run() {}\n}\n",
				StandardCharsets.UTF_8);
		Files.writeString(src.resolve("ToDelete.java"),
				"public class ToDelete {\n    public void bye() {}\n}\n",
				StandardCharsets.UTF_8);

		runGit(repo, "init");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "arbiter@example.com");
		runGit(repo, "add", "--", ".");
		runGit(repo, "commit", "-m", "initial edge files");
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

	private List<LeaseRecord> getLeases() throws Exception {
		HttpResponse<String> resp = get("/api/leases");
		assertThat(resp.statusCode()).isEqualTo(200);
		return objectMapper.readValue(resp.body(), new TypeReference<List<LeaseRecord>>() {});
	}

	private List<ConflictRecord> getOpenConflictsForRepo(Path repo) throws Exception {
		String normRepo = repo.toString().replace('\\', '/');
		HttpResponse<String> resp = get("/api/conflicts?status=OPEN");
		assertThat(resp.statusCode()).isEqualTo(200);
		List<ConflictRecord> all = objectMapper.readValue(resp.body(), new TypeReference<List<ConflictRecord>>() {});
		return all.stream()
				.filter(c -> c.repoPath() != null && c.repoPath().replace('\\', '/').equalsIgnoreCase(normRepo))
				.toList();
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

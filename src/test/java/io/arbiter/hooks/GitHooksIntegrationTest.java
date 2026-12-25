package io.arbiter.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.hooks.GitHookInstallerService.HookInstallResult;
import io.arbiter.hooks.GitHookInstallerService.HookStatusResponse;
import io.arbiter.hooks.GitHookInstallerService.HookUninstallResult;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GitHooksIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-hooks-it.db"));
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
	void installsIdempotentlyChainsBackupResolvesWorktreesAndUninstallsCleanly() throws Exception {
		Path repo = initRepo("install-chain-repo");
		Path hooksDir = repo.resolve(".git").resolve("hooks");
		Files.createDirectories(hooksDir);
		Path customPreCommit = hooksDir.resolve("pre-commit");
		String customScript = "#!/bin/sh\necho custom-hook-ran >> \""
				+ repo.resolve("custom-hook.log").toString().replace('\\', '/') + "\"\n";
		Files.writeString(customPreCommit, customScript, StandardCharsets.UTF_8);

		// First install backs up custom pre-commit and writes LF-only managed hooks.
		HttpResponse<String> installResp = post("/api/hooks/install", objectMapper.writeValueAsString(Map.of(
				"repoPath", repo.toString(),
				"daemonUrl", baseUrl()
		)));
		assertThat(installResp.statusCode()).isEqualTo(200);
		HookInstallResult installed = objectMapper.readValue(installResp.body(), HookInstallResult.class);
		assertThat(installed.hooks()).hasSize(2);

		Path backupPreCommit = hooksDir.resolve("pre-commit.arbiter-backup");
		assertThat(Files.exists(backupPreCommit)).isTrue();
		assertThat(Files.readString(backupPreCommit, StandardCharsets.UTF_8)).isEqualTo(customScript);

		byte[] managedBytes = Files.readAllBytes(customPreCommit);
		String managedText = new String(managedBytes, StandardCharsets.UTF_8);
		assertThat(managedText).contains(GitHookInstallerService.MANAGED_MARKER);
		assertThat(managedText).doesNotContain("\r\n");

		// Re-install is idempotent and NEVER overwrites .arbiter-backup.
		HttpResponse<String> reinstallResp = post("/api/hooks/install", objectMapper.writeValueAsString(Map.of(
				"repoPath", repo.toString(),
				"daemonUrl", baseUrl()
		)));
		assertThat(reinstallResp.statusCode()).isEqualTo(200);
		assertThat(Files.readString(backupPreCommit, StandardCharsets.UTF_8)).isEqualTo(customScript);

		// Status reflects installed + managed + hasBackup.
		HttpResponse<String> statusResp = get("/api/hooks/status?repoPath="
				+ java.net.URLEncoder.encode(repo.toString(), StandardCharsets.UTF_8));
		assertThat(statusResp.statusCode()).isEqualTo(200);
		HookStatusResponse status = objectMapper.readValue(statusResp.body(), HookStatusResponse.class);
		assertThat(status.configuredDaemonUrl()).isEqualTo(baseUrl());
		assertThat(status.hooks()).anySatisfy(h -> {
			assertThat(h.hook()).isEqualTo("pre-commit");
			assertThat(h.installed()).isTrue();
			assertThat(h.managedByArbiter()).isTrue();
			assertThat(h.hasBackup()).isTrue();
		});

		// Reject unsafe daemonUrl with shell metacharacters (400).
		HttpResponse<String> badUrlResp = post("/api/hooks/install", objectMapper.writeValueAsString(Map.of(
				"repoPath", repo.toString(),
				"daemonUrl", "http://127.0.0.1:8080;rm -rf /"
		)));
		assertThat(badUrlResp.statusCode()).isEqualTo(400);

		// Linked Git worktree resolves repo's real common hooks directory cleanly.
		AgentRecord agent = createAgent("hook-wt-agent", repo);
		try {
			HttpResponse<String> wtInstallResp = post("/api/hooks/install", objectMapper.writeValueAsString(Map.of(
					"repoPath", agent.worktreePath(),
					"daemonUrl", baseUrl()
			)));
			assertThat(wtInstallResp.statusCode()).isEqualTo(200);
			HookInstallResult wtResult = objectMapper.readValue(wtInstallResp.body(), HookInstallResult.class);
			assertThat(Path.of(wtResult.hooksDir()).normalize()).isEqualTo(hooksDir.toAbsolutePath().normalize());
		} finally {
			deleteAgent("hook-wt-agent");
		}

		// Uninstall removes managed hooks and restores original pre-commit from .arbiter-backup.
		HttpResponse<String> uninstallResp = post("/api/hooks/uninstall", objectMapper.writeValueAsString(Map.of(
				"repoPath", repo.toString()
		)));
		assertThat(uninstallResp.statusCode()).isEqualTo(200);
		HookUninstallResult uninstalled = objectMapper.readValue(uninstallResp.body(), HookUninstallResult.class);
		assertThat(uninstalled.removedHooks()).containsExactlyInAnyOrder("pre-commit", "pre-push");
		assertThat(uninstalled.restoredBackups()).containsExactly("pre-commit");
		assertThat(Files.exists(backupPreCommit)).isFalse();
		assertThat(Files.readString(customPreCommit, StandardCharsets.UTF_8)).isEqualTo(customScript);
	}

	@Test
	void evaluatesStagedProtectedPathAndSecretsWithoutLeakingRawSecret() throws Exception {
		Path repo = initRepo("eval-repo");
		String syntheticKey = "AKIA" + "9X7M4K2P8Q5R3T6W";

		// 1. Staged .env -> blocked
		Files.writeString(repo.resolve(".env"), "APP_MODE=prod\n");
		runGit(repo, "add", ".env");
		HttpResponse<String> envResp = post("/api/hooks/evaluate", objectMapper.writeValueAsString(Map.of(
				"stage", "PRE_COMMIT",
				"repoPath", repo.toString()
		)));
		assertThat(envResp.statusCode()).isEqualTo(200);
		HookEvaluationResult envResult = objectMapper.readValue(envResp.body(), HookEvaluationResult.class);
		assertThat(envResult.allowed()).isFalse();
		assertThat(envResult.exitCode()).isEqualTo(1);
		assertThat(envResult.blockingReasons()).anyMatch(r -> r.contains("PROTECTED_PATH"));
		runGit(repo, "reset", "HEAD", "--", ".env");
		Files.writeString(repo.resolve(".env"), "APP_MODE=dev\n");

		// 2. Staged synthetic AWS key -> blocked and strictly redacted
		Path appFile = repo.resolve("src").resolve("App.java");
		Files.writeString(appFile, "class App { String k = \"" + syntheticKey + "\"; }\n");
		runGit(repo, "add", "src/App.java");
		HttpResponse<String> secResp = post("/api/hooks/evaluate", objectMapper.writeValueAsString(Map.of(
				"stage", "PRE_COMMIT",
				"repoPath", repo.toString()
		)));
		assertThat(secResp.statusCode()).isEqualTo(200);
		assertThat(secResp.body()).doesNotContain(syntheticKey);
		HookEvaluationResult secResult = objectMapper.readValue(secResp.body(), HookEvaluationResult.class);
		assertThat(secResult.allowed()).isFalse();
		assertThat(secResult.exitCode()).isEqualTo(1);
		assertThat(secResult.blockingReasons()).anyMatch(r -> r.contains("SECRET_DETECTED"));

		// 3. Clean Java edit -> allowed
		Files.writeString(appFile, "class App { int version() { return 2; } }\n");
		runGit(repo, "add", "src/App.java");
		HttpResponse<String> cleanResp = post("/api/hooks/evaluate", objectMapper.writeValueAsString(Map.of(
				"stage", "PRE_COMMIT",
				"repoPath", repo.toString()
		)));
		assertThat(cleanResp.statusCode()).isEqualTo(200);
		HookEvaluationResult cleanResult = objectMapper.readValue(cleanResp.body(), HookEvaluationResult.class);
		assertThat(cleanResult.allowed()).isTrue();
		assertThat(cleanResult.exitCode()).isZero();

		// 4. Invalid stage -> 400 Bad Request
		HttpResponse<String> badStageResp = post("/api/hooks/evaluate", objectMapper.writeValueAsString(Map.of(
				"stage", "BOGUS_STAGE",
				"repoPath", repo.toString()
		)));
		assertThat(badStageResp.statusCode()).isEqualTo(400);
	}

	@Test
	void realGitCommitBlocksStagedSecretAndAllowsCleanCommitWhileChainingBackupHook() throws Exception {
		Path repo = initRepo("real-git-commit-repo");
		Path hooksDir = repo.resolve(".git").resolve("hooks");
		Files.createDirectories(hooksDir);
		Path markerFile = repo.resolve("backup-hook-ran.txt");
		Files.writeString(
				hooksDir.resolve("pre-commit"),
				"#!/bin/sh\nprintf 'chained' > \"" + markerFile.toString().replace('\\', '/') + "\"\n",
				StandardCharsets.UTF_8
		);

		HttpResponse<String> installResp = post("/api/hooks/install", objectMapper.writeValueAsString(Map.of(
				"repoPath", repo.toString(),
				"daemonUrl", baseUrl(),
				"hooks", List.of("pre-commit"),
				"failOpen", false
		)));
		assertThat(installResp.statusCode()).isEqualTo(200);

		String headBefore = runGitRaw(repo, "rev-parse", "HEAD").output().trim();

		// Stage a synthetic secret and execute real `git commit` -> MUST fail and keep HEAD unchanged.
		String syntheticKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
		Path appFile = repo.resolve("src").resolve("App.java");
		Files.writeString(appFile, "class App { String aws = \"" + syntheticKey + "\"; }\n");
		runGit(repo, "add", "src/App.java");

		GitExecResult blockedCommit = runGitRaw(repo, "commit", "-m", "test leak");
		assertThat(blockedCommit.exitCode()).isNotZero();
		assertThat(blockedCommit.output()).contains("Blocked pre-commit");
		assertThat(runGitRaw(repo, "rev-parse", "HEAD").output().trim()).isEqualTo(headBefore);
		assertThat(Files.exists(markerFile)).isFalse();

		// Fix code, re-stage, execute real `git commit` -> MUST succeed AND run chained backup hook!
		Files.writeString(appFile, "class App { String ok() { return \"clean\"; } }\n");
		runGit(repo, "add", "src/App.java");

		GitExecResult cleanCommit = runGitRaw(repo, "commit", "-m", "clean commit");
		assertThat(cleanCommit.exitCode()).as("git commit output: %s", cleanCommit.output()).isZero();
		assertThat(runGitRaw(repo, "rev-parse", "HEAD").output().trim()).isNotEqualTo(headBefore);
		assertThat(Files.readString(markerFile, StandardCharsets.UTF_8)).isEqualTo("chained");
	}

	@Test
	void mcpEndpointEnforcesLocalhostOriginValidation() throws Exception {
		String pingBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

		// Missing Origin -> 200 OK
		HttpResponse<String> noOrigin = post("/mcp", pingBody);
		assertThat(noOrigin.statusCode()).isEqualTo(200);

		// Localhost Origin variants -> 200 OK
		for (String allowedOrigin : List.of(
				"http://localhost:8080",
				"https://127.0.0.1:3000",
				"http://[::1]:5173"
		)) {
			HttpResponse<String> ok = postWithOrigin("/mcp", pingBody, allowedOrigin);
			assertThat(ok.statusCode()).as("Expected 200 for Origin %s", allowedOrigin).isEqualTo(200);
		}

		// Untrusted Origin -> 403 Forbidden with JSON-RPC error payload
		for (String evilOrigin : List.of(
				"https://evil.example",
				"http://localhost.evil.com",
				"null"
		)) {
			HttpResponse<String> rejected = postWithOrigin("/mcp", pingBody, evilOrigin);
			assertThat(rejected.statusCode()).as("Expected 403 for Origin %s", evilOrigin).isEqualTo(403);
			JsonNode errNode = objectMapper.readTree(rejected.body());
			assertThat(errNode.path("error").path("code").asInt()).isEqualTo(-32600);
			assertThat(errNode.path("error").path("message").asText()).contains("Invalid Origin header");
		}
	}

	private Path initRepo(String name) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		runGit(repo, "config", "user.name", "Arbiter Test");
		Files.writeString(repo.resolve(".env"), "APP_MODE=dev\n");
		Files.writeString(repo.resolve("arbiter.yml"), """
				protectedPaths:
				  - .env
				protectedPathAction: FREEZE
				secretFirewallEnabled: true
				secretAction: FREEZE
				""");
		Files.writeString(repo.resolve("src/App.java"), "class App { int version() { return 1; } }\n");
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

	private void deleteAgent(String agentId) throws Exception {
		httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + "/api/agents/" + agentId)).DELETE().build(),
				HttpResponse.BodyHandlers.ofString()
		);
	}

	private HttpResponse<String> get(String path) throws Exception {
		return httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
				HttpResponse.BodyHandlers.ofString()
		);
	}

	private HttpResponse<String> post(String path, String jsonBody) throws Exception {
		return httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + path))
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
						.build(),
				HttpResponse.BodyHandlers.ofString()
		);
	}

	private HttpResponse<String> postWithOrigin(String path, String jsonBody, String origin) throws Exception {
		return httpClient.send(
				HttpRequest.newBuilder(URI.create(baseUrl() + path))
						.header("Content-Type", "application/json")
						.header("Origin", origin)
						.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
						.build(),
				HttpResponse.BodyHandlers.ofString()
		);
	}

	private String baseUrl() {
		return "http://127.0.0.1:" + port;
	}

	private static void runGit(Path dir, String... args) throws IOException, InterruptedException {
		GitExecResult res = runGitRaw(dir, args);
		if (res.exitCode() != 0) {
			throw new IllegalStateException("git failed (" + res.exitCode() + "): " + res.output());
		}
	}

	private static GitExecResult runGitRaw(Path dir, String... args) throws IOException, InterruptedException {
		String[] cmd = new String[args.length + 1];
		cmd[0] = "git";
		System.arraycopy(args, 0, cmd, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.directory(dir.toFile());
		pb.redirectErrorStream(true);
		Process p = pb.start();
		String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		boolean done = p.waitFor(20, TimeUnit.SECONDS);
		if (!done) {
			p.destroyForcibly();
			throw new IllegalStateException("git timed out");
		}
		return new GitExecResult(p.exitValue(), out);
	}

	private record GitExecResult(int exitCode, String output) {
	}

}

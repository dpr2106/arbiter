package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class CoreCliCommandsTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private record RecordedRequest(String method, String pathAndQuery, String body) {
	}

	private record CliResult(int exitCode, String stdout, String stderr) {
	}

	@Test
	void statusInitAgentsConflictsViolationsAndHooksInteractCleanlyWithHttpApi(@TempDir Path tempDir)
			throws Exception {
		List<RecordedRequest> recorded = new CopyOnWriteArrayList<>();
		Path repoDir = tempDir.resolve("sample-repo");
		Files.createDirectories(repoDir);

		HttpServer server = startStubServer(recorded, repoDir.toString());
		String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
		try {
			// 1. status (table + json)
			CliResult statusTable = execCli(baseUrl, "status");
			assertThat(statusTable.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(statusTable.stdout()).contains("Arbiter Control-Plane Status").contains("[UP]").contains("[VALID]");

			CliResult statusJson = execCli(baseUrl, "--json", "status", "--repo", repoDir.toString());
			assertThat(statusJson.exitCode()).isEqualTo(CliExitCodes.OK);
			JsonNode statusNode = MAPPER.readTree(statusJson.stdout());
			assertThat(statusNode.path("health").path("status").asText()).isEqualTo("UP");
			assertThat(statusNode.path("auditVerification").path("valid").asBoolean()).isTrue();

			// 2. init creates starter arbiter.yml, refuses overwrite without --force, overwrites + installs hooks with --force --install-hooks
			CliResult initFirst = execCli(baseUrl, "init", "--repo", repoDir.toString());
			assertThat(initFirst.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(Files.exists(repoDir.resolve("arbiter.yml"))).isTrue();
			assertThat(Files.readString(repoDir.resolve("arbiter.yml"))).contains("mergeQueue:");

			CliResult initConflict = execCli(baseUrl, "init", "--repo", repoDir.toString());
			assertThat(initConflict.exitCode()).isEqualTo(CliExitCodes.ERROR);
			assertThat(initConflict.stderr()).contains("already exists");

			CliResult initForceHooks = execCli(baseUrl, "init", "--repo", repoDir.toString(), "--force", "--install-hooks");
			assertThat(initForceHooks.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> {
				assertThat(r.method()).isEqualTo("POST");
				assertThat(r.pathAndQuery()).isEqualTo("/api/hooks/install");
				assertThat(r.body()).contains(baseUrl);
			});

			// 3. agents list/create/freeze/resume/complete
			CliResult agentsList = execCli(baseUrl, "agents", "list", "--repo", repoDir.toString());
			assertThat(agentsList.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(agentsList.stdout()).contains("agent-1").contains("[ACTIVE]");

			CliResult agentCreate = execCli(baseUrl, "agents", "create", "--id", "agent-2", "--repo", repoDir.toString(), "--base", "main");
			assertThat(agentCreate.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> {
				assertThat(r.method()).isEqualTo("POST");
				assertThat(r.pathAndQuery()).isEqualTo("/api/agents");
				assertThat(r.body()).contains("\"agentId\":\"agent-2\"").contains("\"baseRef\":\"main\"");
			});

			assertThat(execCli(baseUrl, "agents", "freeze", "agent-2", "--reason", "manual").exitCode())
					.isEqualTo(CliExitCodes.OK);
			assertThat(execCli(baseUrl, "agents", "resume", "agent-2").exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(execCli(baseUrl, "agents", "complete", "agent-2").exitCode()).isEqualTo(CliExitCodes.OK);

			// 4. conflicts list & resolve
			CliResult conflictsList = execCli(baseUrl, "conflicts", "list", "--status", "OPEN");
			assertThat(conflictsList.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(conflictsList.stdout()).contains("c-1").contains("SAME_SYMBOL");

			CliResult conflictResolve = execCli(baseUrl, "conflicts", "resolve", "c-1", "--strategy", "KEEP_OWNER");
			assertThat(conflictResolve.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> {
				assertThat(r.pathAndQuery()).isEqualTo("/api/conflicts/c-1/resolve");
				assertThat(r.body()).contains("\"strategy\":\"KEEP_OWNER\"");
			});

			// 5. violations list, dismiss, rollback
			CliResult violationsList = execCli(baseUrl, "violations", "list", "--agent", "agent-2", "--status", "OPEN");
			assertThat(violationsList.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(violationsList.stdout()).contains("v-1").contains("PROTECTED_PATH");

			assertThat(execCli(baseUrl, "violations", "dismiss", "v-1", "--reason", "approved").exitCode())
					.isEqualTo(CliExitCodes.OK);
			assertThat(execCli(baseUrl, "violations", "rollback", "v-1").exitCode())
					.isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> {
				assertThat(r.pathAndQuery()).isEqualTo("/api/violations/v-1/resolve");
				assertThat(r.body()).contains("\"action\":\"ROLLBACK_FILE\"");
			});

			// 6. hooks install, status, uninstall
			assertThat(execCli(baseUrl, "hooks", "install", "--repo", repoDir.toString(), "--fail-open").exitCode())
					.isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> {
				assertThat(r.pathAndQuery()).isEqualTo("/api/hooks/install");
				assertThat(r.body()).contains("\"failOpen\":true");
			});

			CliResult hookStatus = execCli(baseUrl, "hooks", "status", "--repo", repoDir.toString());
			assertThat(hookStatus.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(hookStatus.stdout()).contains("pre-commit").contains("pre-push");

			assertThat(execCli(baseUrl, "hooks", "uninstall", "--repo", repoDir.toString()).exitCode())
					.isEqualTo(CliExitCodes.OK);
			assertThat(recorded).anySatisfy(r -> assertThat(r.pathAndQuery()).isEqualTo("/api/hooks/uninstall"));

			// 7. Missing required args -> exit code 2 (USAGE)
			CliResult usageErr = execCli(baseUrl, "agents", "create", "--id", "only-id");
			assertThat(usageErr.exitCode()).isEqualTo(CliExitCodes.USAGE);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void daemonUnreachableReturnsExitCode3WithHelpfulHint() throws Exception {
		int unusedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			unusedPort = socket.getLocalPort();
		}
		CliResult result = execCli("http://127.0.0.1:" + unusedPort, "status");
		assertThat(result.exitCode()).isEqualTo(CliExitCodes.UNREACHABLE);
		assertThat(result.stderr()).contains("Cannot reach Arbiter daemon");
	}

	private static CliResult execCli(String baseUrl, String... commandArgs) {
		String[] fullArgs = new String[commandArgs.length + 3];
		fullArgs[0] = "--url";
		fullArgs[1] = baseUrl;
		fullArgs[2] = "--no-color";
		System.arraycopy(commandArgs, 0, fullArgs, 3, commandArgs.length);

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int code = ArbiterCli.createDefault().run(
				fullArgs,
				new PrintStream(out, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8)
		);
		return new CliResult(
				code,
				out.toString(StandardCharsets.UTF_8),
				err.toString(StandardCharsets.UTF_8)
		);
	}

	private static HttpServer startStubServer(List<RecordedRequest> recorded, String repoPath) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		String escapedRepo = repoPath.replace("\\", "\\\\");
		server.createContext("/", exchange -> {
			String method = exchange.getRequestMethod();
			String pathAndQuery = exchange.getRequestURI().getRawPath()
					+ (exchange.getRequestURI().getRawQuery() != null
					? "?" + exchange.getRequestURI().getRawQuery() : "");
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			recorded.add(new RecordedRequest(method, pathAndQuery, body));

			String path = exchange.getRequestURI().getPath();
			int status = 200;
			String respJson;
			if ("/api/health".equals(path)) {
				respJson = "{\"status\":\"UP\",\"javaVersion\":\"25.0.2\",\"virtualThread\":true}";
			} else if ("/api/metrics".equals(path)) {
				respJson = """
						{"generatedAt":"2026-12-25T00:00:00Z","repoKey":null,
						"activeAgents":1,"frozenAgents":0,"completedAgents":1,
						"openLineConflicts":0,"openSemanticConflicts":1,
						"policyMetrics":{"totalViolations":1,"openViolations":1,"secretsBlocked":0,"protectedPathsBlocked":1,"diffBudgetsBlocked":0,"loopBreakerTriggers":0,"autoFreezes":1},
						"mergeQueueMetrics":{"totalRuns":1,"totalMergedBranches":2,"totalBlamedBranches":0,"interactionFailuresCaught":0,"totalBisectSteps":1,"queuedNow":0},
						"agentScorecards":[]}""";
			} else if ("/api/audit/verify".equals(path)) {
				respJson = "{\"valid\":true,\"totalEntries\":5,\"verifiedEntries\":5,\"headHash\":\"abcdef1234567890\",\"firstBrokenSeqId\":null,\"failureReason\":null}";
			} else if ("/api/agents".equals(path) && "GET".equals(method)) {
				respJson = "[{\"agentId\":\"agent-1\",\"repoPath\":\"" + escapedRepo + "\",\"branchName\":\"arbiter/agent-1\",\"worktreePath\":\"/wt/agent-1\",\"status\":\"ACTIVE\",\"createdAt\":\"2026-12-25T00:00:00Z\"}]";
			} else if ("/api/agents".equals(path) && "POST".equals(method)) {
				status = 201;
				respJson = "{\"agentId\":\"agent-2\",\"repoPath\":\"" + escapedRepo + "\",\"branchName\":\"arbiter/agent-2\",\"worktreePath\":\"/wt/agent-2\",\"status\":\"ACTIVE\",\"createdAt\":\"2026-12-25T00:00:00Z\"}";
			} else if (path.startsWith("/api/agents/") && path.endsWith("/freeze")) {
				respJson = "{\"agentId\":\"agent-2\",\"status\":\"FROZEN\"}";
			} else if (path.startsWith("/api/agents/") && path.endsWith("/resume")) {
				respJson = "{\"agentId\":\"agent-2\",\"status\":\"ACTIVE\"}";
			} else if (path.startsWith("/api/agents/") && path.endsWith("/complete")) {
				respJson = "{\"agentId\":\"agent-2\",\"status\":\"COMPLETED\"}";
			} else if ("/api/conflicts".equals(path)) {
				respJson = "[{\"conflictId\":\"c-1\",\"repoPath\":\"" + escapedRepo + "\",\"filePath\":\"src/Auth.java\",\"ownerAgentId\":\"agent-1\",\"collidingAgentId\":\"agent-2\",\"conflictType\":\"SAME_SYMBOL\",\"symbolName\":\"Auth.login\",\"severity\":\"HIGH\",\"status\":\"OPEN\"}]";
			} else if (path.startsWith("/api/conflicts/") && path.endsWith("/resolve")) {
				respJson = "{\"conflict\":{\"conflictId\":\"c-1\",\"status\":\"RESOLVED\"}}";
			} else if ("/api/violations".equals(path)) {
				respJson = "[{\"violationId\":\"v-1\",\"agentId\":\"agent-2\",\"repoPath\":\"" + escapedRepo + "\",\"filePath\":\".env\",\"ruleType\":\"PROTECTED_PATH\",\"action\":\"FREEZE\",\"status\":\"OPEN\",\"detail\":\"Protected path modified\"}]";
			} else if (path.startsWith("/api/violations/") && path.endsWith("/resolve")) {
				respJson = "{\"violation\":{\"violationId\":\"v-1\",\"status\":\"DISMISSED\"}}";
			} else if ("/api/hooks/install".equals(path)) {
				respJson = "{\"repoPath\":\"" + escapedRepo + "\",\"hooksDir\":\"/repo/.git/hooks\",\"daemonUrl\":\"http://127.0.0.1:8080\",\"failOpen\":false,\"hooks\":[{\"hook\":\"pre-commit\",\"installed\":true,\"managedByArbiter\":true,\"hasBackup\":false,\"daemonUrl\":\"http://127.0.0.1:8080\"}]}";
			} else if ("/api/hooks/status".equals(path)) {
				respJson = "{\"repoPath\":\"" + escapedRepo + "\",\"hooksDir\":\"/repo/.git/hooks\",\"configuredDaemonUrl\":\"http://127.0.0.1:8080\",\"hooks\":[{\"hook\":\"pre-commit\",\"installed\":true,\"managedByArbiter\":true,\"hasBackup\":false,\"daemonUrl\":\"http://127.0.0.1:8080\"},{\"hook\":\"pre-push\",\"installed\":true,\"managedByArbiter\":true,\"hasBackup\":false,\"daemonUrl\":\"http://127.0.0.1:8080\"}]}";
			} else if ("/api/hooks/uninstall".equals(path)) {
				respJson = "{\"repoPath\":\"" + escapedRepo + "\",\"hooksDir\":\"/repo/.git/hooks\",\"removedHooks\":[\"pre-commit\",\"pre-push\"],\"restoredBackups\":[]}";
			} else {
				respJson = "{}";
			}

			byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		return server;
	}

}

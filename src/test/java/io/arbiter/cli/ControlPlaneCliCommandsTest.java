package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ControlPlaneCliCommandsTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private record RecordedCall(String method, String pathAndQuery, String body) {
	}

	private record CliResult(int exitCode, String stdout, String stderr) {
	}

	@Test
	void mergePreflightAuditVerifyMetricsReportMcpAndDemoBehaveAccurately(@TempDir Path tempDir)
			throws Exception {
		List<RecordedCall> calls = new CopyOnWriteArrayList<>();
		AtomicBoolean preflightClean = new AtomicBoolean(true);
		AtomicBoolean auditValid = new AtomicBoolean(true);

		Path repoDir = tempDir.resolve("mq-repo");
		Files.createDirectories(repoDir);

		HttpServer server = startStubServer(calls, repoDir.toString(), preflightClean, auditValid);
		String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
		try {
			// 1. merge preflight -> 0 when mergeable, 1 when conflicting
			CliResult preOk = execCli(baseUrl, "merge", "preflight", "--repo", repoDir.toString(), "--branch", "arbiter/a");
			assertThat(preOk.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(preOk.stdout()).contains("[PASS]");

			preflightClean.set(false);
			CliResult preConflict = execCli(baseUrl, "merge", "preflight", "--repo", repoDir.toString(), "--branch", "arbiter/b");
			assertThat(preConflict.exitCode()).isEqualTo(CliExitCodes.ERROR);
			assertThat(preConflict.stdout()).contains("[CONFLICT]").contains("src/App.java");

			// 2. merge enqueue, list, cancel, run, runs, run-detail
			assertThat(execCli(baseUrl, "merge", "enqueue", "--repo", repoDir.toString(),
					"--agent", "agent-a", "--branch", "arbiter/a").exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(execCli(baseUrl, "merge", "list", "--repo", repoDir.toString()).stdout())
					.contains("e-1").contains("agent-a");
			assertThat(execCli(baseUrl, "merge", "cancel", "e-1").exitCode()).isEqualTo(CliExitCodes.OK);

			CliResult mergeRun = execCli(baseUrl, "merge", "run", "--repo", repoDir.toString(), "--verify", "javac -d . src/*.java");
			assertThat(mergeRun.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(mergeRun.stdout())
					.contains("run-1")
					.contains("agent-a")
					.contains("agent-bad")
					.contains("missingSymbol");

			assertThat(execCli(baseUrl, "merge", "runs", "--repo", repoDir.toString(), "--limit", "5").stdout())
					.contains("run-1");
			assertThat(execCli(baseUrl, "merge", "run-detail", "run-1").stdout())
					.contains("STEP").contains("BUILD_FAILED");

			// 3. audit verify -> 0 when valid, 1 when tampered with firstBrokenSeqId; audit list
			CliResult auditList = execCli(baseUrl, "audit", "list", "--action", "POLICY_VIOLATION", "--limit", "10");
			assertThat(auditList.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(auditList.stdout()).contains("POLICY_VIOLATION").contains("agent-a");

			CliResult auditOk = execCli(baseUrl, "audit", "verify");
			assertThat(auditOk.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(auditOk.stdout()).contains("[VALID]").contains("4 / 4");

			auditValid.set(false);
			CliResult auditTampered = execCli(baseUrl, "audit", "verify");
			assertThat(auditTampered.exitCode()).isEqualTo(CliExitCodes.ERROR);
			assertThat(auditTampered.stdout()).contains("[TAMPERED]").contains("2");

			// 4. metrics
			CliResult metrics = execCli(baseUrl, "metrics", "--repo", repoDir.toString());
			assertThat(metrics.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(metrics.stdout()).contains("Secrets Blocked").contains("agent-a").contains("98.5");

			// 5. report --out + --json passthrough
			Path outMd = tempDir.resolve("exports").resolve("incident.md");
			CliResult reportOut = execCli(baseUrl, "report", "--repo", repoDir.toString(), "--format", "markdown", "--out", outMd.toString());
			assertThat(reportOut.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(Files.exists(outMd)).isTrue();
			assertThat(Files.readString(outMd)).contains("# Arbiter Incident & Telemetry Report");

			CliResult reportJson = execCli(baseUrl, "--json", "report", "--limit", "25");
			assertThat(reportJson.exitCode()).isEqualTo(CliExitCodes.OK);
			JsonNode reportNode = MAPPER.readTree(reportJson.stdout());
			assertThat(reportNode.path("auditIntegrity").path("valid").asBoolean()).isTrue();

			// 6. mcp config
			CliResult mcpCfg = execCli(baseUrl, "mcp", "config");
			assertThat(mcpCfg.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(mcpCfg.stdout()).contains("/mcp").contains("Claude Code").contains("Cursor").contains("Gemini CLI");

			// 7. demo start & reset
			CliResult demoStart = execCli(baseUrl, "demo", "start", "--scenario", "merge");
			assertThat(demoStart.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(demoStart.stdout()).contains("agent-alpha").contains("agent-gamma").contains("6");

			CliResult demoReset = execCli(baseUrl, "demo", "reset");
			assertThat(demoReset.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(calls).anySatisfy(c -> assertThat(c.pathAndQuery()).isEqualTo("/api/demo/reset"));
		} finally {
			server.stop(0);
		}
	}

	private static CliResult execCli(String baseUrl, String... args) {
		String[] fullArgs = new String[args.length + 3];
		fullArgs[0] = "--url";
		fullArgs[1] = baseUrl;
		fullArgs[2] = "--no-color";
		System.arraycopy(args, 0, fullArgs, 3, args.length);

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

	private static HttpServer startStubServer(
			List<RecordedCall> calls,
			String repoPath,
			AtomicBoolean preflightClean,
			AtomicBoolean auditValid
	) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		String escapedRepo = repoPath.replace("\\", "\\\\");
		server.createContext("/", exchange -> {
			String method = exchange.getRequestMethod();
			String path = exchange.getRequestURI().getPath();
			String query = exchange.getRequestURI().getRawQuery();
			String pathAndQuery = query != null ? path + "?" + query : path;
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			calls.add(new RecordedCall(method, pathAndQuery, body));

			String contentType = "application/json";
			int status = 200;
			String payload;

			if ("/api/merge-queue/preflight".equals(path)) {
				payload = preflightClean.get()
						? "{\"mergeable\":true,\"treeOid\":\"deadbeef1234\",\"conflictingFiles\":[]}"
						: "{\"mergeable\":false,\"treeOid\":\"deadbeef1234\",\"conflictingFiles\":[\"src/App.java\"]}";
			} else if ("/api/merge-queue/enqueue".equals(path)) {
				status = 201;
				payload = "{\"entryId\":\"e-1\",\"agentId\":\"agent-a\",\"branchName\":\"arbiter/a\",\"baseBranch\":\"main\",\"status\":\"QUEUED\",\"position\":1}";
			} else if ("/api/merge-queue".equals(path)) {
				payload = """
						[{"entryId":"e-1","agentId":"agent-a","branchName":"arbiter/a","baseBranch":"main","status":"QUEUED","position":1},
						 {"entryId":"e-2","agentId":"agent-bad","branchName":"arbiter/bad","baseBranch":"main","status":"FAILED_VERIFICATION","position":2,"blameReason":"Compile failed","errorTail":"error: missingSymbol()"}]""";
			} else if (path.startsWith("/api/merge-queue/") && path.endsWith("/cancel")) {
				payload = "{\"entryId\":\"e-1\",\"status\":\"CANCELLED\"}";
			} else if ("/api/merge-queue/run".equals(path) || "/api/merge-queue/runs/run-1".equals(path)) {
				payload = """
						{"runId":"run-1","repoKey":"repo","baseBranch":"main","preMergeSnapshotRef":"refs/arbiter/snapshots/pre-merge/run-1",
						"mergedAgentIds":["agent-a"],"blamedAgentIds":["agent-bad"],
						"bisectSteps":[
						  {"stepIndex":1,"candidateAgentIds":["agent-a","agent-bad"],"outcome":"BUILD_FAILED","durationMs":35,"detail":"Batch failed"},
						  {"stepIndex":2,"candidateAgentIds":["agent-a"],"outcome":"PASS","durationMs":20,"detail":"Passed"}
						],
						"summary":"Merged 1, blamed 1"}""";
			} else if ("/api/merge-queue/runs".equals(path)) {
				payload = """
						[{"runId":"run-1","baseBranch":"main","mergedAgentIds":["agent-a"],"blamedAgentIds":["agent-bad"],
						"bisectSteps":[{"stepIndex":1,"candidateAgentIds":["agent-a"],"outcome":"PASS","durationMs":10,"detail":"ok"}],
						"summary":"Merged 1, blamed 1"}]""";
			} else if ("/api/audit".equals(path)) {
				payload = "[{\"seqId\":1,\"timestamp\":\"2026-12-25T00:00:00Z\",\"action\":\"POLICY_VIOLATION\",\"agentId\":\"agent-a\",\"outcome\":\"FREEZE\",\"resourceRef\":\".env\",\"entryHash\":\"abc123456789def0\"}]";
			} else if ("/api/audit/verify".equals(path)) {
				payload = auditValid.get()
						? "{\"valid\":true,\"totalEntries\":4,\"verifiedEntries\":4,\"headHash\":\"abc123456789\",\"firstBrokenSeqId\":null,\"failureReason\":null}"
						: "{\"valid\":false,\"totalEntries\":4,\"verifiedEntries\":1,\"headHash\":\"abc123456789\",\"firstBrokenSeqId\":2,\"failureReason\":\"Hash mismatch\"}";
			} else if ("/api/metrics".equals(path)) {
				payload = """
						{"generatedAt":"2026-12-25T00:00:00Z","repoKey":null,"activeAgents":1,"frozenAgents":0,"completedAgents":1,
						"policyMetrics":{"totalViolations":2,"openViolations":1,"secretsBlocked":1,"protectedPathsBlocked":1,"diffBudgetsBlocked":0,"loopBreakerTriggers":0,"autoFreezes":1},
						"mergeQueueMetrics":{"totalRuns":1,"totalMergedBranches":1,"totalBlamedBranches":1,"interactionFailuresCaught":0,"totalBisectSteps":2,"queuedNow":0},
						"agentScorecards":[{"agentId":"agent-a","status":"ACTIVE","reliabilityScore":98.5,"conflictsCount":0,"openViolationsCount":0,"mergesSucceeded":1,"mergesBlamed":0,"interactionFailures":0}]}""";
			} else if ("/api/reports/incident".equals(path)) {
				if (query != null && query.contains("format=json")) {
					payload = "{\"generatedAt\":\"2026-12-25T00:00:00Z\",\"auditIntegrity\":{\"valid\":true}}";
				} else {
					contentType = "text/markdown; charset=UTF-8";
					payload = "# Arbiter Incident & Telemetry Report\n\n- **Audit Chain Integrity:** **VALID**\n";
				}
			} else if ("/api/mcp/config".equals(path)) {
				payload = """
						{"mcpEndpoint":"http://127.0.0.1:8080/mcp","protocolVersion":"2025-03-26",
						"claudeCode":{"cliCommand":"claude mcp add --transport http arbiter http://127.0.0.1:8080/mcp","mcpServers":{"arbiter":{"type":"http","url":"http://127.0.0.1:8080/mcp"}}},
						"cursor":{"mcpServers":{"arbiter":{"url":"http://127.0.0.1:8080/mcp"}}},
						"geminiCli":{"mcpServers":{"arbiter":{"httpUrl":"http://127.0.0.1:8080/mcp"}}}}""";
			} else if ("/api/demo/start".equals(path)) {
				status = 201;
				payload = """
						{"status":"COMPLETED","sandboxPath":"%s","agents":[1,2,3,4],"leases":[],"conflicts":[],
						"mergedAgentIds":["agent-alpha","agent-beta","agent-delta"],"blamedAgentIds":["agent-gamma"],"bisectStepsCount":6}""".formatted(escapedRepo);
			} else if ("/api/demo/reset".equals(path)) {
				payload = "{\"reset\":true,\"sandboxPath\":\"" + escapedRepo + "\"}";
			} else {
				payload = "{}";
			}

			byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", contentType);
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		return server;
	}

}

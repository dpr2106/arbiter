package io.arbiter.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditMetricsReportIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-amr-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private WorktreeWatcherService worktreeWatcherService;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void fullAuditMetricsReportMcpHardeningAndHttpTamperDetection() throws Exception {
		Path repo = initSimpleRepo("audit-e2e-repo");
		String baseHeadSha = gitWorktreeService.runGitCommand(repo, List.of("rev-parse", "HEAD")).output().trim();

		// 1. Trigger a real secret violation via concatenated synthetic key
		String syntheticAwsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
		AgentRecord leakAgent = gitWorktreeService.createAgent(
				new CreateAgentRequest("amr-leak", repo.toString(), null)
		);
		Files.writeString(Path.of(leakAgent.worktreePath()).resolve("src/Secrets.java"),
				"public class Secrets { static String K = \"" + syntheticAwsKey + "\"; }\n");
		worktreeWatcherService.triggerScan();
		assertThat(gitWorktreeService.getAgent("amr-leak").status()).isEqualTo("FROZEN");

		// 2. Run "merge" demo scenario (3 merged + 1 blamed culprit)
		HttpResponse<String> demoStart = postJson("/api/demo/start?scenario=merge", Map.of());
		assertThat(demoStart.statusCode()).isEqualTo(201);

		// 3. GET /api/audit contains POLICY_VIOLATION, MERGE_CULPRIT_BLAMED, MERGE_RUN_COMPLETED
		HttpResponse<String> auditResp = get("/api/audit?limit=100");
		assertThat(auditResp.statusCode()).isEqualTo(200);
		assertThat(auditResp.body()).doesNotContain(syntheticAwsKey);
		JsonNode auditArray = objectMapper.readTree(auditResp.body());
		assertThat(auditArray).extracting(n -> n.path("action").asText()).contains(
				"POLICY_VIOLATION",
				"MERGE_CULPRIT_BLAMED",
				"MERGE_RUN_COMPLETED"
		);

		// 4. GET /api/audit/verify -> valid = true & verifiedEntries == totalEntries
		HttpResponse<String> verifyResp = get("/api/audit/verify");
		assertThat(verifyResp.statusCode()).isEqualTo(200);
		JsonNode verifyJson = objectMapper.readTree(verifyResp.body());
		assertThat(verifyJson.path("valid").asBoolean()).isTrue();
		assertThat(verifyJson.path("totalEntries").asLong()).isGreaterThanOrEqualTo(5L);
		assertThat(verifyJson.path("verifiedEntries").asLong())
				.isEqualTo(verifyJson.path("totalEntries").asLong());

		// 5. GET /api/metrics -> non-zero policy & merge queue metrics + scorecards
		HttpResponse<String> metricsResp = get("/api/metrics");
		assertThat(metricsResp.statusCode()).isEqualTo(200);
		JsonNode metricsJson = objectMapper.readTree(metricsResp.body());
		assertThat(metricsJson.path("policyMetrics").path("secretsBlocked").asInt()).isGreaterThanOrEqualTo(1);
		assertThat(metricsJson.path("mergeQueueMetrics").path("totalRuns").asInt()).isGreaterThanOrEqualTo(1);
		assertThat(metricsJson.path("mergeQueueMetrics").path("totalMergedBranches").asInt()).isEqualTo(3);
		assertThat(metricsJson.path("mergeQueueMetrics").path("totalBlamedBranches").asInt()).isEqualTo(1);
		assertThat(metricsJson.path("agentScorecards").size()).isGreaterThanOrEqualTo(5);

		// 6. GET /api/reports/incident?format=markdown & format=json (zero raw secret leakage)
		HttpResponse<String> mdReportResp = get("/api/reports/incident?format=markdown&limit=50");
		assertThat(mdReportResp.statusCode()).isEqualTo(200);
		assertThat(mdReportResp.headers().firstValue("Content-Type").orElse("")).contains("text/markdown");
		assertThat(mdReportResp.body()).contains("# Arbiter Incident & Telemetry Report");
		assertThat(mdReportResp.body()).contains("**VALID**");
		assertThat(mdReportResp.body()).contains("## 2. Agent Reliability Scorecards");
		assertThat(mdReportResp.body()).contains("## 3. Policy & Secret Firewall Summary");
		assertThat(mdReportResp.body()).contains("## 4. Speculative Merge Queue & Bisection History");
		assertThat(mdReportResp.body()).contains("## 5. Recent Tamper-Evident Audit Receipts");
		assertThat(mdReportResp.body()).doesNotContain(syntheticAwsKey);

		HttpResponse<String> jsonReportResp = get("/api/reports/incident?format=json&limit=50");
		assertThat(jsonReportResp.statusCode()).isEqualTo(200);
		assertThat(jsonReportResp.body()).doesNotContain(syntheticAwsKey);
		JsonNode jsonReport = objectMapper.readTree(jsonReportResp.body());
		assertThat(jsonReport.path("auditIntegrity").path("valid").asBoolean()).isTrue();
		assertThat(jsonReport.path("recentViolations").size()).isGreaterThanOrEqualTo(1);
		assertThat(jsonReport.path("recentMergeRuns").size()).isGreaterThanOrEqualTo(1);

		// 7. MCP POST /mcp -> arbiter_verify_audit_chain, arbiter://audit, arbiter://metrics
		JsonNode mcpVerify = callMcpTool(301, "arbiter_verify_audit_chain", Map.of("limit", 10));
		assertThat(mcpVerify.path("valid").asBoolean()).isTrue();
		assertThat(mcpVerify.path("recentEntries").size()).isGreaterThanOrEqualTo(1);

		JsonNode auditRes = readMcpResource(302, "arbiter://audit");
		assertThat(auditRes.path("verification").path("valid").asBoolean()).isTrue();
		assertThat(auditRes.toString()).doesNotContain(syntheticAwsKey);

		JsonNode metricsRes = readMcpResource(303, "arbiter://metrics");
		assertThat(metricsRes.path("mergeQueueMetrics").path("totalMergedBranches").asInt()).isEqualTo(3);

		// 8. Phase 6-8 edge-case hardening checks
		HttpResponse<String> badDaemonUrl = postJson("/api/hooks/install", Map.of(
				"repoPath", repo.toString(),
				"daemonUrl", "http://127.0.0.1:8080;echo pwn"
		));
		assertThat(badDaemonUrl.statusCode()).isEqualTo(400);

		HttpResponse<String> emptyQueueRun = postJson("/api/merge-queue/run", Map.of(
				"repoPath", repo.toString(),
				"baseBranch", "main"
		));
		assertThat(emptyQueueRun.statusCode()).isEqualTo(200);
		JsonNode emptyRunJson = objectMapper.readTree(emptyQueueRun.body());
		assertThat(emptyRunJson.path("mergedAgentIds")).isEmpty();
		assertThat(emptyRunJson.path("blamedAgentIds")).isEmpty();
		assertThat(gitWorktreeService.runGitCommand(repo, List.of("rev-parse", "HEAD")).output().trim())
				.isEqualTo(baseHeadSha);
		assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();

		assertThat(get("/api/audit?action=INVALID_ACTION").statusCode()).isEqualTo(400);
		assertThat(get("/api/reports/incident?format=xml").statusCode()).isEqualTo(400);

		// 9. Direct SQLite tamper detection over HTTP
		jdbcTemplate.update("UPDATE audit_ledger SET outcome = 'TAMPERED' WHERE seq_id = 2");
		HttpResponse<String> tamperedVerify = get("/api/audit/verify");
		assertThat(tamperedVerify.statusCode()).isEqualTo(200);
		JsonNode tamperedJson = objectMapper.readTree(tamperedVerify.body());
		assertThat(tamperedJson.path("valid").asBoolean()).isFalse();
		assertThat(tamperedJson.path("firstBrokenSeqId").asLong()).isEqualTo(2L);

		// Clean up demo and leak test agent
		assertThat(postJson("/api/demo/reset", Map.of()).statusCode()).isEqualTo(200);
		gitWorktreeService.deleteAgent("amr-leak");
	}

	private Path initSimpleRepo(String name) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init", "-b", "main");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		Files.writeString(repo.resolve("src/App.java"), "public class App { public static int v() { return 1; } }\n");
		runGit(repo, "add", "-A");
		runGit(repo, "commit", "-m", "initial commit");
		return repo;
	}

	private void runGit(Path dir, String... args) {
		GitWorktreeService.GitResult res = gitWorktreeService.runGitCommand(dir, List.of(args));
		assertThat(res.exitCode())
				.withFailMessage("git %s failed: %s", List.of(args), res.output())
				.isZero();
	}

	private HttpResponse<String> get(String pathAndQuery) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + pathAndQuery))
				.GET()
				.build();
		return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> postJson(String pathAndQuery, Object body) throws Exception {
		String json = objectMapper.writeValueAsString(body);
		HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + pathAndQuery))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json))
				.build();
		return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private JsonNode callMcpTool(int id, String toolName, Map<String, Object> arguments) throws Exception {
		HttpResponse<String> resp = postJson("/mcp", Map.of(
				"jsonrpc", "2.0",
				"id", id,
				"method", "tools/call",
				"params", Map.of("name", toolName, "arguments", arguments)
		));
		assertThat(resp.statusCode()).isEqualTo(200);
		JsonNode rpc = objectMapper.readTree(resp.body());
		assertThat(rpc.path("error").isMissingNode()).as("Unexpected MCP error: %s", resp.body()).isTrue();
		String text = rpc.path("result").path("content").get(0).path("text").asText();
		return objectMapper.readTree(text);
	}

	private JsonNode readMcpResource(int id, String uri) throws Exception {
		HttpResponse<String> resp = postJson("/mcp", Map.of(
				"jsonrpc", "2.0",
				"id", id,
				"method", "resources/read",
				"params", Map.of("uri", uri)
		));
		assertThat(resp.statusCode()).isEqualTo(200);
		JsonNode rpc = objectMapper.readTree(resp.body());
		assertThat(rpc.path("error").isMissingNode()).as("Unexpected MCP error: %s", resp.body()).isTrue();
		String text = rpc.path("result").path("contents").get(0).path("text").asText();
		return objectMapper.readTree(text);
	}

}

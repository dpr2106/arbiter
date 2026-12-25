package io.arbiter.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRegistry;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MergeQueueIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-mq-it.db"));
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
	private PolicyViolationRegistry violationRegistry;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void endToEndRestPreflightBisectionPolicyGateMcpAndDemoScenario() throws Exception {
		Path repo = initJavaRepo("mq-e2e-repo");

		// Clean, broken, conflicting, and extra branches
		commitFileOnNewBranch(repo, "arbiter/mq-a", "src/ModA.java",
				"public class ModA { public static int a() { return BaseService.calc(1, 2); } }", "add ModA");
		commitFileOnNewBranch(repo, "arbiter/mq-b", "src/ModB.java",
				"public class ModB { public static int b() { return BaseService.calc(3, 4); } }", "add ModB");
		commitFileOnNewBranch(repo, "arbiter/mq-bad", "src/BrokenBad.java",
				"public class BrokenBad { public static int bad() { return missingCall(); } }", "broken branch");
		commitFileOnNewBranch(repo, "arbiter/mq-c", "src/ModC.java",
				"public class ModC { public static int c() { return BaseService.calc(5, 6); } }", "add ModC");
		commitFileOnNewBranch(repo, "arbiter/mq-cancel", "src/ExtraCancel.java",
				"public class ExtraCancel {}", "cancel candidate");
		commitFileOnNewBranch(repo, "arbiter/mq-conflict", "src/BaseService.java", """
				public class BaseService {
					public static int calc(int a, int b) {
						return a * b - 7;
					}
				}
				""", "conflicting BaseService");

		// Advance main on BaseService.java so arbiter/mq-conflict fails preflight
		Files.writeString(repo.resolve("src/BaseService.java"), """
				public class BaseService {
					public static int calc(int a, int b) {
						return (a + b) * 3;
					}
				}
				""");
		runGit(repo, "add", "-A");
		runGit(repo, "commit", "-m", "advance main BaseService");

		// 1. POST /api/merge-queue/preflight (clean vs conflicting)
		HttpResponse<String> cleanPre = postJson("/api/merge-queue/preflight", Map.of(
				"repoPath", repo.toString(),
				"baseBranch", "main",
				"branchName", "arbiter/mq-a"
		));
		assertThat(cleanPre.statusCode()).isEqualTo(200);
		JsonNode cleanPreJson = objectMapper.readTree(cleanPre.body());
		assertThat(cleanPreJson.path("mergeable").asBoolean()).isTrue();
		assertThat(cleanPreJson.path("treeOid").asText()).isNotBlank();
		assertThat(cleanPreJson.path("conflictingFiles")).isEmpty();

		HttpResponse<String> badPre = postJson("/api/merge-queue/preflight", Map.of(
				"repoPath", repo.toString(),
				"baseBranch", "main",
				"branchName", "arbiter/mq-conflict"
		));
		assertThat(badPre.statusCode()).isEqualTo(200);
		JsonNode badPreJson = objectMapper.readTree(badPre.body());
		assertThat(badPreJson.path("mergeable").asBoolean()).isFalse();
		assertThat(badPreJson.path("conflictingFiles").get(0).asText()).isEqualTo("src/BaseService.java");

		// 2. Enqueue 3 clean + 1 broken + 1 cancelled branch via REST
		HttpResponse<String> enqA = postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-a", "branchName", "arbiter/mq-a", "baseBranch", "main"));
		assertThat(enqA.statusCode()).isEqualTo(201);

		// Duplicate enqueue returns 409 Conflict
		HttpResponse<String> dupA = postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-a", "branchName", "arbiter/mq-a", "baseBranch", "main"));
		assertThat(dupA.statusCode()).isEqualTo(409);

		assertThat(postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-b", "branchName", "arbiter/mq-b", "baseBranch", "main"))
				.statusCode()).isEqualTo(201);
		assertThat(postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-bad", "branchName", "arbiter/mq-bad", "baseBranch", "main"))
				.statusCode()).isEqualTo(201);
		assertThat(postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-c", "branchName", "arbiter/mq-c", "baseBranch", "main"))
				.statusCode()).isEqualTo(201);

		HttpResponse<String> enqCancel = postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(), "agentId", "mq-cancel", "branchName", "arbiter/mq-cancel", "baseBranch", "main"));
		assertThat(enqCancel.statusCode()).isEqualTo(201);
		String cancelEntryId = objectMapper.readTree(enqCancel.body()).path("entryId").asText();

		HttpResponse<String> cancelResp = postJson("/api/merge-queue/" + cancelEntryId + "/cancel", Map.of());
		assertThat(cancelResp.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readTree(cancelResp.body()).path("status").asText()).isEqualTo("CANCELLED");

		// 3. Run POST /api/merge-queue/run -> merges mq-a, mq-b, mq-c; blames only mq-bad
		HttpResponse<String> runResp = postJson("/api/merge-queue/run", Map.of(
				"repoPath", repo.toString(),
				"baseBranch", "main",
				"verifyCommand", "javac -d . src/*.java"
		));
		assertThat(runResp.statusCode()).isEqualTo(200);
		JsonNode runJson = objectMapper.readTree(runResp.body());
		String runId = runJson.path("runId").asText();
		assertThat(runJson.path("mergedAgentIds")).extracting(JsonNode::asText)
				.containsExactly("mq-a", "mq-b", "mq-c");
		assertThat(runJson.path("blamedAgentIds")).extracting(JsonNode::asText)
				.containsExactly("mq-bad");
		assertThat(runJson.path("bisectSteps").size()).isGreaterThanOrEqualTo(4);
		assertThat(Files.exists(repo.resolve("src/ModA.java"))).isTrue();
		assertThat(Files.exists(repo.resolve("src/ModB.java"))).isTrue();
		assertThat(Files.exists(repo.resolve("src/ModC.java"))).isTrue();
		assertThat(Files.exists(repo.resolve("src/BrokenBad.java"))).isFalse();
		assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();

		// 4. GET /api/merge-queue/runs & /runs/{runId}
		HttpResponse<String> runsListResp = get("/api/merge-queue/runs?repoPath=" + encode(repo.toString()));
		assertThat(runsListResp.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readTree(runsListResp.body()).size()).isGreaterThanOrEqualTo(1);

		HttpResponse<String> singleRunResp = get("/api/merge-queue/runs/" + runId);
		assertThat(singleRunResp.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readTree(singleRunResp.body()).path("bisectSteps").size())
				.isEqualTo(runJson.path("bisectSteps").size());

		assertThat(get("/api/merge-queue/runs/nonexistent-run").statusCode()).isEqualTo(404);

		HttpResponse<String> failedEntriesResp = get("/api/merge-queue?repoPath=" + encode(repo.toString())
				+ "&baseBranch=main&status=FAILED_VERIFICATION");
		assertThat(failedEntriesResp.statusCode()).isEqualTo(200);
		JsonNode failedEntries = objectMapper.readTree(failedEntriesResp.body());
		assertThat(failedEntries.size()).isEqualTo(1);
		assertThat(failedEntries.get(0).path("agentId").asText()).isEqualTo("mq-bad");
		assertThat(failedEntries.get(0).path("errorTail").asText()).contains("missingCall");

		// 5. Policy gate rejects frozen / violating agent with 409 Conflict
		commitFileOnNewBranch(repo, "arbiter/mq-violator", "src/V.java", "public class V {}", "violator");
		violationRegistry.recordFindings("mq-violator", repo.toString(), List.of(
				new PolicyFinding(
						PolicyRuleType.PROTECTED_PATH,
						"HIGH",
						PolicyAction.FREEZE,
						".env",
						"Protected file edit",
						null,
						"fp-mq-violator"
				)
		));
		HttpResponse<String> violatorResp = postJson("/api/merge-queue/enqueue", Map.of(
				"repoPath", repo.toString(),
				"agentId", "mq-violator",
				"branchName", "arbiter/mq-violator",
				"baseBranch", "main"
		));
		assertThat(violatorResp.statusCode()).isEqualTo(409);

		AgentRecord frozenAgent = gitWorktreeService.createAgent(new CreateAgentRequest("mq-frozen", repo.toString(), null));
		try {
			assertThat(postJson("/api/agents/mq-frozen/freeze", Map.of()).statusCode()).isEqualTo(200);
			HttpResponse<String> frozenEnqueue = postJson("/api/merge-queue/enqueue", Map.of(
					"repoPath", repo.toString(),
					"agentId", "mq-frozen",
					"branchName", frozenAgent.branchName(),
					"baseBranch", "main"
			));
			assertThat(frozenEnqueue.statusCode()).isEqualTo(409);
		} finally {
			gitWorktreeService.deleteAgent("mq-frozen");
		}

		// 6. MCP tools + resource integration
		commitFileOnNewBranch(repo, "arbiter/mq-mcp", "src/McpClean.java", "public class McpClean {}", "mcp clean");
		JsonNode mcpEnqueue = callMcpTool(201, "arbiter_enqueue_merge", Map.of(
				"repoPath", repo.toString(),
				"agentId", "mq-mcp",
				"branchName", "arbiter/mq-mcp",
				"baseBranch", "main"
		));
		assertThat(mcpEnqueue.path("enqueued").asBoolean()).isTrue();
		assertThat(mcpEnqueue.path("entry").path("status").asText()).isEqualTo("QUEUED");

		JsonNode mcpStatus = callMcpTool(202, "arbiter_merge_queue_status", Map.of("repoPath", repo.toString()));
		assertThat(mcpStatus.path("entryCount").asInt()).isGreaterThanOrEqualTo(5);
		assertThat(mcpStatus.path("latestRun").path("runId").asText()).isEqualTo(runId);

		JsonNode mcpResource = readMcpResource(203, "arbiter://merge-queue");
		assertThat(mcpResource.path("entries").isArray()).isTrue();
		assertThat(mcpResource.path("recentRuns").size()).isGreaterThanOrEqualTo(1);

		// 7. Demo "merge" scenario end-to-end
		HttpResponse<String> demoStart = postJson("/api/demo/start?scenario=merge", Map.of());
		assertThat(demoStart.statusCode()).isEqualTo(201);
		JsonNode demoJson = objectMapper.readTree(demoStart.body());
		assertThat(demoJson.path("mergedAgentIds")).extracting(JsonNode::asText)
				.containsExactly("agent-alpha", "agent-beta", "agent-delta");
		assertThat(demoJson.path("blamedAgentIds")).extracting(JsonNode::asText)
				.containsExactly("agent-gamma");
		assertThat(demoJson.path("bisectStepsCount").asInt()).isGreaterThanOrEqualTo(4);
		Path demoSandbox = Path.of(demoJson.path("sandboxPath").asText());
		assertThat(Files.exists(demoSandbox.resolve(".arbiter/merge-sandboxes"))).isFalse();

		HttpResponse<String> demoReset = postJson("/api/demo/reset", Map.of());
		assertThat(demoReset.statusCode()).isEqualTo(200);
		assertThat(Files.exists(demoSandbox)).isFalse();
	}

	private Path initJavaRepo(String name) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init", "-b", "main");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		Files.writeString(repo.resolve("arbiter.yml"), """
				mergeQueue:
				  verifyCommand: "javac -d . src/*.java"
				  verifyTimeoutSeconds: 30
				  maxBatchSize: 8
				  requireCleanPolicies: true
				""");
		Files.writeString(repo.resolve("src/BaseService.java"), """
				public class BaseService {
					public static int calc(int a, int b) {
						return a + b;
					}
				}
				""");
		runGit(repo, "add", "-A");
		runGit(repo, "commit", "-m", "initial commit");
		return repo;
	}

	private void commitFileOnNewBranch(Path repo, String branch, String relPath, String content, String msg)
			throws Exception {
		runGit(repo, "checkout", "-b", branch, "main");
		Path file = repo.resolve(relPath);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
		runGit(repo, "add", "-A");
		runGit(repo, "commit", "-m", msg);
		runGit(repo, "checkout", "main");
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

	private static String encode(String value) {
		return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
	}

}

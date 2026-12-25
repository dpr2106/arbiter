package io.arbiter.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpServerIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-mcp-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private McpStdioTransport mcpStdioTransport;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void fullMcpHttpLifecycleToolsResourcesAndErrors() throws Exception {
		// 1. initialize
		HttpResponse<String> initResp = postMcp("""
				{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
				""");
		assertThat(initResp.statusCode()).isEqualTo(200);
		JsonNode initJson = objectMapper.readTree(initResp.body());
		assertThat(initJson.path("result").path("protocolVersion").asText()).isEqualTo("2025-03-26");
		assertThat(initJson.path("result").path("serverInfo").path("name").asText()).isEqualTo("arbiter");
		assertThat(initJson.path("result").path("capabilities").has("tools")).isTrue();
		assertThat(initJson.path("result").path("capabilities").has("resources")).isTrue();

		// 2. notifications/initialized -> 202 Accepted with empty body
		HttpResponse<String> notifResp = postMcp("""
				{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}
				""");
		assertThat(notifResp.statusCode()).isEqualTo(202);
		assertThat(notifResp.body()).isEmpty();

		// 3. ping
		HttpResponse<String> pingResp = postMcp("""
				{"jsonrpc":"2.0","id":2,"method":"ping"}
				""");
		assertThat(pingResp.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readTree(pingResp.body()).path("error").isMissingNode()).isTrue();

		// 4. tools/list -> all 9 tools with inputSchema
		HttpResponse<String> toolsListResp = postMcp("""
				{"jsonrpc":"2.0","id":3,"method":"tools/list"}
				""");
		assertThat(toolsListResp.statusCode()).isEqualTo(200);
		JsonNode toolsArray = objectMapper.readTree(toolsListResp.body()).path("result").path("tools");
		assertThat(toolsArray.size()).isEqualTo(9);
		List<String> toolNames = new java.util.ArrayList<>();
		for (JsonNode tool : toolsArray) {
			toolNames.add(tool.path("name").asText());
			assertThat(tool.has("inputSchema")).isTrue();
		}
		assertThat(toolNames).containsExactlyInAnyOrder(
				"arbiter_list_agents",
				"arbiter_check_conflicts",
				"arbiter_check_policy",
				"arbiter_get_symbol_impact",
				"arbiter_create_snapshot",
				"arbiter_scan_now",
				"arbiter_enqueue_merge",
				"arbiter_merge_queue_status",
				"arbiter_verify_audit_chain"
		);

		// 5. resources/list -> all 7 URIs
		HttpResponse<String> resListResp = postMcp("""
				{"jsonrpc":"2.0","id":4,"method":"resources/list"}
				""");
		assertThat(resListResp.statusCode()).isEqualTo(200);
		JsonNode resArray = objectMapper.readTree(resListResp.body()).path("result").path("resources");
		assertThat(resArray.size()).isEqualTo(7);
		List<String> uris = new java.util.ArrayList<>();
		for (JsonNode res : resArray) {
			uris.add(res.path("uri").asText());
		}
		assertThat(uris).containsExactlyInAnyOrder(
				"arbiter://status",
				"arbiter://leases",
				"arbiter://policies",
				"arbiter://violations",
				"arbiter://merge-queue",
				"arbiter://audit",
				"arbiter://metrics"
		);

		// 6. Real workspace + agents for tool & resource verification
		Path repo = initSampleRepo("mcp-repo");
		AgentRecord agentA = createAgent("mcp-a", repo);
		AgentRecord agentB = createAgent("mcp-b", repo);
		try {
			// Modify AuthService in agentA and create a line conflict in agentB, plus edit .env for a violation.
			Path authA = Path.of(agentA.worktreePath(), "src", "AuthService.java");
			Files.writeString(authA, Files.readString(authA).replace(
					"public boolean authenticate(String user, String pass) {",
					"public boolean authenticate(String user, String pass, boolean mfa) {"
			));
			Path authB = Path.of(agentB.worktreePath(), "src", "AuthService.java");
			Files.writeString(authB, Files.readString(authB).replace(
					"public boolean authenticate(String user, String pass) {",
					"public boolean authenticate(String user, String pwd) {"
			));
			Files.writeString(Path.of(agentB.worktreePath(), ".env"), "APP_MODE=prod\n");

			// arbiter_scan_now
			JsonNode scanResult = callTool(5, "arbiter_scan_now", Map.of());
			assertThat(scanResult.path("scanned").asBoolean()).isTrue();
			assertThat(scanResult.path("openViolationsCount").asInt()).isGreaterThanOrEqualTo(1);

			// arbiter_list_agents
			JsonNode agentsResult = callTool(6, "arbiter_list_agents", Map.of());
			assertThat(agentsResult.path("count").asInt()).isEqualTo(2);

			// arbiter_check_conflicts
			JsonNode conflictsResult = callTool(7, "arbiter_check_conflicts", Map.of("repoPath", repo.toString()));
			assertThat(conflictsResult.has("conflicts")).isTrue();

			// arbiter_check_policy: protected path (.env) + synthetic AWS secret -> allowed=false & strictly redacted
			String syntheticAwsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
			String policyCallJson = objectMapper.writeValueAsString(Map.of(
					"jsonrpc", "2.0",
					"id", 8,
					"method", "tools/call",
					"params", Map.of(
							"name", "arbiter_check_policy",
							"arguments", Map.of(
									"repoPath", repo.toString(),
									"filePath", ".env",
									"proposedContent", "AWS_ACCESS_KEY_ID=" + syntheticAwsKey + "\n"
							)
					)
			));
			HttpResponse<String> policyHttp = postMcp(policyCallJson);
			assertThat(policyHttp.statusCode()).isEqualTo(200);
			assertThat(policyHttp.body()).doesNotContain(syntheticAwsKey);
			JsonNode policyPayload = extractToolPayload(objectMapper.readTree(policyHttp.body()));
			assertThat(policyPayload.path("allowed").asBoolean()).isFalse();
			assertThat(policyPayload.path("action").asText()).isEqualTo("FREEZE");
			assertThat(policyPayload.path("findings").size()).isGreaterThanOrEqualTo(2);

			// arbiter_get_symbol_impact -> sees active symbol lease & cross-file caller OrderController.java
			JsonNode impactPayload = callTool(9, "arbiter_get_symbol_impact", Map.of(
					"repoPath", repo.toString(),
					"filePath", "src/AuthService.java",
					"symbolName", "authenticate"
			));
			assertThat(impactPayload.path("repoCallSites").size()).isGreaterThanOrEqualTo(1);
			assertThat(impactPayload.path("repoCallSites").get(0).path("callerFilePath").asText())
					.isEqualTo("src/OrderController.java");

			// arbiter_create_snapshot
			JsonNode snapPayload = callTool(10, "arbiter_create_snapshot", Map.of(
					"agentId", "mcp-a",
					"reason", "before-refactor"
			));
			assertThat(snapPayload.path("snapshotId").asText()).isNotBlank();
			assertThat(snapPayload.path("gitRef").asText()).startsWith("refs/arbiter/snapshots/mcp-a/");

			// arbiter_merge_queue_status
			JsonNode mqStatusPayload = callTool(101, "arbiter_merge_queue_status", Map.of("repoPath", repo.toString()));
			assertThat(mqStatusPayload.has("entries")).isTrue();
			assertThat(mqStatusPayload.has("recentRuns")).isTrue();

			// arbiter_verify_audit_chain
			JsonNode auditVerifyPayload = callTool(102, "arbiter_verify_audit_chain", Map.of("limit", 10));
			assertThat(auditVerifyPayload.path("valid").asBoolean()).isTrue();
			assertThat(auditVerifyPayload.path("totalEntries").asLong()).isGreaterThanOrEqualTo(1L);
			assertThat(auditVerifyPayload.path("recentEntries").isArray()).isTrue();

			// resources/read across all 7 URIs
			for (String uri : List.of(
					"arbiter://status",
					"arbiter://leases",
					"arbiter://policies",
					"arbiter://violations",
					"arbiter://merge-queue",
					"arbiter://audit",
					"arbiter://metrics"
			)) {
				JsonNode readContent = readResource(11, uri);
				assertThat(readContent).doesNotContainNull();
				assertThat(readContent.toString()).doesNotContain(syntheticAwsKey);
			}
			JsonNode statusPayload = readResource(12, "arbiter://status");
			assertThat(statusPayload.path("status").asText()).isEqualTo("UP");
			assertThat(statusPayload.path("agentsCount").asInt()).isEqualTo(2);

			// Error cases: -32700 parse error, -32601 unknown method, -32602 missing/unknown params
			JsonNode parseErr = objectMapper.readTree(postMcp("{not-valid-json").body());
			assertThat(parseErr.path("error").path("code").asInt()).isEqualTo(JsonRpcError.PARSE_ERROR);

			JsonNode methodErr = objectMapper.readTree(postMcp("""
					{"jsonrpc":"2.0","id":99,"method":"nonexistent/method"}
					""").body());
			assertThat(methodErr.path("error").path("code").asInt()).isEqualTo(JsonRpcError.METHOD_NOT_FOUND);

			JsonNode unknownToolErr = objectMapper.readTree(postMcp("""
					{"jsonrpc":"2.0","id":100,"method":"tools/call","params":{"name":"unknown_tool","arguments":{}}}
					""").body());
			assertThat(unknownToolErr.path("error").path("code").asInt()).isEqualTo(JsonRpcError.INVALID_PARAMS);

			JsonNode missingParamErr = objectMapper.readTree(postMcp("""
					{"jsonrpc":"2.0","id":101,"method":"tools/call","params":{"name":"arbiter_create_snapshot","arguments":{}}}
					""").body());
			assertThat(missingParamErr.path("error").path("code").asInt()).isEqualTo(JsonRpcError.INVALID_PARAMS);

			JsonNode unknownUriErr = objectMapper.readTree(postMcp("""
					{"jsonrpc":"2.0","id":102,"method":"resources/read","params":{"uri":"arbiter://bogus"}}
					""").body());
			assertThat(unknownUriErr.path("error").path("code").asInt()).isEqualTo(JsonRpcError.INVALID_PARAMS);

			// GET /api/mcp/config returns ready-to-paste snippets
			HttpResponse<String> cfgResp = get("/api/mcp/config");
			assertThat(cfgResp.statusCode()).isEqualTo(200);
			JsonNode cfgJson = objectMapper.readTree(cfgResp.body());
			String expectedUrl = "http://localhost:" + port + "/mcp";
			assertThat(cfgJson.path("mcpEndpoint").asText()).isEqualTo(expectedUrl);
			assertThat(cfgJson.path("claudeCode").path("mcpServers").path("arbiter").path("url").asText())
					.isEqualTo(expectedUrl);
			assertThat(cfgJson.path("cursor").path("mcpServers").path("arbiter").path("url").asText())
					.isEqualTo(expectedUrl);
			assertThat(cfgJson.path("geminiCli").path("mcpServers").path("arbiter").path("httpUrl").asText())
					.isEqualTo(expectedUrl);
		} finally {
			deleteAgent("mcp-a");
			deleteAgent("mcp-b");
		}
	}

	@Test
	void stdioTransportFramesOneLinePerResponseAndSuppressesNotificationsWithoutPollutingStdout()
			throws Exception {
		String inputLines = String.join("\n",
				"",
				"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
				"{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
				"   ",
				"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
				"{malformed-line",
				"{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}"
		) + "\n";

		ByteArrayInputStream in = new ByteArrayInputStream(inputLines.getBytes(StandardCharsets.UTF_8));
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream capturedStdout = new ByteArrayOutputStream();
		PrintStream originalOut = System.out;
		try {
			System.setOut(new PrintStream(capturedStdout, true, StandardCharsets.UTF_8));
			mcpStdioTransport.processStream(in, out);
		} finally {
			System.setOut(originalOut);
		}

		assertThat(capturedStdout.toString(StandardCharsets.UTF_8)).isEmpty();

		String outputText = out.toString(StandardCharsets.UTF_8);
		String[] lines = outputText.stripTrailing().split("\n");
		assertThat(lines).hasSize(4);

		JsonNode r1 = objectMapper.readTree(lines[0]);
		assertThat(r1.path("id").asInt()).isEqualTo(1);
		assertThat(r1.path("result").path("serverInfo").path("name").asText()).isEqualTo("arbiter");

		JsonNode r2 = objectMapper.readTree(lines[1]);
		assertThat(r2.path("id").asInt()).isEqualTo(2);
		assertThat(r2.path("error").isMissingNode()).isTrue();

		JsonNode r3 = objectMapper.readTree(lines[2]);
		assertThat(r3.path("error").path("code").asInt()).isEqualTo(JsonRpcError.PARSE_ERROR);

		JsonNode r4 = objectMapper.readTree(lines[3]);
		assertThat(r4.path("id").asInt()).isEqualTo(3);
		assertThat(r4.path("result").path("tools").size()).isEqualTo(9);
	}

	private JsonNode callTool(int id, String name, Map<String, Object> arguments) throws Exception {
		String body = objectMapper.writeValueAsString(Map.of(
				"jsonrpc", "2.0",
				"id", id,
				"method", "tools/call",
				"params", Map.of("name", name, "arguments", arguments)
		));
		HttpResponse<String> resp = postMcp(body);
		assertThat(resp.statusCode()).isEqualTo(200);
		JsonNode root = objectMapper.readTree(resp.body());
		assertThat(root.path("error").isMissingNode()).as("Unexpected error: %s", resp.body()).isTrue();
		return extractToolPayload(root);
	}

	private JsonNode extractToolPayload(JsonNode rpcResponse) throws Exception {
		JsonNode content = rpcResponse.path("result").path("content");
		assertThat(content.isArray()).isTrue();
		assertThat(content.size()).isEqualTo(1);
		return objectMapper.readTree(content.get(0).path("text").asText());
	}

	private JsonNode readResource(int id, String uri) throws Exception {
		String body = objectMapper.writeValueAsString(Map.of(
				"jsonrpc", "2.0",
				"id", id,
				"method", "resources/read",
				"params", Map.of("uri", uri)
		));
		HttpResponse<String> resp = postMcp(body);
		assertThat(resp.statusCode()).isEqualTo(200);
		JsonNode root = objectMapper.readTree(resp.body());
		assertThat(root.path("error").isMissingNode()).as("Unexpected error: %s", resp.body()).isTrue();
		JsonNode contents = root.path("result").path("contents");
		assertThat(contents.size()).isEqualTo(1);
		assertThat(contents.get(0).path("uri").asText()).isEqualTo(uri);
		assertThat(contents.get(0).path("mimeType").asText()).isEqualTo("application/json");
		return objectMapper.readTree(contents.get(0).path("text").asText());
	}

	private Path initSampleRepo(String name) throws Exception {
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
		Files.writeString(repo.resolve("src/AuthService.java"), """
				package com.acme;

				public class AuthService {
				    public boolean authenticate(String user, String pass) {
				        return user != null && pass != null;
				    }
				}
				""");
		Files.writeString(repo.resolve("src/OrderController.java"), """
				package com.acme;

				public class OrderController {
				    public boolean checkout(AuthService auth, String u, String p) {
				        return auth.authenticate(u, p);
				    }
				}
				""");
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

	private HttpResponse<String> postMcp(String rawJson) throws Exception {
		return post("/mcp", rawJson);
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

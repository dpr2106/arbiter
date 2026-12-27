package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.arbiter.cli.commands.AgentsCommand;
import io.arbiter.cli.commands.InitCommand;
import io.arbiter.cli.commands.ReportCommand;
import io.arbiter.cli.commands.ToolHookCommand;
import io.arbiter.cli.commands.UninstallCommand;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ToolHookAndConfigCliTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private record CliResult(int exitCode, String stdout, String stderr) {
	}

	@Test
	void initAllAndUninstallPreservePreExistingUserHooksAndMcpServers(@TempDir Path tempDir) throws Exception {
		Path repo = tempDir.resolve("tool-repo");
		Files.createDirectories(repo.resolve(".claude"));
		Files.writeString(repo.resolve(".claude/settings.local.json"), """
				{
				  "hooks": {
				    "PreToolUse": [
				      {
				        "matcher": "Bash",
				        "hooks": [{ "type": "command", "command": "custom-user-linter" }]
				      }
				    ]
				  }
				}
				""");
		Files.writeString(repo.resolve(".mcp.json"), """
				{
				  "mcpServers": {
				    "existing-server": { "url": "http://localhost:9999/mcp" }
				  }
				}
				""");

		HttpServer server = startHookAndMetricsStub();
		String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
		try {
			CliResult initRes = execCli(baseUrl, null, "init", "--repo", repo.toString(), "--all", "--json");
			assertThat(initRes.exitCode()).isEqualTo(CliExitCodes.OK);
			JsonNode initJson = MAPPER.readTree(initRes.stdout());
			assertThat(initJson.path("initialized").asBoolean()).isTrue();
			assertThat(initJson.path("toolConfigs").toString()).contains(".claude/settings.local.json", ".codex/hooks.json");

			String claudeJson = Files.readString(repo.resolve(".claude/settings.local.json"));
			assertThat(claudeJson).contains("custom-user-linter").contains("arbiter tool-hook claude");

			String mcpJson = Files.readString(repo.resolve(".mcp.json"));
			assertThat(mcpJson).contains("existing-server").contains(baseUrl + "/mcp");
			assertThat(Files.exists(repo.resolve(".codex/hooks.json"))).isTrue();
			assertThat(Files.exists(repo.resolve(".cursor/mcp.json"))).isTrue();

			// Clean uninstall preserves custom-user-linter and existing-server
			CliResult uninstallRes = execCli(baseUrl, null, "uninstall", "--repo", repo.toString(), "--json");
			assertThat(uninstallRes.exitCode()).isEqualTo(CliExitCodes.OK);

			String afterClaude = Files.readString(repo.resolve(".claude/settings.local.json"));
			assertThat(afterClaude).contains("custom-user-linter").doesNotContain("arbiter tool-hook");
			String afterMcp = Files.readString(repo.resolve(".mcp.json"));
			assertThat(afterMcp).contains("existing-server").doesNotContain("arbiter");
			assertThat(Files.exists(repo.resolve(".codex/hooks.json"))).isFalse();
			assertThat(Files.exists(repo.resolve(".cursor/mcp.json"))).isFalse();

			// PR report generation
			CliResult prReport = execCli(baseUrl, null, "report", "--repo", repo.toString(), "--pr");
			assertThat(prReport.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(prReport.stdout())
					.contains("Arbiter Multi-Agent Verification Packet")
					.contains("secretsBlocked=2")
					.contains("SHA-256 Audit Ledger");
		} finally {
			server.stop(0);
		}
	}

	@Test
	void toolHookUsesZeroHttpFastPathOnSafeReadsAndFormatsClaudeAndCodexBlocks() throws Exception {
		AtomicInteger httpHits = new AtomicInteger();
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/tool-hooks/evaluate", exchange -> {
			httpHits.incrementAndGet();
			String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			JsonNode req = MAPPER.readTree(reqBody);
			boolean block = req.path("filePath").asText("").contains("App.java");
			String resp = block
					? "{\"allowed\":false,\"decision\":\"BLOCK\",\"reason\":\"Claimed by another session\"}"
					: "{\"allowed\":true,\"decision\":\"ALLOW\",\"systemMessage\":\"Arbiter active\"}";
			byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
		try {
			// Safe Read -> zero HTTP calls
			String safeRead = """
					{"hook_event_name":"PreToolUse","session_id":"s1","cwd":".","tool_name":"Read","tool_input":{"file_path":"src/Main.java"}}
					""";
			CliResult readRes = execCli(baseUrl, safeRead, "tool-hook", "claude");
			assertThat(readRes.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(httpHits.get()).isZero();

			// Blocked Edit for Claude -> hookSpecificOutput.permissionDecision == deny
			String claudeEdit = """
					{"hook_event_name":"PreToolUse","session_id":"s1","cwd":".","tool_name":"Edit","tool_input":{"file_path":"src/App.java","new_string":"class App {}"}}
					""";
			CliResult claudeBlock = execCli(baseUrl, claudeEdit, "tool-hook", "claude");
			assertThat(claudeBlock.exitCode()).isEqualTo(CliExitCodes.OK);
			JsonNode claudeOut = MAPPER.readTree(claudeBlock.stdout());
			assertThat(claudeOut.path("hookSpecificOutput").path("permissionDecision").asText()).isEqualTo("deny");
			assertThat(claudeOut.path("hookSpecificOutput").path("permissionDecisionReason").asText())
					.contains("Claimed by another session");

			// Blocked Edit for Codex -> decision == block
			CliResult codexBlock = execCli(baseUrl, claudeEdit, "tool-hook", "codex");
			JsonNode codexOut = MAPPER.readTree(codexBlock.stdout());
			assertThat(codexOut.path("decision").asText()).isEqualTo("block");
			assertThat(codexOut.path("reason").asText()).contains("Claimed by another session");
			assertThat(httpHits.get()).isEqualTo(2);
		} finally {
			server.stop(0);
		}

		// Offline daemon fail-open (silent) vs --strict (blocks cleanly)
		int deadPort;
		try (ServerSocket ss = new ServerSocket(0)) {
			deadPort = ss.getLocalPort();
		}
		String claudeEdit = """
				{"hook_event_name":"PreToolUse","session_id":"s1","cwd":".","tool_name":"Edit","tool_input":{"file_path":"src/App.java","new_string":"class App {}"}}
				""";
		CliResult strictRes = execCli("http://127.0.0.1:" + deadPort, claudeEdit, "tool-hook", "claude", "--strict");
		assertThat(strictRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(strictRes.stdout()).contains("deny").contains("strict mode");
	}

	private static HttpServer startHookAndMetricsStub() throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/hooks/install", exchange -> {
			byte[] bytes = "{\"hooksDir\":\".git/hooks\",\"hooks\":[]}".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.createContext("/api/hooks/uninstall", exchange -> {
			byte[] bytes = "{\"hooksDir\":\".git/hooks\"}".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.createContext("/api/metrics", exchange -> {
			byte[] bytes = """
					{"activeAgents":1,"frozenAgents":0,"completedAgents":2,"openLineConflicts":0,"openSemanticConflicts":0,
					 "policyMetrics":{"openViolations":0,"totalViolations":2,"secretsBlocked":2,"autoFreezes":1},
					 "mergeQueueMetrics":{"totalRuns":1,"branchesMerged":2,"culpritsBlamed":0}}
					""".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.createContext("/api/audit/verify", exchange -> {
			byte[] bytes = """
					{"valid":true,"verifiedEntries":12,"totalEntries":12,"headHash":"abcdef1234567890"}
					""".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		return server;
	}

	private static CliResult execCli(String baseUrl, String stdinText, String... extraArgs) {
		ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
		ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
		ArbiterCli cli = new ArbiterCli(List.of(
				new InitCommand(),
				new UninstallCommand(),
				new ToolHookCommand(new ByteArrayInputStream(
						stdinText == null ? new byte[0] : stdinText.getBytes(StandardCharsets.UTF_8)
				)),
				new ReportCommand(),
				new AgentsCommand()
		));
		String[] fullArgs = new String[extraArgs.length + 3];
		fullArgs[0] = "--no-color";
		fullArgs[1] = "--url";
		fullArgs[2] = baseUrl;
		System.arraycopy(extraArgs, 0, fullArgs, 3, extraArgs.length);
		int code = cli.run(fullArgs, new PrintStream(outBuf, true, StandardCharsets.UTF_8),
				new PrintStream(errBuf, true, StandardCharsets.UTF_8));
		return new CliResult(
				code,
				outBuf.toString(StandardCharsets.UTF_8),
				errBuf.toString(StandardCharsets.UTF_8)
		);
	}

}

package io.arbiter.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import java.io.InputStream;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ToolHookEvaluationServiceTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-tool-hooks-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private ToolHookEvaluationService toolHookService;

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private LeaseRegistry leaseRegistry;

	@Autowired
	private AuditLedgerService auditLedgerService;

	@Test
	void enforcesPreWriteSecretFirewallProtectedPathsCrossSessionClaimsWorktreeLeasesAndShellGuards()
			throws Exception {
		Path repo = initGitRepo(tempDir.resolve("hook-repo"));
		String fakeAwsKey = "AKIA" + "9876543210ZYXWVU";

		// 1. Pre-write Secret Firewall blocks payload BEFORE bytes hit disk
		ToolHookResult secretRes = toolHookService.evaluate(new ToolHookRequest(
				"claude",
				"PreToolUse",
				"c-secret",
				repo.toString(),
				"Write",
				"src/Config.java",
				"class Config { String key = \"" + fakeAwsKey + "\"; }",
				null
		));
		assertThat(secretRes.allowed()).isFalse();
		assertThat(secretRes.decision()).isEqualTo("BLOCK");
		assertThat(secretRes.reason()).contains("Secret Firewall");
		assertThat(secretRes.reason()).doesNotContain(fakeAwsKey);
		assertThat(auditLedgerService.query(null, null, AuditAction.HOOK_BLOCKED, 10)).isNotEmpty();

		// 2. Protected path guard blocks .env read and write
		ToolHookResult envRead = toolHookService.evaluate(new ToolHookRequest(
				"claude",
				"PreToolUse",
				"c-read",
				repo.toString(),
				"Read",
				".env",
				null,
				null
		));
		assertThat(envRead.allowed()).isFalse();
		assertThat(envRead.reason()).contains(".env");

		// 3. Claude claims src/App.java on write; Codex is blocked on same file; Stop releases claim
		ToolHookResult claudeWrite = toolHookService.evaluate(new ToolHookRequest(
				"claude",
				"PreToolUse",
				"sess-a",
				repo.toString(),
				"Edit",
				"src/App.java",
				"public class App { int v = 2; }",
				null
		));
		assertThat(claudeWrite.allowed()).isTrue();
		assertThat(toolHookService.listClaims(repo.toString())).hasSize(1);

		ToolHookResult codexConflict = toolHookService.evaluate(new ToolHookRequest(
				"codex",
				"PreToolUse",
				"sess-b",
				repo.toString(),
				"Edit",
				"src/App.java",
				"public class App { int v = 3; }",
				null
		));
		assertThat(codexConflict.allowed()).isFalse();
		assertThat(codexConflict.reason()).contains("claude-sess-a").contains("src/App.java");

		// SessionStart warns concurrent agent about claimed file
		ToolHookResult codexStart = toolHookService.evaluate(new ToolHookRequest(
				"codex",
				"SessionStart",
				"sess-b",
				repo.toString(),
				null,
				null,
				null,
				null
		));
		assertThat(codexStart.allowed()).isTrue();
		assertThat(codexStart.systemMessage()).contains("src/App.java").contains("claude-sess-a");

		// Stop releases Claude's claim so Codex can proceed cleanly
		ToolHookResult claudeStop = toolHookService.evaluate(new ToolHookRequest(
				"claude",
				"Stop",
				"sess-a",
				repo.toString(),
				null,
				null,
				null,
				null
		));
		assertThat(claudeStop.allowed()).isTrue();
		assertThat(toolHookService.listClaims(repo.toString())).isEmpty();

		ToolHookResult codexRetry = toolHookService.evaluate(new ToolHookRequest(
				"codex",
				"PreToolUse",
				"sess-b",
				repo.toString(),
				"Edit",
				"src/App.java",
				"public class App { int v = 3; }",
				null
		));
		assertThat(codexRetry.allowed()).isTrue();

		// 4. Worktree agent lease in LeaseRegistry also blocks conflicting external tool write
		AgentRecord agent = gitWorktreeService.createAgent(new CreateAgentRequest(
				"wt-owner",
				repo.toString(),
				null
		));
		leaseRegistry.syncAgentWatchedChanges(
				agent.agentId(),
				agent.repoPath(),
				List.of(new ParsedFileChange("src/Service.java", List.of(new LineRange(1, 5)), "+class Service {}"))
		);

		ToolHookResult blockedByWorktreeLease = toolHookService.evaluate(new ToolHookRequest(
				"claude",
				"PreToolUse",
				"sess-c",
				repo.toString(),
				"Write",
				"src/Service.java",
				"class Service { int x; }",
				null
		));
		assertThat(blockedByWorktreeLease.allowed()).isFalse();
		assertThat(blockedByWorktreeLease.reason()).contains("wt-owner");

		// 5. Shell guard blocks force push and direct push to main
		ToolHookResult shellBlock = toolHookService.evaluate(new ToolHookRequest(
				"codex",
				"PreToolUse",
				"sess-b",
				repo.toString(),
				"Bash",
				null,
				null,
				"git push origin main --force"
		));
		assertThat(shellBlock.allowed()).isFalse();
		assertThat(shellBlock.reason()).contains("protected branch");
	}

	private static Path initGitRepo(Path repoDir) throws Exception {
		Files.createDirectories(repoDir.resolve("src"));
		runGit(repoDir, "init");
		runGit(repoDir, "config", "user.name", "Test User");
		runGit(repoDir, "config", "user.email", "test@example.com");
		Files.writeString(repoDir.resolve("src/App.java"), "public class App {}\n");
		Files.writeString(repoDir.resolve("src/Service.java"), "public class Service {}\n");
		runGit(repoDir, "add", ".");
		runGit(repoDir, "commit", "-m", "init");
		return repoDir.toRealPath();
	}

	private static void runGit(Path dir, String... args) throws Exception {
		String[] cmd = new String[args.length + 1];
		cmd[0] = "git";
		System.arraycopy(args, 0, cmd, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.directory(dir.toFile());
		pb.redirectErrorStream(true);
		Process p = pb.start();
		String out;
		try (InputStream in = p.getInputStream()) {
			out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
		assertThat(p.exitValue()).withFailMessage("git %s failed: %s", String.join(" ", args), out).isZero();
	}

}

package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.worktree.GitWorktreeService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
class ArbiterCliIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-cli-it.db"));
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

	private record CliResult(int exitCode, String stdout, String stderr) {
	}

	@Test
	void fullEndToEndCliLifecycleAgainstLiveSpringBootDaemon() throws Exception {
		Path repo = initJavaRepo("cli-live-repo");

		// 1. status & doctor against live daemon
		CliResult statusJson = runCli("--json", "status");
		assertThat(statusJson.exitCode()).isEqualTo(CliExitCodes.OK);
		JsonNode statusNode = objectMapper.readTree(statusJson.stdout());
		assertThat(statusNode.path("health").path("status").asText()).isEqualTo("UP");
		assertThat(statusNode.path("health").path("virtualThread").asBoolean()).isTrue();
		assertThat(statusNode.path("auditVerification").path("valid").asBoolean()).isTrue();

		// 2. init + commit starter arbiter.yml + hooks install + doctor --repo
		CliResult initRes = runCli("init", "--repo", repo.toString());
		assertThat(initRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(Files.exists(repo.resolve("arbiter.yml"))).isTrue();

		// Commit starter arbiter.yml before installing policy hooks (arbiter.yml is self-protected!)
		runGit(repo, "add", "arbiter.yml");
		runGit(repo, "commit", "-m", "chore: add arbiter.yml");

		CliResult hooksRes = runCli("hooks", "install", "--repo", repo.toString());
		assertThat(hooksRes.exitCode()).isEqualTo(CliExitCodes.OK);

		CliResult doctorJson = runCli("--json", "doctor", "--repo", repo.toString());
		assertThat(doctorJson.exitCode()).isEqualTo(CliExitCodes.OK);
		JsonNode doctorNode = objectMapper.readTree(doctorJson.stdout());
		assertThat(doctorNode.path("overallStatus").asText()).isEqualTo("PASS");

		// 3. agents create, list, freeze, resume, commit changes, complete
		assertThat(runCli("agents", "create", "--id", "cli-a", "--repo", repo.toString()).exitCode())
				.isEqualTo(CliExitCodes.OK);
		assertThat(runCli("agents", "create", "--id", "cli-bad", "--repo", repo.toString()).exitCode())
				.isEqualTo(CliExitCodes.OK);

		CliResult agentsJson = runCli("--json", "agents", "list", "--repo", repo.toString());
		assertThat(agentsJson.exitCode()).isEqualTo(CliExitCodes.OK);
		JsonNode agentsArray = objectMapper.readTree(agentsJson.stdout());
		assertThat(agentsArray.size()).isEqualTo(2);

		assertThat(runCli("agents", "freeze", "cli-bad", "--reason", "check").exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(runCli("agents", "resume", "cli-bad").exitCode()).isEqualTo(CliExitCodes.OK);

		String wtGood = gitWorktreeService.getAgent("cli-a").worktreePath();
		Files.writeString(Path.of(wtGood).resolve("src/GoodFeat.java"),
				"public class GoodFeat { public static int v() { return Base.val() + 1; } }\n");
		runGit(Path.of(wtGood), "add", "-A");
		runGit(Path.of(wtGood), "commit", "-m", "feat: good");

		String wtBad = gitWorktreeService.getAgent("cli-bad").worktreePath();
		Files.writeString(Path.of(wtBad).resolve("src/BadFeat.java"),
				"public class BadFeat { public static int v() { return missingFn(); } }\n");
		runGit(Path.of(wtBad), "add", "-A");
		runGit(Path.of(wtBad), "commit", "-m", "feat: broken");

		CliResult completeRes = runCli("--json", "agents", "complete", "cli-a");
		assertThat(completeRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(objectMapper.readTree(completeRes.stdout()).path("status").asText()).isEqualTo("COMPLETED");
		assertThat(runCli("agents", "complete", "cli-bad").exitCode()).isEqualTo(CliExitCodes.OK);

		// 4. merge preflight, enqueue, and bisection run
		CliResult preflightRes = runCli("merge", "preflight", "--repo", repo.toString(), "--branch", "arbiter/cli-a");
		assertThat(preflightRes.exitCode()).isEqualTo(CliExitCodes.OK);

		assertThat(runCli("merge", "enqueue", "--repo", repo.toString(),
				"--agent", "cli-a", "--branch", "arbiter/cli-a").exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(runCli("merge", "enqueue", "--repo", repo.toString(),
				"--agent", "cli-bad", "--branch", "arbiter/cli-bad").exitCode()).isEqualTo(CliExitCodes.OK);

		CliResult mergeRunRes = runCli("merge", "run", "--repo", repo.toString(), "--verify", "javac -d . src/*.java");
		assertThat(mergeRunRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(mergeRunRes.stdout())
				.contains("cli-a")
				.contains("cli-bad")
				.contains("missingFn");
		assertThat(Files.exists(repo.resolve("src/GoodFeat.java"))).isTrue();
		assertThat(Files.exists(repo.resolve("src/BadFeat.java"))).isFalse();
		assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();

		// 5. audit verify, metrics, and report export
		CliResult auditVerify = runCli("audit", "verify");
		assertThat(auditVerify.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(auditVerify.stdout()).contains("[VALID]");

		CliResult metricsRes = runCli("metrics", "--repo", repo.toString());
		assertThat(metricsRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(metricsRes.stdout()).contains("cli-a").contains("cli-bad");

		Path reportOut = tempDir.resolve("reports").resolve("cli-incident.md");
		CliResult reportRes = runCli("report", "--repo", repo.toString(),
				"--format", "markdown", "--out", reportOut.toString());
		assertThat(reportRes.exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(Files.isRegularFile(reportOut)).isTrue();
		assertThat(Files.readString(reportOut))
				.contains("# Arbiter Incident & Telemetry Report")
				.contains("cli-a")
				.contains("cli-bad");

		// 6. Clean up worktrees and hooks
		assertThat(runCli("agents", "delete", "cli-a").exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(runCli("agents", "delete", "cli-bad").exitCode()).isEqualTo(CliExitCodes.OK);
		assertThat(runCli("hooks", "uninstall", "--repo", repo.toString()).exitCode()).isEqualTo(CliExitCodes.OK);
	}

	private CliResult runCli(String... args) {
		String[] fullArgs = new String[args.length + 3];
		fullArgs[0] = "--url";
		fullArgs[1] = "http://127.0.0.1:" + port;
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

	private Path initJavaRepo(String name) throws Exception {
		Path repo = tempDir.resolve(name);
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init", "-b", "main");
		runGit(repo, "config", "user.name", "Arbiter CLI Test");
		runGit(repo, "config", "user.email", "cli@arbiter.local");
		Files.writeString(repo.resolve("src/Base.java"),
				"public class Base { public static int val() { return 42; } }\n");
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

}

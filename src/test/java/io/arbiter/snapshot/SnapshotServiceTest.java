package io.arbiter.snapshot;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SnapshotServiceTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("snapshot-test.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private SnapshotService snapshotService;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private Path sandboxRepo;

	@BeforeEach
	void setUp(@TempDir Path testTempDir) throws Exception {
		jdbcTemplate.update("DELETE FROM snapshots");
		jdbcTemplate.update("DELETE FROM agents");

		sandboxRepo = testTempDir.resolve("repo");
		Files.createDirectories(sandboxRepo);
		runGit(sandboxRepo, "init");
		runGit(sandboxRepo, "config", "user.email", "snap@arbiter.local");
		runGit(sandboxRepo, "config", "user.name", "Snapshot Test");
		Files.writeString(sandboxRepo.resolve("Tracked.java"), "class Tracked { int v = 1; }\n");
		runGit(sandboxRepo, "add", ".");
		runGit(sandboxRepo, "commit", "-m", "chore: initial");
	}

	@Test
	void createsRestoresTrackedAndUntrackedFilesAndCleansUpRefsOnDelete() throws Exception {
		AgentRecord agent = gitWorktreeService.createAgent(
				new CreateAgentRequest("snap-agent", sandboxRepo.toString(), null)
		);
		Path wt = Path.of(agent.worktreePath());

		String originalHead = gitWorktreeService.runGitCommand(wt, List.of("rev-parse", "HEAD")).output();

		Files.writeString(wt.resolve("Tracked.java"), "class Tracked { int v = 42; }\n");
		Files.writeString(wt.resolve("Untracked.java"), "class Untracked {}\n");

		SnapshotRecord snap = snapshotService.createSnapshot("snap-agent", "checkpoint-1");
		assertThat(snap.gitRef()).isEqualTo("refs/arbiter/snapshots/snap-agent/" + snap.snapshotId());
		assertThat(gitWorktreeService.runGitCommand(wt, List.of("rev-parse", "HEAD")).output())
				.isEqualTo(originalHead);

		// Simulate rollback / destructive discard of both tracked & untracked edits.
		gitWorktreeService.runGitCommand(wt, List.of("checkout", "HEAD", "--", "Tracked.java"));
		Files.deleteIfExists(wt.resolve("Untracked.java"));
		Files.writeString(wt.resolve("PostSnapGarbage.txt"), "discard me\n");

		SnapshotRecord restored = snapshotService.restoreSnapshot("snap-agent", snap.snapshotId());
		assertThat(restored.snapshotId()).isEqualTo(snap.snapshotId());
		assertThat(Files.readString(wt.resolve("Tracked.java"))).contains("v = 42");
		assertThat(Files.exists(wt.resolve("Untracked.java"))).isTrue();
		assertThat(Files.exists(wt.resolve("PostSnapGarbage.txt"))).isFalse();

		// Delete agent and verify snapshot refs and DB rows are cleaned up.
		gitWorktreeService.deleteAgent("snap-agent");

		GitResult refsLeft = gitWorktreeService.runGitCommand(
				sandboxRepo,
				List.of("for-each-ref", "refs/arbiter/snapshots/snap-agent")
		);
		assertThat(refsLeft.output()).isEmpty();
		Integer rowCount = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM snapshots WHERE agent_id = 'snap-agent'",
				Integer.class
		);
		assertThat(rowCount).isZero();
	}

	private static void runGit(Path repoDir, String... args) throws Exception {
		String[] command = new String[args.length + 1];
		command[0] = "git";
		System.arraycopy(args, 0, command, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(command);
		pb.directory(repoDir.toFile());
		pb.redirectErrorStream(true);
		Process process = pb.start();
		String output;
		try (InputStream is = process.getInputStream()) {
			output = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
		}
		boolean finished = process.waitFor(10, TimeUnit.SECONDS);
		if (!finished || process.exitValue() != 0) {
			throw new IllegalStateException("git failed: " + output);
		}
	}

}

package io.arbiter.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.arbiter.db.DatabaseInitializer;
import io.arbiter.events.EventBus;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.GitWorktreeService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class MergePreflightAndRunnerTest {

	private GitWorktreeService createGitWorktreeService(Path tempDir, SingleConnectionDataSource ds) throws Exception {
		JdbcTemplate jdbc = new JdbcTemplate(ds);
		new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());
		EventBus eventBus = new EventBus(jdbc, new ObjectMapper());
		LeaseRegistry leaseRegistry = mock(LeaseRegistry.class);
		return new GitWorktreeService(
				jdbc,
				tempDir.resolve("worktrees").toString(),
				15_000L,
				leaseRegistry,
				eventBus,
				null
		);
	}

	private static Path initJavaSandboxRepo(Path repoDir, GitWorktreeService git) throws Exception {
		Files.createDirectories(repoDir.resolve("src"));
		runOrThrow(git, repoDir, List.of("init", "-b", "main"));
		runOrThrow(git, repoDir, List.of("config", "user.name", "Arbiter Test"));
		runOrThrow(git, repoDir, List.of("config", "user.email", "test@arbiter.local"));

		Files.writeString(repoDir.resolve("src/App.java"), """
				public class App {
					public static int add(int a, int b) {
						return a + b;
					}
				}
				""");
		runOrThrow(git, repoDir, List.of("add", "-A"));
		runOrThrow(git, repoDir, List.of("commit", "-m", "initial commit"));
		return repoDir;
	}

	private static void runOrThrow(GitWorktreeService git, Path dir, List<String> args) {
		GitWorktreeService.GitResult res = git.runGitCommand(dir, args);
		assertThat(res.exitCode())
				.withFailMessage("git %s failed: %s", args, res.output())
				.isZero();
	}

	@Test
	void preflightDetectsCleanAndConflictingBranchesWithoutMutatingRepo(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			GitWorktreeService git = createGitWorktreeService(tempDir, ds);
			Path repo = initJavaSandboxRepo(tempDir.resolve("repo"), git);
			String baseSha = git.runGitCommand(repo, List.of("rev-parse", "main")).output().trim();

			// Branch 1 modifies src/Helper.java (clean)
			runOrThrow(git, repo, List.of("checkout", "-b", "agent-clean", "main"));
			Files.writeString(repo.resolve("src/Helper.java"), """
					public class Helper {
						public static String greet() { return "hi"; }
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "add Helper"));

			// Branch 2 and 3 both modify line 3 of src/App.java incompatibly
			runOrThrow(git, repo, List.of("checkout", "-b", "agent-conflict-a", "main"));
			Files.writeString(repo.resolve("src/App.java"), """
					public class App {
						public static int add(int a, int b) {
							return a + b + 1;
						}
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "app +1"));

			runOrThrow(git, repo, List.of("checkout", "-b", "agent-conflict-b", "main"));
			Files.writeString(repo.resolve("src/App.java"), """
					public class App {
						public static int add(int a, int b) {
							return a + b + 2;
						}
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "app +2"));

			runOrThrow(git, repo, List.of("checkout", "main"));

			MergePreflightService preflight = new MergePreflightService(git);
			MergePreflightService.PreflightResult cleanRes = preflight.checkMergeability(repo, "main", "agent-clean");
			assertThat(cleanRes.clean()).isTrue();
			assertThat(cleanRes.conflictedFiles()).isEmpty();
			assertThat(cleanRes.treeOid()).isNotBlank();

			MergePreflightService.PreflightResult conflictRes = preflight.checkMergeability(
					repo,
					"agent-conflict-a",
					"agent-conflict-b"
			);
			assertThat(conflictRes.clean()).isFalse();
			assertThat(conflictRes.conflictedFiles()).containsExactly("src/App.java");

			// main must remain untouched at baseSha
			assertThat(git.runGitCommand(repo, List.of("rev-parse", "main")).output().trim()).isEqualTo(baseSha);
			assertThat(git.runGitCommand(repo, List.of("status", "--porcelain")).output()).isBlank();
		} finally {
			ds.destroy();
		}
	}

	@Test
	void runnerVerifiesJavacPassFailConflictTimeoutAndLeavesZeroSandboxes(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			GitWorktreeService git = createGitWorktreeService(tempDir, ds);
			Path repo = initJavaSandboxRepo(tempDir.resolve("repo"), git);
			String baseSha = git.runGitCommand(repo, List.of("rev-parse", "main")).output().trim();

			// agent-good adds valid Helper.java
			runOrThrow(git, repo, List.of("checkout", "-b", "arbiter/agent-good", "main"));
			Files.writeString(repo.resolve("src/Helper.java"), """
					public class Helper {
						public static int twice(int x) { return App.add(x, x); }
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "good change"));

			// agent-broken introduces compile error
			runOrThrow(git, repo, List.of("checkout", "-b", "arbiter/agent-broken", "main"));
			Files.writeString(repo.resolve("src/Broken.java"), """
					public class Broken {
						public static int bad() { return missingSymbol(); }
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "broken change"));

			// agent-conflict collides with main -> actually let's collide agent-conflict-1 and agent-conflict-2
			runOrThrow(git, repo, List.of("checkout", "-b", "arbiter/agent-c1", "main"));
			Files.writeString(repo.resolve("src/App.java"), """
					public class App {
						public static int add(int a, int b) {
							return a + b + 10;
						}
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "c1"));

			runOrThrow(git, repo, List.of("checkout", "-b", "arbiter/agent-c2", "main"));
			Files.writeString(repo.resolve("src/App.java"), """
					public class App {
						public static int add(int a, int b) {
							return a + b + 20;
						}
					}
					""");
			runOrThrow(git, repo, List.of("add", "-A"));
			runOrThrow(git, repo, List.of("commit", "-m", "c2"));

			runOrThrow(git, repo, List.of("checkout", "main"));

			MergeVerificationRunner runner = new MergeVerificationRunner(git);
			String javacCmd = "javac -d . src/*.java";

			// 1. Pass
			MergeVerificationRunner.VerificationOutcome passOutcome = runner.verifyBatch(
					repo,
					baseSha,
					List.of(new MergeVerificationRunner.CandidateBranch("agent-good", "arbiter/agent-good")),
					javacCmd,
					30
			);
			assertThat(passOutcome.status()).isEqualTo(MergeVerificationRunner.OutcomeStatus.PASS);
			assertThat(passOutcome.exitCode()).isZero();
			assertThat(passOutcome.timedOut()).isFalse();

			// 2. Build failed with captured compiler error tail
			MergeVerificationRunner.VerificationOutcome failOutcome = runner.verifyBatch(
					repo,
					baseSha,
					List.of(
							new MergeVerificationRunner.CandidateBranch("agent-good", "arbiter/agent-good"),
							new MergeVerificationRunner.CandidateBranch("agent-broken", "arbiter/agent-broken")
					),
					javacCmd,
					30
			);
			assertThat(failOutcome.status()).isEqualTo(MergeVerificationRunner.OutcomeStatus.BUILD_FAILED);
			assertThat(failOutcome.exitCode()).isNotZero();
			assertThat(failOutcome.timedOut()).isFalse();
			assertThat(failOutcome.errorTail()).contains("missingSymbol");

			// 3. Git merge conflict inside sandbox reports conflicting agent and file
			MergeVerificationRunner.VerificationOutcome conflictOutcome = runner.verifyBatch(
					repo,
					baseSha,
					List.of(
							new MergeVerificationRunner.CandidateBranch("agent-c1", "arbiter/agent-c1"),
							new MergeVerificationRunner.CandidateBranch("agent-c2", "arbiter/agent-c2")
					),
					javacCmd,
					30
			);
			assertThat(conflictOutcome.status()).isEqualTo(MergeVerificationRunner.OutcomeStatus.CONFLICT);
			assertThat(conflictOutcome.conflictingAgentId()).isEqualTo("agent-c2");
			assertThat(conflictOutcome.conflictedFiles()).containsExactly("src/App.java");

			// 4. Timeout kills descendant process cleanly and fails verification
			boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
			List<String> slowCmd = isWindows
					? List.of("ping", "-n", "10", "127.0.0.1")
					: List.of("ping", "-c", "10", "127.0.0.1");
			MergeVerificationRunner.VerificationOutcome timeoutOutcome = runner.verifyBatchWithCommandList(
					repo,
					baseSha,
					List.of(new MergeVerificationRunner.CandidateBranch("agent-good", "arbiter/agent-good")),
					slowCmd,
					1
			);
			assertThat(timeoutOutcome.status()).isEqualTo(MergeVerificationRunner.OutcomeStatus.BUILD_FAILED);
			assertThat(timeoutOutcome.timedOut()).isTrue();

			// Zero leftover sandbox directories or git worktree registrations
			assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();
			String worktreeList = git.runGitCommand(repo, List.of("worktree", "list")).output();
			assertThat(worktreeList.lines().count()).isEqualTo(1L);
		} finally {
			ds.destroy();
		}
	}

}

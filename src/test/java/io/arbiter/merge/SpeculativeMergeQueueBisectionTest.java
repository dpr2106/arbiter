package io.arbiter.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.arbiter.db.DatabaseInitializer;
import io.arbiter.events.ArbiterEvent;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class SpeculativeMergeQueueBisectionTest {

	private static final String JAVAC_CMD = "javac -d . src/*.java";

	private record Harness(
			JdbcTemplate jdbc,
			EventBus eventBus,
			GitWorktreeService gitWorktreeService,
			PolicyViolationRegistry violationRegistry,
			MergeQueueRepository repository,
			SpeculativeMergeQueueService service
	) {
	}

	private Harness createHarness(Path tempDir, SingleConnectionDataSource ds) throws Exception {
		JdbcTemplate jdbc = new JdbcTemplate(ds);
		new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());
		ObjectMapper mapper = new ObjectMapper();
		EventBus eventBus = new EventBus(jdbc, mapper);
		LeaseRegistry leaseRegistry = mock(LeaseRegistry.class);
		GitWorktreeService git = new GitWorktreeService(
				jdbc,
				tempDir.resolve("worktrees").toString(),
				15_000L,
				leaseRegistry,
				eventBus,
				null
		);
		PolicyViolationRegistry violationRegistry = new PolicyViolationRegistry(jdbc);
		violationRegistry.run(new DefaultApplicationArguments());
		MergeQueueRepository repository = new MergeQueueRepository(jdbc, mapper);
		MergePreflightService preflight = new MergePreflightService(git);
		MergeVerificationRunner runner = new MergeVerificationRunner(git);
		ArbiterPolicyLoader policyLoader = new ArbiterPolicyLoader();
		SpeculativeMergeQueueService service = new SpeculativeMergeQueueService(
				repository,
				preflight,
				runner,
				git,
				policyLoader,
				violationRegistry,
				eventBus
		);
		return new Harness(jdbc, eventBus, git, violationRegistry, repository, service);
	}

	private static Path initJavaRepo(Path repoDir, GitWorktreeService git) throws Exception {
		Files.createDirectories(repoDir.resolve("src"));
		runOrThrow(git, repoDir, List.of("init", "-b", "main"));
		runOrThrow(git, repoDir, List.of("config", "user.name", "Arbiter Test"));
		runOrThrow(git, repoDir, List.of("config", "user.email", "test@arbiter.local"));
		Files.writeString(repoDir.resolve("arbiter.yml"), """
				mergeQueue:
				  verifyCommand: "javac -d . src/*.java"
				  verifyTimeoutSeconds: 30
				  maxBatchSize: 8
				  requireCleanPolicies: true
				""");
		Files.writeString(repoDir.resolve("src/BaseService.java"), """
				public class BaseService {
					public static int calc(int a, int b) {
						return a + b;
					}
				}
				""");
		runOrThrow(git, repoDir, List.of("add", "-A"));
		runOrThrow(git, repoDir, List.of("commit", "-m", "initial commit"));
		return repoDir;
	}

	private static void commitFileOnNewBranch(
			GitWorktreeService git,
			Path repo,
			String branchName,
			String relPath,
			String content,
			String message
	) throws Exception {
		runOrThrow(git, repo, List.of("checkout", "-b", branchName, "main"));
		Path target = repo.resolve(relPath);
		Files.createDirectories(target.getParent());
		Files.writeString(target, content);
		runOrThrow(git, repo, List.of("add", "-A"));
		runOrThrow(git, repo, List.of("commit", "-m", message));
		runOrThrow(git, repo, List.of("checkout", "main"));
	}

	private static void runOrThrow(GitWorktreeService git, Path dir, List<String> args) {
		GitWorktreeService.GitResult res = git.runGitCommand(dir, args);
		assertThat(res.exitCode())
				.withFailMessage("git %s failed: %s", args, res.output())
				.isZero();
	}

	@Test
	void fastBatchPassMergesThreeCleanBranchesInSingleStep(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			Harness h = createHarness(tempDir, ds);
			Path repo = initJavaRepo(tempDir.resolve("repo-fast"), h.gitWorktreeService());

			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-1", "src/ModA.java",
					"public class ModA { public static int v() { return BaseService.calc(1, 2); } }", "add ModA");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-2", "src/ModB.java",
					"public class ModB { public static int v() { return BaseService.calc(3, 4); } }", "add ModB");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-3", "src/ModC.java",
					"public class ModC { public static int v() { return BaseService.calc(5, 6); } }", "add ModC");

			h.service().enqueue(repo.toString(), "agent-1", "arbiter/agent-1", "main");
			h.service().enqueue(repo.toString(), "agent-2", "arbiter/agent-2", "main");
			h.service().enqueue(repo.toString(), "agent-3", "arbiter/agent-3", "main");

			MergeRunRecord run = h.service().processQueue(repo.toString(), "main", null);

			assertThat(run.mergedAgentIds()).containsExactly("agent-1", "agent-2", "agent-3");
			assertThat(run.blamedAgentIds()).isEmpty();
			assertThat(run.bisectSteps()).hasSize(1);
			assertThat(run.bisectSteps().getFirst().outcome()).isEqualTo("PASS");
			assertThat(run.preMergeSnapshotRef()).startsWith("refs/arbiter/snapshots/pre-merge/");
			assertThat(Files.exists(repo.resolve("src/ModA.java"))).isTrue();
			assertThat(Files.exists(repo.resolve("src/ModB.java"))).isTrue();
			assertThat(Files.exists(repo.resolve("src/ModC.java"))).isTrue();
			assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();

			List<ArbiterEvent> events = h.eventBus().queryEvents(20, null, null);
			assertThat(events).extracting(ArbiterEvent::type)
					.contains(
							ArbiterEventType.MERGE_BATCH_STARTED.name(),
							ArbiterEventType.MERGE_RUN_COMPLETED.name()
					);
		} finally {
			ds.destroy();
		}
	}

	@Test
	void binarySplitBisectionIsolatesSingleBrokenBranchAndMergesOtherThree(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			Harness h = createHarness(tempDir, ds);
			Path repo = initJavaRepo(tempDir.resolve("repo-bisect"), h.gitWorktreeService());

			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-a", "src/FeatA.java",
					"public class FeatA { public static int a() { return 1; } }", "feat A");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-b", "src/FeatB.java",
					"public class FeatB { public static int b() { return 2; } }", "feat B");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-c", "src/FeatC.java",
					"public class FeatC { public static int c() { return undefinedMethod(); } }", "broken C");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-d", "src/FeatD.java",
					"public class FeatD { public static int d() { return 4; } }", "feat D");

			h.service().enqueue(repo.toString(), "agent-a", "arbiter/agent-a", "main");
			h.service().enqueue(repo.toString(), "agent-b", "arbiter/agent-b", "main");
			MergeQueueEntry cEntry = h.service().enqueue(repo.toString(), "agent-c", "arbiter/agent-c", "main");
			h.service().enqueue(repo.toString(), "agent-d", "arbiter/agent-d", "main");

			MergeRunRecord run = h.service().processQueue(repo.toString(), "main", JAVAC_CMD);

			assertThat(run.mergedAgentIds()).containsExactly("agent-a", "agent-b", "agent-d");
			assertThat(run.blamedAgentIds()).containsExactly("agent-c");
			assertThat(run.bisectSteps().size()).isLessThanOrEqualTo(6);

			MergeQueueEntry updatedC = h.repository().getEntry(cEntry.entryId());
			assertThat(updatedC.status()).isEqualTo(MergeQueueStatus.FAILED_VERIFICATION);
			assertThat(updatedC.errorTail()).contains("undefinedMethod");
			assertThat(Files.exists(repo.resolve("src/FeatA.java"))).isTrue();
			assertThat(Files.exists(repo.resolve("src/FeatB.java"))).isTrue();
			assertThat(Files.exists(repo.resolve("src/FeatC.java"))).isFalse();
			assertThat(Files.exists(repo.resolve("src/FeatD.java"))).isTrue();
			assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();
		} finally {
			ds.destroy();
		}
	}

	@Test
	void pairwiseInteractionFailureDetectsSignatureDriftBetweenCompatibleSingleBranches(@TempDir Path tempDir)
			throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			Harness h = createHarness(tempDir, ds);
			Path repo = initJavaRepo(tempDir.resolve("repo-interact"), h.gitWorktreeService());

			// agent-def changes BaseService.calc to require 3 parameters (compiles cleanly alone against main)
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-def", "src/BaseService.java", """
					public class BaseService {
						public static int calc(int a, int b, int c) {
							return a + b + c;
						}
					}
					""", "change calc arity to 3");

			// agent-caller adds Caller.java invoking old 2-arg calc (compiles cleanly alone against main!)
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-caller", "src/Caller.java", """
					public class Caller {
						public static int run() {
							return BaseService.calc(10, 20);
						}
					}
					""", "call old 2-arg calc");

			MergeQueueEntry defEntry = h.service().enqueue(repo.toString(), "agent-def", "arbiter/agent-def", "main");
			MergeQueueEntry callerEntry = h.service().enqueue(repo.toString(), "agent-caller", "arbiter/agent-caller", "main");

			MergeRunRecord run = h.service().processQueue(repo.toString(), "main", JAVAC_CMD);

			assertThat(run.mergedAgentIds()).containsExactly("agent-def");
			assertThat(run.blamedAgentIds()).containsExactly("agent-caller");

			MergeQueueEntry mergedDef = h.repository().getEntry(defEntry.entryId());
			MergeQueueEntry blamedCaller = h.repository().getEntry(callerEntry.entryId());
			assertThat(mergedDef.status()).isEqualTo(MergeQueueStatus.MERGED);
			assertThat(blamedCaller.status()).isEqualTo(MergeQueueStatus.INTERACTION_FAILURE);
			assertThat(blamedCaller.interactingAgentId()).isEqualTo("agent-def");
			assertThat(blamedCaller.errorTail()).contains("calc");
		} finally {
			ds.destroy();
		}
	}

	@Test
	void conflictingBranchIsIsolatedWhileCleanBranchesMerge(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			Harness h = createHarness(tempDir, ds);
			Path repo = initJavaRepo(tempDir.resolve("repo-conflict"), h.gitWorktreeService());

			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-ok1", "src/Ok1.java",
					"public class Ok1 {}", "ok1");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-conflict", "src/BaseService.java", """
					public class BaseService {
						public static int calc(int a, int b) {
							return a * b + 99;
						}
					}
					""", "conflict candidate");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-ok2", "src/Ok2.java",
					"public class Ok2 {}", "ok2");

			// Advance main on src/BaseService.java so agent-conflict conflicts directly against main
			Files.writeString(repo.resolve("src/BaseService.java"), """
					public class BaseService {
						public static int calc(int a, int b) {
							return (a + b) * 2;
						}
					}
					""");
			runOrThrow(h.gitWorktreeService(), repo, List.of("add", "-A"));
			runOrThrow(h.gitWorktreeService(), repo, List.of("commit", "-m", "advance main calc"));

			h.service().enqueue(repo.toString(), "agent-ok1", "arbiter/agent-ok1", "main");
			MergeQueueEntry conflictEntry = h.service().enqueue(
					repo.toString(),
					"agent-conflict",
					"arbiter/agent-conflict",
					"main"
			);
			h.service().enqueue(repo.toString(), "agent-ok2", "arbiter/agent-ok2", "main");

			MergeRunRecord run = h.service().processQueue(repo.toString(), "main", JAVAC_CMD);

			assertThat(run.mergedAgentIds()).containsExactly("agent-ok1", "agent-ok2");
			assertThat(run.blamedAgentIds()).containsExactly("agent-conflict");
			MergeQueueEntry updatedConflict = h.repository().getEntry(conflictEntry.entryId());
			assertThat(updatedConflict.status()).isEqualTo(MergeQueueStatus.CONFLICT);
			assertThat(updatedConflict.blameReason()).contains("src/BaseService.java");
			assertThat(Files.exists(repo.resolve(".arbiter/merge-sandboxes"))).isFalse();
		} finally {
			ds.destroy();
		}
	}

	@Test
	void policyGateRejectsFrozenOrViolatingAgentsCancelAndPersistsAcrossRestart(@TempDir Path tempDir)
			throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			Harness h = createHarness(tempDir, ds);
			Path repo = initJavaRepo(tempDir.resolve("repo-policy"), h.gitWorktreeService());

			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-violator", "src/V.java",
					"public class V {}", "violator change");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-clean", "src/Clean.java",
					"public class Clean {}", "clean change");
			commitFileOnNewBranch(h.gitWorktreeService(), repo, "arbiter/agent-cancel", "src/Cancel.java",
					"public class Cancel {}", "cancel change");

			// Record an OPEN FREEZE policy violation for agent-violator -> enqueue must reject with 409 CONFLICT
			h.violationRegistry().recordFindings(
					"agent-violator",
					repo.toString(),
					List.of(new PolicyFinding(
							PolicyRuleType.SECRET_DETECTED,
							"CRITICAL",
							PolicyAction.FREEZE,
							"src/V.java",
							"Simulated token leak",
							"tok_***_redacted",
							"fp-1"
					))
			);

			assertThatThrownBy(() -> h.service().enqueue(
					repo.toString(),
					"agent-violator",
					"arbiter/agent-violator",
					"main"
			))
					.isInstanceOf(WorktreeException.class)
					.satisfies(ex -> assertThat(((WorktreeException) ex).getStatus()).isEqualTo(HttpStatus.CONFLICT));

			// Enqueue agent-cancel and cancel while QUEUED
			MergeQueueEntry cancelEntry = h.service().enqueue(
					repo.toString(),
					"agent-cancel",
					"arbiter/agent-cancel",
					"main"
			);
			MergeQueueEntry cancelled = h.service().cancel(cancelEntry.entryId());
			assertThat(cancelled.status()).isEqualTo(MergeQueueStatus.CANCELLED);

			// Enqueue agent-clean and merge it
			MergeQueueEntry cleanEntry = h.service().enqueue(
					repo.toString(),
					"agent-clean",
					"arbiter/agent-clean",
					"main"
			);
			MergeRunRecord run = h.service().processQueue(repo.toString(), "main", JAVAC_CMD);
			assertThat(run.mergedAgentIds()).containsExactly("agent-clean");

			// Cannot cancel an already MERGED entry
			assertThatThrownBy(() -> h.service().cancel(cleanEntry.entryId()))
					.isInstanceOf(WorktreeException.class)
					.satisfies(ex -> assertThat(((WorktreeException) ex).getStatus()).isEqualTo(HttpStatus.CONFLICT));

			// Re-instantiate service/repository (simulating restart) and verify SQLite state survived
			Harness reloaded = createHarness(tempDir, ds);
			assertThat(reloaded.service().listEntries(repo.toString(), "main", MergeQueueStatus.MERGED))
					.extracting(MergeQueueEntry::agentId)
					.containsExactly("agent-clean");
			assertThat(reloaded.service().listRuns(repo.toString(), 10))
					.extracting(MergeRunRecord::runId)
					.containsExactly(run.runId());
			assertThat(h.gitWorktreeService().runGitCommand(repo, List.of("worktree", "list")).output().lines().count())
					.isEqualTo(1L);
		} finally {
			ds.destroy();
		}
	}

}

package io.arbiter.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.hooks.GitHookEvaluationService;
import io.arbiter.hooks.HookEvaluationRequest;
import io.arbiter.hooks.HookEvaluationResult;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.merge.SpeculativeMergeQueueService;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.runner.AgentRunnerService;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditTrailIntegrationTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-audit-it.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private AgentRunnerService agentRunnerService;

	@Autowired
	private WorktreeWatcherService worktreeWatcherService;

	@Autowired
	private PolicyViolationRegistry violationRegistry;

	@Autowired
	private SnapshotService snapshotService;

	@Autowired
	private GitHookEvaluationService hookEvaluationService;

	@Autowired
	private SpeculativeMergeQueueService mergeQueueService;

	@Autowired
	private AuditLedgerService auditLedgerService;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Test
	void lifecycleSecretViolationHookBlockSnapshotAndMergeEmitValidRedactedAuditChain() throws Exception {
		Path repo = tempDir.resolve("audit-repo");
		Files.createDirectories(repo.resolve("src"));
		runGit(repo, "init", "-b", "main");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "test@arbiter.local");
		Files.writeString(repo.resolve("src/Base.java"), "public class Base { public static int v() { return 1; } }\n");
		Files.writeString(repo.resolve(".env"), "MODE=dev\n");
		runGit(repo, "add", "-A");
		runGit(repo, "commit", "-m", "initial commit");

		// 1. Direct secret redaction check
		String rawSecret = "AKIA" + "9X7M4K2P8Q5R3T6W";
		String rawGhp = "ghp_" + "AbCdEfGhIjKlMnOpQrStUvWxYz123456";
		auditLedgerService.record(
				repo.toString(),
				"audit-agent-manual",
				"test-actor",
				AuditAction.POLICY_VIOLATION,
				"BLOCKED",
				"secret:" + rawSecret,
				Map.of("leaked", "token=" + rawGhp, "nested", List.of(rawSecret))
		);

		// 2. Real agent creation, freeze, resume, snapshot, and secret violation
		AgentRecord agentSecret = gitWorktreeService.createAgent(
				new CreateAgentRequest("audit-sec", repo.toString(), null)
		);
		Files.writeString(Path.of(agentSecret.worktreePath()).resolve("src/Leak.java"),
				"public class Leak { static String K = \"" + rawSecret + "\"; }\n");
		worktreeWatcherService.triggerScan();

		List<PolicyViolationRecord> violations = violationRegistry.listViolations("OPEN", "audit-sec", null);
		assertThat(violations).isNotEmpty();
		assertThat(gitWorktreeService.getAgent("audit-sec").status()).isEqualTo("FROZEN");

		// Stage Leak.java and trigger pre-commit hook -> HOOK_BLOCKED
		runGit(Path.of(agentSecret.worktreePath()), "add", "src/Leak.java");
		HookEvaluationResult blockedHook = hookEvaluationService.evaluate(
				new HookEvaluationRequest("PRE_COMMIT", repo.toString(), agentSecret.worktreePath(), agentSecret.branchName())
		);
		assertThat(blockedHook.allowed()).isFalse();

		// Clean agent: create snapshot + modify + restore -> SNAPSHOT_RESTORED + HOOK_ALLOWED
		AgentRecord agentClean = gitWorktreeService.createAgent(
				new CreateAgentRequest("audit-clean", repo.toString(), null)
		);
		SnapshotRecord snap = snapshotService.createSnapshot("audit-clean", "checkpoint");
		Files.writeString(Path.of(agentClean.worktreePath()).resolve("src/Good.java"),
				"public class Good { public static int ok() { return Base.v(); } }\n");
		snapshotService.restoreSnapshot("audit-clean", snap.snapshotId());

		// Commit clean & broken feature branches and run merge queue -> MERGE_ENQUEUED, MERGE_CULPRIT_BLAMED, MERGE_RUN_COMPLETED
		AgentRecord agentBroken = gitWorktreeService.createAgent(
				new CreateAgentRequest("audit-broken", repo.toString(), null)
		);
		Path cleanWt = Path.of(agentClean.worktreePath());
		Files.writeString(cleanWt.resolve("src/Good.java"),
				"public class Good { public static int ok() { return Base.v(); } }\n");
		runGit(cleanWt, "add", "src/Good.java");
		HookEvaluationResult allowedHook = hookEvaluationService.evaluate(
				new HookEvaluationRequest("PRE_COMMIT", repo.toString(), cleanWt.toString(), agentClean.branchName())
		);
		assertThat(allowedHook.allowed()).isTrue();
		runGit(cleanWt, "commit", "-m", "good change");

		Path brokenWt = Path.of(agentBroken.worktreePath());
		Files.writeString(brokenWt.resolve("src/Broken.java"),
				"public class Broken { public static int bad() { return missing(); } }\n");
		runGit(brokenWt, "add", "-A");
		runGit(brokenWt, "commit", "-m", "broken change");

		// Clean up policy violator worktree/agent after verifying its audit trail
		mergeQueueService.enqueue(repo.toString(), "audit-clean", agentClean.branchName(), "main");
		mergeQueueService.enqueue(repo.toString(), "audit-broken", agentBroken.branchName(), "main");
		MergeRunRecord run = mergeQueueService.processQueue(repo.toString(), "main", "javac -d . src/*.java");
		assertThat(run.mergedAgentIds()).containsExactly("audit-clean");
		assertThat(run.blamedAgentIds()).containsExactly("audit-broken");

		// Resume audit-sec briefly to verify AGENT_RESUMED then delete test agents
		agentRunnerService.resumeAgent("audit-sec");
		gitWorktreeService.deleteAgent("audit-sec");
		gitWorktreeService.deleteAgent("audit-clean");
		gitWorktreeService.deleteAgent("audit-broken");

		// Verify entire audit_ledger hash chain is valid and NEVER contains any raw secret
		AuditChainVerification verification = auditLedgerService.verifyChain();
		assertThat(verification.valid()).isTrue();
		assertThat(verification.totalEntries()).isGreaterThanOrEqualTo(10L);

		List<AuditEntry> entries = auditLedgerService.query(repo.toString(), null, null, 100);
		assertThat(entries).extracting(AuditEntry::action).contains(
				AuditAction.AGENT_CREATED,
				AuditAction.AGENT_FROZEN,
				AuditAction.AGENT_RESUMED,
				AuditAction.POLICY_VIOLATION,
				AuditAction.HOOK_BLOCKED,
				AuditAction.HOOK_ALLOWED,
				AuditAction.SNAPSHOT_RESTORED,
				AuditAction.MERGE_ENQUEUED,
				AuditAction.MERGE_CULPRIT_BLAMED,
				AuditAction.MERGE_RUN_COMPLETED
		);

		List<String> allPayloads = jdbcTemplate.queryForList(
				"SELECT COALESCE(resource_ref, '') || '|' || details_json FROM audit_ledger",
				String.class
		);
		for (String payload : allPayloads) {
			assertThat(payload).doesNotContain(rawSecret);
			assertThat(payload).doesNotContain(rawGhp);
		}
	}

	private void runGit(Path dir, String... args) {
		GitWorktreeService.GitResult res = gitWorktreeService.runGitCommand(dir, List.of(args));
		assertThat(res.exitCode())
				.withFailMessage("git %s failed: %s", List.of(args), res.output())
				.isZero();
	}

}

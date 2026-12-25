package io.arbiter.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerRepository;
import io.arbiter.db.DatabaseInitializer;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.merge.BisectStepRecord;
import io.arbiter.merge.MergeQueueEntry;
import io.arbiter.merge.MergeQueueRepository;
import io.arbiter.merge.MergeQueueStatus;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.worktree.GitWorktreeService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class AgentTelemetryServiceTest {

	@Test
	void emptyDatabaseProducesCleanZeroMetricsAndValidGenesisAudit(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("empty.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			LeaseRegistry leaseRegistry = new LeaseRegistry(jdbc, 0);
			leaseRegistry.run(new DefaultApplicationArguments());
			PolicyViolationRegistry violationRegistry = new PolicyViolationRegistry(jdbc);
			violationRegistry.run(new DefaultApplicationArguments());
			MergeQueueRepository mergeQueueRepo = new MergeQueueRepository(jdbc, new ObjectMapper());
			AuditLedgerRepository auditRepo = new AuditLedgerRepository(jdbc);
			GitWorktreeService gitWorktreeService = new GitWorktreeService(
					jdbc, tempDir.resolve("worktrees").toString(), 5000L
			);

			AgentTelemetryService telemetryService = new AgentTelemetryService(
					gitWorktreeService,
					leaseRegistry,
					violationRegistry,
					mergeQueueRepo,
					auditRepo,
					jdbc
			);

			TelemetrySnapshot snap = telemetryService.snapshot(null);
			assertThat(snap.activeAgents()).isZero();
			assertThat(snap.frozenAgents()).isZero();
			assertThat(snap.completedAgents()).isZero();
			assertThat(snap.openLineConflicts()).isZero();
			assertThat(snap.openSemanticConflicts()).isZero();
			assertThat(snap.policyMetrics().totalViolations()).isZero();
			assertThat(snap.mergeQueueMetrics().totalRuns()).isZero();
			assertThat(snap.auditIntegrity().valid()).isTrue();
			assertThat(snap.auditIntegrity().headHash()).isEqualTo(AuditLedgerRepository.GENESIS_HASH);
			assertThat(snap.agentScorecards()).isEmpty();
			assertThat(AgentTelemetryService.computeReliabilityScore("ACTIVE", 0, 0, 0, 0, 0)).isEqualTo(100.0);
		} finally {
			ds.destroy();
		}
	}

	@Test
	void aggregatesScorecardsConflictsPoliciesMergeBisectionAndAuditIntegrity(@TempDir Path tempDir)
			throws Exception {
		Path dbPath = tempDir.resolve("populated.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			LeaseRegistry leaseRegistry = new LeaseRegistry(jdbc, 0);
			leaseRegistry.run(new DefaultApplicationArguments());
			PolicyViolationRegistry violationRegistry = new PolicyViolationRegistry(jdbc);
			violationRegistry.run(new DefaultApplicationArguments());
			MergeQueueRepository mergeQueueRepo = new MergeQueueRepository(jdbc, new ObjectMapper());
			AuditLedgerRepository auditRepo = new AuditLedgerRepository(jdbc);
			GitWorktreeService gitWorktreeService = new GitWorktreeService(
					jdbc, tempDir.resolve("worktrees").toString(), 5000L
			);

			Path repoA = tempDir.resolve("repo-a");
			Path repoB = tempDir.resolve("repo-b");
			Files.createDirectories(repoA);
			Files.createDirectories(repoB);
			String normRepoA = LeaseRegistry.normalizeRepoPath(repoA.toString());
			String now = Instant.now().toString();

			// Agents in repoA and repoB
			jdbc.update(
					"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
					"agent-1", repoA.toString(), "arbiter/agent-1", tempDir.resolve("wt1").toString(), "COMPLETED", now
			);
			jdbc.update(
					"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
					"agent-2", repoA.toString(), "arbiter/agent-2", tempDir.resolve("wt2").toString(), "FROZEN", now
			);
			jdbc.update(
					"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
					"agent-3", repoA.toString(), "arbiter/agent-3", tempDir.resolve("wt3").toString(), "ACTIVE", now
			);
			jdbc.update(
					"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
					"agent-other", repoB.toString(), "arbiter/agent-other", tempDir.resolve("wt4").toString(), "ACTIVE", now
			);

			// Line + Semantic conflicts in repoA (plus 1 in repoB to test repo filtering)
			jdbc.update(
					"""
					INSERT INTO conflicts (
						conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
						owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at,
						conflict_type, symbol_name, related_file_path, severity
					) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					""",
					"c-line", normRepoA, "src/A.java", "agent-1", "agent-2",
					"10-20", "15-25", "+a", "+b", "OPEN", now, "LINE_HUNK", null, null, "HIGH"
			);
			jdbc.update(
					"""
					INSERT INTO conflicts (
						conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
						owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at,
						conflict_type, symbol_name, related_file_path, severity
					) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					""",
					"c-sem", normRepoA, "src/Auth.java", "agent-1", "agent-3",
					"5-8", "12-14", "+sig", "+call", "OPEN", now, "SIGNATURE_DRIFT",
					"Auth.login", "src/Order.java", "CRITICAL"
			);

			// Policy violations in repoA
			violationRegistry.recordFindings("agent-2", repoA.toString(), List.of(
					new PolicyFinding(PolicyRuleType.SECRET_DETECTED, "CRITICAL", PolicyAction.FREEZE,
							"src/Leak.java", "Secret leaked", "AKIA***T6W", "fp-sec"),
					new PolicyFinding(PolicyRuleType.PROTECTED_PATH, "HIGH", PolicyAction.FREEZE,
							".env", "Protected path", null, "fp-env")
			));
			violationRegistry.recordFindings("agent-3", repoA.toString(), List.of(
					new PolicyFinding(PolicyRuleType.EDIT_LOOP, "MEDIUM", PolicyAction.WARN,
							"src/Loop.java", "Edit oscillation", null, "fp-loop")
			));

			// Auto-freeze audit entries in repoA
			auditRepo.append(repoA.toString(), "agent-2", "policy-engine", AuditAction.AGENT_FROZEN,
					"FROZEN", ".env", "{}");
			auditRepo.append(repoA.toString(), "agent-3", "watcher", AuditAction.AGENT_FROZEN,
					"FROZEN", "src/Order.java", "{}");

			// Merge queue entries + run in repoA
			MergeQueueEntry mq1 = mergeQueueRepo.enqueue(repoA.toString(), "agent-1", "arbiter/agent-1", "main");
			MergeQueueEntry mq2 = mergeQueueRepo.enqueue(repoA.toString(), "agent-2", "arbiter/agent-2", "main");
			MergeQueueEntry mq3 = mergeQueueRepo.enqueue(repoA.toString(), "agent-3", "arbiter/agent-3", "main");
			mergeQueueRepo.updateStatusesBatch(List.of(
					new MergeQueueRepository.StatusUpdate(mq1.entryId(), MergeQueueStatus.MERGED, null, null, null),
					new MergeQueueRepository.StatusUpdate(mq2.entryId(), MergeQueueStatus.FAILED_VERIFICATION,
							"Compile error", null, "javac error"),
					new MergeQueueRepository.StatusUpdate(mq3.entryId(), MergeQueueStatus.INTERACTION_FAILURE,
							"Signature mismatch", "agent-1", "missing arg")
			));
			mergeQueueRepo.enqueue(repoA.toString(), "agent-1", "arbiter/agent-1-followup", "main");

			mergeQueueRepo.saveRun(new MergeRunRecord(
					"run-telemetry",
					normRepoA,
					"main",
					now,
					now,
					"javac -d . src/*.java",
					"refs/arbiter/snapshots/pre-merge/run-telemetry",
					List.of("agent-1"),
					List.of("agent-2", "agent-3"),
					List.of(
							new BisectStepRecord(1, List.of("agent-1", "agent-2", "agent-3"), "BUILD_FAILED", 10L, "fail"),
							new BisectStepRecord(2, List.of("agent-1"), "PASS", 5L, "pass")
					),
					"Merged 1, blamed 2"
			));

			AgentTelemetryService telemetryService = new AgentTelemetryService(
					gitWorktreeService,
					leaseRegistry,
					violationRegistry,
					mergeQueueRepo,
					auditRepo,
					jdbc
			);

			TelemetrySnapshot snapA = telemetryService.snapshot(repoA.toString());
			assertThat(snapA.repoKey()).isEqualTo(normRepoA);
			assertThat(snapA.activeAgents()).isEqualTo(1);
			assertThat(snapA.frozenAgents()).isEqualTo(1);
			assertThat(snapA.completedAgents()).isEqualTo(1);
			assertThat(snapA.openLineConflicts()).isEqualTo(1);
			assertThat(snapA.openSemanticConflicts()).isEqualTo(1);

			assertThat(snapA.policyMetrics().totalViolations()).isEqualTo(3);
			assertThat(snapA.policyMetrics().openViolations()).isEqualTo(3);
			assertThat(snapA.policyMetrics().secretsBlocked()).isEqualTo(1);
			assertThat(snapA.policyMetrics().protectedPathsBlocked()).isEqualTo(1);
			assertThat(snapA.policyMetrics().loopBreakerTriggers()).isEqualTo(1);
			assertThat(snapA.policyMetrics().autoFreezes()).isEqualTo(2);

			assertThat(snapA.mergeQueueMetrics().totalRuns()).isEqualTo(1);
			assertThat(snapA.mergeQueueMetrics().totalMergedBranches()).isEqualTo(1);
			assertThat(snapA.mergeQueueMetrics().totalBlamedBranches()).isEqualTo(2);
			assertThat(snapA.mergeQueueMetrics().interactionFailuresCaught()).isEqualTo(1);
			assertThat(snapA.mergeQueueMetrics().totalBisectSteps()).isEqualTo(2);
			assertThat(snapA.mergeQueueMetrics().queuedNow()).isEqualTo(1);

			assertThat(snapA.auditIntegrity().valid()).isTrue();
			assertThat(snapA.auditIntegrity().totalEntries()).isEqualTo(2L);

			assertThat(snapA.agentScorecards()).hasSize(3);
			AgentScorecard s1 = snapA.agentScorecards().stream()
					.filter(s -> s.agentId().equals("agent-1")).findFirst().orElseThrow();
			assertThat(s1.mergesSucceeded()).isEqualTo(1);
			assertThat(s1.reliabilityScore()).isEqualTo(100.0);

			AgentScorecard s2 = snapA.agentScorecards().stream()
					.filter(s -> s.agentId().equals("agent-2")).findFirst().orElseThrow();
			assertThat(s2.conflictsCount()).isEqualTo(1);
			assertThat(s2.totalViolationsCount()).isEqualTo(2);
			assertThat(s2.mergesBlamed()).isEqualTo(1);
			assertThat(s2.reliabilityScore()).isLessThan(50.0);

			AgentScorecard s3 = snapA.agentScorecards().stream()
					.filter(s -> s.agentId().equals("agent-3")).findFirst().orElseThrow();
			assertThat(s3.interactionFailures()).isEqualTo(1);
			assertThat(s3.conflictsCount()).isEqualTo(1);
			assertThat(s3.reliabilityScore()).isLessThan(s1.reliabilityScore());

			// Unfiltered snapshot sees all 4 agents
			assertThat(telemetryService.snapshot(null).activeAgents()).isEqualTo(2);
		} finally {
			ds.destroy();
		}
	}

}

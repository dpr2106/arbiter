package io.arbiter.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.db.DatabaseInitializer;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.merge.BisectStepRecord;
import io.arbiter.merge.MergeQueueRepository;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.metrics.AgentTelemetryService;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.worktree.GitWorktreeService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class IncidentReportServiceTest {

	@Test
	void emptyDatabaseProducesSafeJsonAndMarkdownReport(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("report-empty.db");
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
			AuditLedgerService auditService = new AuditLedgerService(auditRepo, new ObjectMapper());
			GitWorktreeService gitWorktreeService = new GitWorktreeService(
					jdbc, tempDir.resolve("worktrees").toString(), 5000L
			);
			AgentTelemetryService telemetryService = new AgentTelemetryService(
					gitWorktreeService, leaseRegistry, violationRegistry, mergeQueueRepo, auditRepo, jdbc
			);
			IncidentReportService reportService = new IncidentReportService(
					telemetryService, auditService, violationRegistry, mergeQueueRepo
			);

			IncidentReport report = reportService.generateReport(null, 50);
			assertThat(report.auditIntegrity().valid()).isTrue();
			assertThat(report.recentViolations()).isEmpty();
			assertThat(report.recentMergeRuns()).isEmpty();
			assertThat(report.recentAuditEntries()).isEmpty();

			String markdown = reportService.renderMarkdown(report);
			assertThat(markdown).contains("# Arbiter Incident & Telemetry Report");
			assertThat(markdown).contains("**VALID**");
			assertThat(markdown).contains("Agent Reliability Scorecards");
			assertThat(markdown).contains("Policy & Secret Firewall Summary");
			assertThat(markdown).contains("Speculative Merge Queue & Bisection History");
			assertThat(markdown).contains("Recent Tamper-Evident Audit Receipts");
		} finally {
			ds.destroy();
		}
	}

	@Test
	void reportExportsAllSectionsAndRedactsAnySensitiveValues(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("report-full.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			LeaseRegistry leaseRegistry = new LeaseRegistry(jdbc, 0);
			leaseRegistry.run(new DefaultApplicationArguments());
			PolicyViolationRegistry violationRegistry = new PolicyViolationRegistry(jdbc);
			violationRegistry.run(new DefaultApplicationArguments());
			ObjectMapper mapper = new ObjectMapper();
			MergeQueueRepository mergeQueueRepo = new MergeQueueRepository(jdbc, mapper);
			AuditLedgerRepository auditRepo = new AuditLedgerRepository(jdbc);
			AuditLedgerService auditService = new AuditLedgerService(auditRepo, mapper);
			GitWorktreeService gitWorktreeService = new GitWorktreeService(
					jdbc, tempDir.resolve("worktrees").toString(), 5000L
			);

			Path repo = tempDir.resolve("repo");
			Files.createDirectories(repo);
			String now = Instant.now().toString();
			jdbc.update(
					"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
					"agent-a", repo.toString(), "arbiter/agent-a", tempDir.resolve("wt-a").toString(), "FROZEN", now
			);

			String rawSecret = "AKIA" + "9X7M4K2P8Q5R3T6W";
			violationRegistry.recordFindings("agent-a", repo.toString(), List.of(
					new PolicyFinding(
							PolicyRuleType.SECRET_DETECTED,
							"CRITICAL",
							PolicyAction.FREEZE,
							"src/Config.java",
							"Credential leak containing " + rawSecret,
							"key=" + rawSecret,
							"fp-leak"
					)
			));
			auditService.record(repo.toString(), "agent-a", "policy-engine", AuditAction.POLICY_VIOLATION,
					"FREEZE", "src/Config.java", Map.of("detail", rawSecret));
			mergeQueueRepo.saveRun(new MergeRunRecord(
					"run-42",
					LeaseRegistry.normalizeRepoPath(repo.toString()),
					"main",
					now,
					now,
					"javac -d . src/*.java",
					"refs/arbiter/snapshots/pre-merge/run-42",
					List.of("agent-b"),
					List.of("agent-a"),
					List.of(new BisectStepRecord(1, List.of("agent-a", "agent-b"), "BUILD_FAILED", 25L, "fail")),
					"Merged 1, blamed 1"
			));

			AgentTelemetryService telemetryService = new AgentTelemetryService(
					gitWorktreeService, leaseRegistry, violationRegistry, mergeQueueRepo, auditRepo, jdbc
			);
			IncidentReportService reportService = new IncidentReportService(
					telemetryService, auditService, violationRegistry, mergeQueueRepo
			);

			IncidentReport report = reportService.generateReport(repo.toString(), 50);
			assertThat(report.auditIntegrity().valid()).isTrue();
			assertThat(report.telemetry().agentScorecards()).hasSize(1);
			assertThat(report.recentViolations()).hasSize(1);
			assertThat(report.recentMergeRuns()).hasSize(1);
			assertThat(report.recentAuditEntries()).hasSize(1);

			String json = mapper.writeValueAsString(report);
			String markdown = reportService.renderMarkdown(report);
			assertThat(json).doesNotContain(rawSecret);
			assertThat(markdown).doesNotContain(rawSecret);
			assertThat(markdown).contains("agent-a");
			assertThat(markdown).contains("run-42");
			assertThat(markdown).contains("POLICY_VIOLATION");
		} finally {
			ds.destroy();
		}
	}

}

package io.arbiter.audit;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.merge.MergeQueueRepository;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.metrics.AgentScorecard;
import io.arbiter.metrics.AgentTelemetryService;
import io.arbiter.metrics.MergeQueueMetrics;
import io.arbiter.metrics.PolicyMetrics;
import io.arbiter.metrics.TelemetrySnapshot;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.policy.SecretFirewall;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Builds structured JSON and Markdown post-mortem incident reports from Arbiter's
 * telemetry, tamper-evident audit ledger, policy violations, and merge bisection runs.
 */
@Service
public class IncidentReportService {

	public static final int DEFAULT_AUDIT_LIMIT = 50;
	public static final int MAX_AUDIT_LIMIT = 500;
	private static final int MAX_RECENT_VIOLATIONS = 50;
	private static final int MAX_RECENT_RUNS = 20;

	private final AgentTelemetryService telemetryService;
	private final AuditLedgerService auditLedgerService;
	private final PolicyViolationRegistry violationRegistry;
	private final MergeQueueRepository mergeQueueRepository;

	public IncidentReportService(
			AgentTelemetryService telemetryService,
			AuditLedgerService auditLedgerService,
			PolicyViolationRegistry violationRegistry,
			MergeQueueRepository mergeQueueRepository
	) {
		this.telemetryService = telemetryService;
		this.auditLedgerService = auditLedgerService;
		this.violationRegistry = violationRegistry;
		this.mergeQueueRepository = mergeQueueRepository;
	}

	public IncidentReport generateReport(String repoPath, int auditLimit) {
		int boundedLimit = auditLimit <= 0
				? DEFAULT_AUDIT_LIMIT
				: Math.min(MAX_AUDIT_LIMIT, auditLimit);

		TelemetrySnapshot telemetry = telemetryService.snapshot(repoPath);
		String filterRepoKey = telemetry.repoKey();
		AuditChainVerification integrity = telemetry.auditIntegrity();

		List<AuditEntry> rawEntries = auditLedgerService.query(repoPath, null, null, boundedLimit);
		List<AuditEntry> safeEntries = rawEntries.stream()
				.map(IncidentReportService::redactEntry)
				.toList();

		List<PolicyViolationRecord> safeViolations = violationRegistry.listViolations(null, null, null).stream()
				.filter(v -> matchesRepo(v.repoPath(), filterRepoKey))
				.limit(MAX_RECENT_VIOLATIONS)
				.map(IncidentReportService::redactViolation)
				.toList();

		List<MergeRunRecord> safeRuns = mergeQueueRepository.listRuns(repoPath, MAX_RECENT_RUNS).stream()
				.map(IncidentReportService::redactMergeRun)
				.toList();

		return new IncidentReport(
				telemetry.generatedAt(),
				filterRepoKey,
				telemetry,
				integrity,
				safeViolations,
				safeRuns,
				safeEntries
		);
	}

	public String renderMarkdown(IncidentReport report) {
		StringBuilder md = new StringBuilder();
		AuditChainVerification audit = report.auditIntegrity();
		TelemetrySnapshot t = report.telemetry();
		PolicyMetrics pm = t.policyMetrics();
		MergeQueueMetrics mq = t.mergeQueueMetrics();

		String scope = (report.repoKey() == null || report.repoKey().isBlank()) ? "all" : report.repoKey();
		String chainVerdict = audit.valid() ? "VALID" : "TAMPERED";

		md.append("# Arbiter Incident & Telemetry Report\n\n");

		md.append("## 1. Executive Summary\n\n");
		md.append("- **Generated At:** ").append(report.generatedAt()).append('\n');
		md.append("- **Repository Scope:** `").append(scope).append("`\n");
		md.append("- **Audit Chain Integrity:** **").append(chainVerdict).append("** (")
				.append(audit.verifiedEntries()).append('/').append(audit.totalEntries()).append(" verified)\n");
		md.append("- **Audit Head Hash:** `").append(audit.headHash()).append("`\n");
		if (!audit.valid() && audit.firstBrokenSeqId() != null) {
			md.append("- **First Broken Seq ID:** ").append(audit.firstBrokenSeqId())
					.append(" — ").append(sanitizeCell(audit.failureReason())).append('\n');
		}
		md.append("- **Agents:** ").append(t.activeAgents()).append(" active, ")
				.append(t.frozenAgents()).append(" frozen, ")
				.append(t.completedAgents()).append(" completed\n");
		md.append("- **Open Collisions:** ").append(t.openLineConflicts()).append(" line hunk, ")
				.append(t.openSemanticConflicts()).append(" semantic\n\n");

		md.append("## 2. Agent Reliability Scorecards\n\n");
		if (t.agentScorecards().isEmpty()) {
			md.append("_No registered agents recorded._\n\n");
		} else {
			md.append("| Agent ID | Status | Reliability | Conflicts | Open Violations | Merges Succeeded | Merges Blamed | Interaction Failures |\n");
			md.append("|---|---|---:|---:|---:|---:|---:|---:|\n");
			for (AgentScorecard sc : t.agentScorecards()) {
				md.append("| `").append(sanitizeCell(sc.agentId())).append("` | ")
						.append(sanitizeCell(sc.status())).append(" | ")
						.append(sc.reliabilityScore()).append(" | ")
						.append(sc.conflictsCount()).append(" | ")
						.append(sc.openViolationsCount()).append(" | ")
						.append(sc.mergesSucceeded()).append(" | ")
						.append(sc.mergesBlamed()).append(" | ")
						.append(sc.interactionFailures()).append(" |\n");
			}
			md.append('\n');
		}

		md.append("## 3. Policy & Secret Firewall Summary\n\n");
		md.append("- **Total Violations:** ").append(pm.totalViolations())
				.append(" (**Open:** ").append(pm.openViolations()).append(")\n");
		md.append("- **Secrets Blocked:** ").append(pm.secretsBlocked()).append('\n');
		md.append("- **Protected Paths Blocked:** ").append(pm.protectedPathsBlocked()).append('\n');
		md.append("- **Diff Budgets Exceeded:** ").append(pm.diffBudgetsBlocked()).append('\n');
		md.append("- **Edit Loop Triggers:** ").append(pm.loopBreakerTriggers()).append('\n');
		md.append("- **Auto-Freezes:** ").append(pm.autoFreezes()).append("\n\n");

		if (report.recentViolations().isEmpty()) {
			md.append("_No policy violations recorded._\n\n");
		} else {
			md.append("| Agent | Rule | Severity | Action | Status | File | Detail |\n");
			md.append("|---|---|---|---|---|---|---|\n");
			for (PolicyViolationRecord v : report.recentViolations()) {
				md.append("| `").append(sanitizeCell(v.agentId())).append("` | ")
						.append(v.ruleType().name()).append(" | ")
						.append(sanitizeCell(v.severity())).append(" | ")
						.append(v.action().name()).append(" | ")
						.append(sanitizeCell(v.status())).append(" | ")
						.append(v.filePath() == null ? "-" : "`" + sanitizeCell(v.filePath()) + "`").append(" | ")
						.append(sanitizeCell(v.detail())).append(" |\n");
			}
			md.append('\n');
		}

		md.append("## 4. Speculative Merge Queue & Bisection History\n\n");
		md.append("- **Total Verification Runs:** ").append(mq.totalRuns()).append('\n');
		md.append("- **Merged Branches:** ").append(mq.totalMergedBranches()).append('\n');
		md.append("- **Blamed Branches:** ").append(mq.totalBlamedBranches()).append('\n');
		md.append("- **Interaction Failures Caught:** ").append(mq.interactionFailuresCaught()).append('\n');
		md.append("- **Total Bisection Steps:** ").append(mq.totalBisectSteps()).append('\n');
		md.append("- **Currently Queued:** ").append(mq.queuedNow()).append("\n\n");

		if (report.recentMergeRuns().isEmpty()) {
			md.append("_No speculative merge runs recorded._\n\n");
		} else {
			md.append("| Run ID | Base Branch | Merged Branches | Blamed Branches | Bisect Steps | Summary |\n");
			md.append("|---|---|---|---|---:|---|\n");
			for (MergeRunRecord run : report.recentMergeRuns()) {
				String merged = run.mergedAgentIds().isEmpty() ? "-" : String.join(", ", run.mergedAgentIds());
				String blamed = run.blamedAgentIds().isEmpty() ? "-" : String.join(", ", run.blamedAgentIds());
				md.append("| `").append(sanitizeCell(run.runId())).append("` | `")
						.append(sanitizeCell(run.baseBranch())).append("` | ")
						.append(sanitizeCell(merged)).append(" | ")
						.append(sanitizeCell(blamed)).append(" | ")
						.append(run.bisectSteps().size()).append(" | ")
						.append(sanitizeCell(run.summary())).append(" |\n");
			}
			md.append('\n');
		}

		md.append("## 5. Recent Tamper-Evident Audit Receipts\n\n");
		if (report.recentAuditEntries().isEmpty()) {
			md.append("_No audit receipts recorded._\n");
		} else {
			md.append("| Seq | Timestamp | Action | Agent | Outcome | Resource | Hash |\n");
			md.append("|---:|---|---|---|---|---|---|\n");
			for (AuditEntry entry : report.recentAuditEntries()) {
				md.append("| ").append(entry.seqId()).append(" | ")
						.append(sanitizeCell(entry.timestamp())).append(" | ")
						.append(entry.action().name()).append(" | ")
						.append(entry.agentId() == null ? "-" : "`" + sanitizeCell(entry.agentId()) + "`").append(" | ")
						.append(sanitizeCell(entry.outcome())).append(" | ")
						.append(entry.resourceRef() == null ? "-" : "`" + sanitizeCell(entry.resourceRef()) + "`")
						.append(" | `").append(truncateHash(entry.entryHash())).append("` |\n");
			}
		}

		return SecretFirewall.redactText(md.toString());
	}

	private static AuditEntry redactEntry(AuditEntry entry) {
		return new AuditEntry(
				entry.seqId(),
				entry.entryId(),
				entry.timestamp(),
				entry.repoKey(),
				entry.agentId(),
				entry.actor(),
				entry.action(),
				entry.outcome(),
				entry.resourceRef() == null ? null : SecretFirewall.redactText(entry.resourceRef()),
				SecretFirewall.redactText(entry.detailsJson()),
				entry.prevHash(),
				entry.entryHash()
		);
	}

	private static PolicyViolationRecord redactViolation(PolicyViolationRecord v) {
		return new PolicyViolationRecord(
				v.violationId(),
				v.agentId(),
				v.repoPath(),
				v.filePath(),
				v.ruleType(),
				v.severity(),
				v.action(),
				SecretFirewall.redactText(v.detail()),
				v.redactedSnippet() == null ? null : SecretFirewall.redactText(v.redactedSnippet()),
				v.status(),
				v.fingerprint(),
				v.detectedAt(),
				v.resolvedAt()
		);
	}

	private static MergeRunRecord redactMergeRun(MergeRunRecord run) {
		return new MergeRunRecord(
				run.runId(),
				run.repoKey(),
				run.baseBranch(),
				run.startedAt(),
				run.finishedAt(),
				run.verifyCommand(),
				run.preMergeSnapshotRef(),
				run.mergedAgentIds(),
				run.blamedAgentIds(),
				run.bisectSteps(),
				SecretFirewall.redactText(run.summary())
		);
	}

	private static String sanitizeCell(String value) {
		if (value == null) {
			return "-";
		}
		String scrubbed = SecretFirewall.redactText(value);
		return scrubbed.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
	}

	private static String truncateHash(String hash) {
		if (hash == null || hash.length() <= 12) {
			return hash == null ? "-" : hash;
		}
		return hash.substring(0, 12) + "...";
	}

	private static boolean matchesRepo(String candidateRepo, String filterRepoKey) {
		if (filterRepoKey == null) {
			return true;
		}
		if (candidateRepo == null || candidateRepo.isBlank()) {
			return false;
		}
		return LeaseRegistry.normalizeRepoPath(candidateRepo).equals(filterRepoKey);
	}

}

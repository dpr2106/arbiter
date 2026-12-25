package io.arbiter.metrics;

import io.arbiter.audit.AuditChainVerification;
import io.arbiter.audit.AuditLedgerRepository;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.merge.MergeQueueEntry;
import io.arbiter.merge.MergeQueueRepository;
import io.arbiter.merge.MergeQueueStatus;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Aggregates live control-plane analytics and per-agent reliability scorecards across
 * worktrees, leases/conflicts, policy enforcement, the speculative merge queue, and
 * tamper-evident audit ledger verification.
 */
@Service
public class AgentTelemetryService {

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final PolicyViolationRegistry policyViolationRegistry;
	private final MergeQueueRepository mergeQueueRepository;
	private final AuditLedgerRepository auditLedgerRepository;
	private final JdbcTemplate jdbcTemplate;

	public AgentTelemetryService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			PolicyViolationRegistry policyViolationRegistry,
			MergeQueueRepository mergeQueueRepository,
			AuditLedgerRepository auditLedgerRepository,
			JdbcTemplate jdbcTemplate
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.policyViolationRegistry = policyViolationRegistry;
		this.mergeQueueRepository = mergeQueueRepository;
		this.auditLedgerRepository = auditLedgerRepository;
		this.jdbcTemplate = jdbcTemplate;
	}

	public TelemetrySnapshot snapshot(String repoPath) {
		String filterRepoKey = (repoPath == null || repoPath.isBlank())
				? null
				: LeaseRegistry.normalizeRepoPath(repoPath);

		List<AgentRecord> agents = gitWorktreeService.listAgents().stream()
				.filter(a -> matchesRepo(a.repoPath(), filterRepoKey))
				.toList();

		int activeAgents = 0;
		int frozenAgents = 0;
		int completedAgents = 0;
		Map<String, AgentRecord> agentById = new LinkedHashMap<>();
		for (AgentRecord agent : agents) {
			agentById.put(agent.agentId(), agent);
			if ("ACTIVE".equalsIgnoreCase(agent.status())) {
				activeAgents++;
			} else if ("FROZEN".equalsIgnoreCase(agent.status())) {
				frozenAgents++;
			} else if ("COMPLETED".equalsIgnoreCase(agent.status())) {
				completedAgents++;
			}
		}

		List<ConflictRecord> allConflicts = leaseRegistry.listConflicts(null).stream()
				.filter(c -> matchesRepo(c.repoPath(), filterRepoKey))
				.toList();
		int openLineConflicts = 0;
		int openSemanticConflicts = 0;
		Map<String, Integer> collisionsByAgent = new LinkedHashMap<>();
		for (ConflictRecord conflict : allConflicts) {
			if (conflict.collidingAgentId() != null) {
				collisionsByAgent.merge(conflict.collidingAgentId(), 1, Integer::sum);
			}
			if ("OPEN".equalsIgnoreCase(conflict.status())) {
				String type = conflict.conflictType();
				if (type == null || "LINE_HUNK".equalsIgnoreCase(type)) {
					openLineConflicts++;
				} else {
					openSemanticConflicts++;
				}
			}
		}

		List<PolicyViolationRecord> violations = policyViolationRegistry.listViolations(null, null, null).stream()
				.filter(v -> matchesRepo(v.repoPath(), filterRepoKey))
				.toList();
		int openViolations = 0;
		int secretsBlocked = 0;
		int protectedPathsBlocked = 0;
		int diffBudgetsBlocked = 0;
		int loopBreakerTriggers = 0;
		Map<String, Integer> openViolationsByAgent = new LinkedHashMap<>();
		Map<String, Integer> totalViolationsByAgent = new LinkedHashMap<>();

		for (PolicyViolationRecord violation : violations) {
			totalViolationsByAgent.merge(violation.agentId(), 1, Integer::sum);
			if ("OPEN".equalsIgnoreCase(violation.status())) {
				openViolations++;
				openViolationsByAgent.merge(violation.agentId(), 1, Integer::sum);
			}
			if (violation.ruleType() == PolicyRuleType.SECRET_DETECTED) {
				secretsBlocked++;
			} else if (violation.ruleType() == PolicyRuleType.PROTECTED_PATH) {
				protectedPathsBlocked++;
			} else if (violation.ruleType() == PolicyRuleType.DIFF_BUDGET) {
				diffBudgetsBlocked++;
			} else if (violation.ruleType() == PolicyRuleType.EDIT_LOOP) {
				loopBreakerTriggers++;
			}
		}

		int autoFreezes = countAutoFreezes(filterRepoKey);
		PolicyMetrics policyMetrics = new PolicyMetrics(
				violations.size(),
				openViolations,
				secretsBlocked,
				protectedPathsBlocked,
				diffBudgetsBlocked,
				loopBreakerTriggers,
				autoFreezes
		);

		List<MergeRunRecord> runs = mergeQueueRepository.listRuns(filterRepoKey, 200);
		int totalMerged = 0;
		int totalBlamed = 0;
		int totalBisectSteps = 0;
		for (MergeRunRecord run : runs) {
			totalMerged += run.mergedAgentIds().size();
			totalBlamed += run.blamedAgentIds().size();
			totalBisectSteps += run.bisectSteps().size();
		}

		List<MergeQueueEntry> queueEntries = mergeQueueRepository.listEntries(filterRepoKey, null, null);
		int interactionFailuresCaught = 0;
		int queuedNow = 0;
		Map<String, Integer> mergesSucceededByAgent = new LinkedHashMap<>();
		Map<String, Integer> mergesBlamedByAgent = new LinkedHashMap<>();
		Map<String, Integer> interactionByAgent = new LinkedHashMap<>();

		for (MergeQueueEntry entry : queueEntries) {
			if (entry.status() == MergeQueueStatus.QUEUED) {
				queuedNow++;
			} else if (entry.status() == MergeQueueStatus.MERGED) {
				mergesSucceededByAgent.merge(entry.agentId(), 1, Integer::sum);
			} else if (entry.status() == MergeQueueStatus.INTERACTION_FAILURE) {
				interactionFailuresCaught++;
				mergesBlamedByAgent.merge(entry.agentId(), 1, Integer::sum);
				interactionByAgent.merge(entry.agentId(), 1, Integer::sum);
			} else if (entry.status() == MergeQueueStatus.CONFLICT
					|| entry.status() == MergeQueueStatus.FAILED_VERIFICATION) {
				mergesBlamedByAgent.merge(entry.agentId(), 1, Integer::sum);
			}
		}

		MergeQueueMetrics mergeQueueMetrics = new MergeQueueMetrics(
				runs.size(),
				totalMerged,
				totalBlamed,
				interactionFailuresCaught,
				totalBisectSteps,
				queuedNow
		);

		AuditChainVerification auditIntegrity = auditLedgerRepository.verifyChain();

		Set<String> allAgentIds = new LinkedHashSet<>(agentById.keySet());
		allAgentIds.addAll(collisionsByAgent.keySet());
		allAgentIds.addAll(totalViolationsByAgent.keySet());
		allAgentIds.addAll(mergesSucceededByAgent.keySet());
		allAgentIds.addAll(mergesBlamedByAgent.keySet());

		List<AgentScorecard> scorecards = new ArrayList<>(allAgentIds.size());
		for (String agentId : allAgentIds) {
			AgentRecord agent = agentById.get(agentId);
			String status = agent != null ? agent.status() : "UNREGISTERED";
			String worktreePath = agent != null ? agent.worktreePath() : null;
			int conflicts = collisionsByAgent.getOrDefault(agentId, 0);
			int openViol = openViolationsByAgent.getOrDefault(agentId, 0);
			int totalViol = totalViolationsByAgent.getOrDefault(agentId, 0);
			int merged = mergesSucceededByAgent.getOrDefault(agentId, 0);
			int blamed = mergesBlamedByAgent.getOrDefault(agentId, 0);
			int interactions = interactionByAgent.getOrDefault(agentId, 0);

			double reliability = computeReliabilityScore(
					status,
					conflicts,
					totalViol,
					merged,
					blamed,
					interactions
			);

			scorecards.add(new AgentScorecard(
					agentId,
					status,
					worktreePath,
					conflicts,
					openViol,
					totalViol,
					merged,
					blamed,
					interactions,
					reliability
			));
		}

		return new TelemetrySnapshot(
				Instant.now().toString(),
				filterRepoKey,
				activeAgents,
				frozenAgents,
				completedAgents,
				openLineConflicts,
				openSemanticConflicts,
				policyMetrics,
				mergeQueueMetrics,
				auditIntegrity,
				scorecards
		);
	}

	private int countAutoFreezes(String filterRepoKey) {
		Integer count;
		if (filterRepoKey != null) {
			count = jdbcTemplate.queryForObject(
					"""
					SELECT COUNT(*) FROM audit_ledger
					WHERE action = 'AGENT_FROZEN' AND actor IN ('watcher', 'policy-engine') AND repo_key = ?
					""",
					Integer.class,
					filterRepoKey
			);
		} else {
			count = jdbcTemplate.queryForObject(
					"""
					SELECT COUNT(*) FROM audit_ledger
					WHERE action = 'AGENT_FROZEN' AND actor IN ('watcher', 'policy-engine')
					""",
					Integer.class
			);
		}
		return count != null ? count : 0;
	}

	static double computeReliabilityScore(
			String status,
			int conflictsCount,
			int totalViolationsCount,
			int mergesSucceeded,
			int mergesBlamed,
			int interactionFailures
	) {
		double score = 100.0
				+ (mergesSucceeded * 2.0)
				- (conflictsCount * 15.0)
				- (totalViolationsCount * 20.0)
				- (mergesBlamed * 15.0)
				- (interactionFailures * 10.0);
		if ("FROZEN".equalsIgnoreCase(status)) {
			score -= 10.0;
		}
		double clamped = Math.max(0.0, Math.min(100.0, score));
		return Math.round(clamped * 10.0) / 10.0;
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

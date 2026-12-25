package io.arbiter.policy;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Evaluates repository policies (protected paths, diff budgets, secret firewall, and edit loop breaker)
 * on active agent worktrees and enforces {@code WARN}, {@code FREEZE}, and {@code BLOCK} actions.
 */
@Service
public class PolicyEnforcementService {

	private final ArbiterPolicyLoader policyLoader;
	private final PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator;
	private final SecretFirewall secretFirewall;
	private final EditLoopBreaker editLoopBreaker;
	private final PolicyViolationRegistry violationRegistry;
	private final SnapshotService snapshotService;
	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final EventBus eventBus;
	private final ApplicationEventPublisher eventPublisher;
	private final AuditLedgerService auditLedgerService;

	public PolicyEnforcementService(
			ArbiterPolicyLoader policyLoader,
			PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator,
			SecretFirewall secretFirewall,
			EditLoopBreaker editLoopBreaker,
			PolicyViolationRegistry violationRegistry,
			SnapshotService snapshotService,
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			EventBus eventBus,
			ApplicationEventPublisher eventPublisher,
			AuditLedgerService auditLedgerService
	) {
		this.policyLoader = policyLoader;
		this.pathAndBudgetEvaluator = pathAndBudgetEvaluator;
		this.secretFirewall = secretFirewall;
		this.editLoopBreaker = editLoopBreaker;
		this.violationRegistry = violationRegistry;
		this.snapshotService = snapshotService;
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.eventBus = eventBus;
		this.eventPublisher = eventPublisher;
		this.auditLedgerService = auditLedgerService;
	}

	/**
	 * Evaluates all policy evaluators against {@code agent}'s current worktree changes.
	 *
	 * @return {@code true} if any {@code BLOCK} rule rolled back one or more files in the worktree.
	 */
	public boolean evaluateAndEnforce(
			AgentRecord agent,
			List<ParsedFileChange> changes,
			long scanStartNanos
	) {
		if (agent == null || changes == null || changes.isEmpty()) {
			return false;
		}

		ArbiterPolicyConfig config = policyLoader.load(agent.repoPath());
		List<PolicyFinding> allFindings = new ArrayList<>();
		allFindings.addAll(pathAndBudgetEvaluator.evaluate(agent, config, changes));
		allFindings.addAll(secretFirewall.evaluate(agent, config, changes));
		allFindings.addAll(editLoopBreaker.evaluate(agent, config, changes));

		if (allFindings.isEmpty()) {
			return false;
		}

		List<PolicyViolationRecord> newlyRecorded =
				violationRegistry.recordFindings(agent.agentId(), agent.repoPath(), allFindings);
		if (newlyRecorded.isEmpty()) {
			return false;
		}

		boolean worktreeModified = false;
		Set<String> blockedFilesRolledBack = new HashSet<>();
		Path worktreePath = Path.of(agent.worktreePath());

		for (PolicyViolationRecord violation : newlyRecorded) {
			long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - scanStartNanos));
			Map<String, Object> redactedMeta = redactedEventMetadata(violation);
			auditLedgerService.record(
					violation.repoPath(),
					violation.agentId(),
					"policy-engine",
					AuditAction.POLICY_VIOLATION,
					violation.action().name(),
					violation.filePath(),
					redactedMeta
			);

			if (violation.action() == PolicyAction.WARN) {
				eventBus.emit(
						ArbiterEventType.POLICY_VIOLATION_DETECTED,
						violation.agentId(),
						null,
						violation.repoPath(),
						violation.filePath(),
						"Policy WARN (" + violation.ruleType().name() + "): " + violation.detail(),
						latencyMs,
						redactedMeta
				);
				continue;
			}

			if (violation.action() == PolicyAction.BLOCK) {
				SnapshotRecord snapshot = snapshotService.createSnapshot(
						agent.agentId(),
						"pre-policy-BLOCK:" + violation.violationId()
				);
				if (violation.filePath() != null && !violation.filePath().isBlank()) {
					String fileKey = LeaseRegistry.normalizeFileKey(violation.repoPath(), violation.filePath());
					if (blockedFilesRolledBack.add(fileKey)) {
						gitWorktreeService.rollbackFileInWorktree(worktreePath, violation.filePath());
						leaseRegistry.releaseAgentFileLeases(agent.agentId(), agent.repoPath(), violation.filePath());
						symbolLeaseRegistry.removeAgentFileState(agent.agentId(), agent.repoPath(), violation.filePath());
						editLoopBreaker.purgeAgentFile(agent.agentId(), agent.repoPath(), violation.filePath());
						worktreeModified = true;
						auditLedgerService.record(
								agent.repoPath(),
								agent.agentId(),
								"policy-engine",
								AuditAction.FILE_ROLLED_BACK,
								"ROLLED_BACK",
								violation.filePath(),
								Map.of("violationId", violation.violationId(), "snapshotId", snapshot.snapshotId(),
										"ruleType", violation.ruleType().name())
						);
					}
				}
				eventPublisher.publishEvent(new PolicyViolationDetectedEvent(
						violation,
						agent.repoPath(),
						latencyMs,
						scanStartNanos,
						snapshot.snapshotId()
				));
				continue;
			}

			// PolicyAction.FREEZE
			eventPublisher.publishEvent(new PolicyViolationDetectedEvent(
					violation,
					agent.repoPath(),
					latencyMs,
					scanStartNanos
			));
		}

		return worktreeModified;
	}

	public static Map<String, Object> redactedEventMetadata(PolicyViolationRecord violation) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("violationId", violation.violationId());
		metadata.put("ruleType", violation.ruleType().name());
		metadata.put("severity", violation.severity());
		metadata.put("action", violation.action().name());
		metadata.put("detail", violation.detail());
		if (violation.redactedSnippet() != null && !violation.redactedSnippet().isBlank()) {
			metadata.put("redactedSnippet", violation.redactedSnippet());
		}
		return metadata;
	}

}

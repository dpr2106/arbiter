package io.arbiter.policy;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.policy.ArbiterPolicyLoader.LoadedPolicy;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for inspecting and validating {@code arbiter.yml} policies and
 * querying or resolving recorded policy violations.
 */
@RestController
@RequestMapping("/api")
public class PolicyController {

	private final ArbiterPolicyLoader policyLoader;
	private final PolicyViolationRegistry violationRegistry;
	private final EditLoopBreaker editLoopBreaker;
	private final GitWorktreeService gitWorktreeService;
	private final SnapshotService snapshotService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final WorktreeWatcherService worktreeWatcherService;
	private final EventBus eventBus;
	private final AuditLedgerService auditLedgerService;

	public PolicyController(
			ArbiterPolicyLoader policyLoader,
			PolicyViolationRegistry violationRegistry,
			EditLoopBreaker editLoopBreaker,
			GitWorktreeService gitWorktreeService,
			SnapshotService snapshotService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			WorktreeWatcherService worktreeWatcherService,
			EventBus eventBus,
			AuditLedgerService auditLedgerService
	) {
		this.policyLoader = policyLoader;
		this.violationRegistry = violationRegistry;
		this.editLoopBreaker = editLoopBreaker;
		this.gitWorktreeService = gitWorktreeService;
		this.snapshotService = snapshotService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.worktreeWatcherService = worktreeWatcherService;
		this.eventBus = eventBus;
		this.auditLedgerService = auditLedgerService;
	}

	public record ValidatePolicyRequest(String yaml) {
	}

	public record ValidatePolicyResponse(boolean valid, ArbiterPolicyConfig config) {
	}

	public record ResolveViolationRequest(String action) {
	}

	public record ResolveViolationResponse(
			PolicyViolationRecord violation,
			String action,
			SnapshotRecord snapshot
	) {
	}

	@GetMapping("/policies")
	public LoadedPolicy getPolicies(@RequestParam(required = false) String repoPath) {
		String targetRepo = repoPath;
		if (targetRepo == null || targetRepo.isBlank()) {
			List<AgentRecord> agents = gitWorktreeService.listAgents();
			if (!agents.isEmpty()) {
				targetRepo = agents.stream()
						.filter(a -> "ACTIVE".equals(a.status()) || "FROZEN".equals(a.status()))
						.findFirst()
						.map(AgentRecord::repoPath)
						.orElse(agents.getFirst().repoPath());
			}
		}
		return policyLoader.loadWithMetadata(targetRepo);
	}

	@PostMapping("/policies/validate")
	public ValidatePolicyResponse validatePolicy(@RequestBody(required = false) ValidatePolicyRequest request) {
		if (request == null || request.yaml() == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "yaml is required");
		}
		ArbiterPolicyConfig config = policyLoader.parseYaml(request.yaml(), "inline-validation");
		return new ValidatePolicyResponse(true, config);
	}

	@GetMapping("/violations")
	public List<PolicyViolationRecord> listViolations(
			@RequestParam(required = false) String status,
			@RequestParam(required = false) String agentId,
			@RequestParam(required = false) String ruleType
	) {
		PolicyRuleType parsedRuleType = null;
		if (ruleType != null && !ruleType.isBlank()) {
			try {
				parsedRuleType = PolicyRuleType.valueOf(ruleType.trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException ex) {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						"Invalid ruleType '" + ruleType
								+ "'. Allowed: PROTECTED_PATH, DIFF_BUDGET, SECRET_DETECTED, EDIT_LOOP"
				);
			}
		}
		return violationRegistry.listViolations(status, agentId, parsedRuleType);
	}

	@PostMapping("/violations/{violationId}/resolve")
	public ResolveViolationResponse resolveViolation(
			@PathVariable String violationId,
			@RequestBody(required = false) ResolveViolationRequest request
	) {
		if (request == null || request.action() == null || request.action().isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "action is required");
		}
		String action = request.action().trim().toUpperCase(Locale.ROOT);
		if (!"DISMISS".equals(action) && !"RESOLVE".equals(action) && !"ROLLBACK_FILE".equals(action)) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid violation resolution action '" + request.action()
							+ "'. Allowed: DISMISS, RESOLVE, ROLLBACK_FILE"
			);
		}

		PolicyViolationRecord existing = violationRegistry.getViolation(violationId);
		if (!"OPEN".equalsIgnoreCase(existing.status())) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Policy violation " + existing.violationId() + " is already " + existing.status()
			);
		}
		if ("ROLLBACK_FILE".equals(action) && (existing.filePath() == null || existing.filePath().isBlank())) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"ROLLBACK_FILE requires a violation associated with a specific file (filePath is missing)"
			);
		}

		SnapshotRecord snapshot = null;
		PolicyViolationRecord updated;

		if ("DISMISS".equals(action)) {
			updated = violationRegistry.updateStatus(existing.violationId(), "DISMISSED");
		} else if ("RESOLVE".equals(action)) {
			updated = violationRegistry.updateStatus(existing.violationId(), "RESOLVED");
		} else {
			AgentRecord agent = gitWorktreeService.getAgent(existing.agentId());
			snapshot = snapshotService.createSnapshot(
					agent.agentId(),
					"pre-violation-ROLLBACK_FILE:" + existing.violationId()
			);
			if (existing.filePath() != null && !existing.filePath().isBlank()) {
				gitWorktreeService.rollbackFileInWorktree(Path.of(agent.worktreePath()), existing.filePath());
				leaseRegistry.releaseAgentFileLeases(agent.agentId(), existing.repoPath(), existing.filePath());
				symbolLeaseRegistry.removeAgentFileState(agent.agentId(), existing.repoPath(), existing.filePath());
				editLoopBreaker.purgeAgentFile(agent.agentId(), existing.repoPath(), existing.filePath());
			}
			updated = violationRegistry.updateStatus(existing.violationId(), "RESOLVED");
			if ("ACTIVE".equals(agent.status())) {
				worktreeWatcherService.resyncAgent(agent.agentId());
			} else {
				worktreeWatcherService.refreshAgentHash(agent.agentId());
			}
		}

		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("violationId", updated.violationId());
		metadata.put("action", action);
		metadata.put("ruleType", updated.ruleType().name());
		metadata.put("status", updated.status());
		if (snapshot != null) {
			metadata.put("snapshotId", snapshot.snapshotId());
		}

		eventBus.emit(
				ArbiterEventType.POLICY_VIOLATION_RESOLVED,
				updated.agentId(),
				null,
				updated.repoPath(),
				updated.filePath(),
				"Resolved policy violation " + updated.violationId() + " via " + action,
				null,
				metadata
		);

		AuditAction auditAction = "ROLLBACK_FILE".equals(action)
				? AuditAction.FILE_ROLLED_BACK
				: AuditAction.POLICY_DISMISSED;
		auditLedgerService.record(
				updated.repoPath(),
				updated.agentId(),
				"operator",
				auditAction,
				updated.status(),
				updated.filePath(),
				metadata
		);

		return new ResolveViolationResponse(updated, action, snapshot);
	}

}

package io.arbiter.hooks;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.DiffHunkParser;
import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.policy.ArbiterPolicyConfig;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.PathAndBudgetPolicyEvaluator;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.policy.SecretFirewall;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Evaluates {@code pre-commit} and {@code pre-push} Git hook checks against Arbiter policies,
 * the Secret Firewall, active agent status, and unresolved collisions.
 */
@Service
public class GitHookEvaluationService {

	private final GitWorktreeService gitWorktreeService;
	private final ArbiterPolicyLoader policyLoader;
	private final PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator;
	private final SecretFirewall secretFirewall;
	private final LeaseRegistry leaseRegistry;
	private final PolicyViolationRegistry violationRegistry;
	private final AuditLedgerService auditLedgerService;

	public GitHookEvaluationService(
			GitWorktreeService gitWorktreeService,
			ArbiterPolicyLoader policyLoader,
			PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator,
			SecretFirewall secretFirewall,
			LeaseRegistry leaseRegistry,
			PolicyViolationRegistry violationRegistry,
			AuditLedgerService auditLedgerService
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.policyLoader = policyLoader;
		this.pathAndBudgetEvaluator = pathAndBudgetEvaluator;
		this.secretFirewall = secretFirewall;
		this.leaseRegistry = leaseRegistry;
		this.violationRegistry = violationRegistry;
		this.auditLedgerService = auditLedgerService;
	}

	public HookEvaluationResult evaluate(HookEvaluationRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Hook evaluation request body is required");
		}
		HookStage stage = HookStage.fromString(request.stage());

		Path repoDir = resolveExistingDirectory(request.repoPath(), "repoPath");
		Path targetDir = (request.worktreePath() != null && !request.worktreePath().isBlank())
				? resolveExistingDirectory(request.worktreePath(), "worktreePath")
				: repoDir;

		Optional<AgentRecord> registeredAgent = findRegisteredAgent(targetDir);
		String effectiveRepoPath = registeredAgent
				.map(AgentRecord::repoPath)
				.orElse(repoDir.toString());
		String normRepo = LeaseRegistry.normalizeRepoPath(effectiveRepoPath);
		String effectiveAgentId = registeredAgent
				.map(AgentRecord::agentId)
				.orElse("git-hook");

		ArbiterPolicyConfig config = loadEffectivePolicy(targetDir, repoDir, effectiveRepoPath);

		List<String> blockingReasons = new ArrayList<>();
		List<PolicyFinding> findings = new ArrayList<>();

		if (stage == HookStage.PRE_COMMIT) {
			evaluatePreCommit(
					targetDir, effectiveRepoPath, normRepo, effectiveAgentId,
					registeredAgent.orElse(null), config, blockingReasons, findings
			);
		} else {
			evaluatePrePush(
					targetDir, effectiveRepoPath, normRepo, effectiveAgentId,
					registeredAgent.orElse(null), config, blockingReasons, findings
			);
		}

		boolean allowed = blockingReasons.isEmpty();
		int exitCode = allowed ? 0 : 1;
		String summary;
		if (allowed) {
			summary = findings.isEmpty()
					? stage.hookName() + " passed cleanly"
					: stage.hookName() + " allowed with " + findings.size() + " warning(s)";
		} else {
			summary = stage.hookName() + " blocked (" + blockingReasons.size() + " reason(s))";
		}

		HookEvaluationResult result = new HookEvaluationResult(
				allowed,
				exitCode,
				stage,
				summary,
				List.copyOf(blockingReasons),
				List.copyOf(findings)
		);

		Map<String, Object> auditDetails = new LinkedHashMap<>();
		auditDetails.put("stage", stage.name());
		auditDetails.put("summary", summary);
		auditDetails.put("blockingReasons", blockingReasons);
		auditDetails.put("findingsCount", findings.size());
		auditLedgerService.record(
				effectiveRepoPath,
				registeredAgent.map(AgentRecord::agentId).orElse(null),
				"git-hook",
				allowed ? AuditAction.HOOK_ALLOWED : AuditAction.HOOK_BLOCKED,
				allowed ? "ALLOWED" : "BLOCKED",
				stage.hookName(),
				auditDetails
		);

		return result;
	}

	private void evaluatePreCommit(
			Path targetDir,
			String effectiveRepoPath,
			String normRepo,
			String effectiveAgentId,
			AgentRecord registeredAgent,
			ArbiterPolicyConfig config,
			List<String> blockingReasons,
			List<PolicyFinding> findings
	) {
		if (registeredAgent != null) {
			checkAgentFreezeAndViolations(registeredAgent, blockingReasons);
		}

		List<ParsedFileChange> stagedChanges = collectStagedChanges(targetDir, normRepo);
		if (stagedChanges.isEmpty()) {
			return;
		}

		findings.addAll(pathAndBudgetEvaluator.evaluate(
				effectiveAgentId, effectiveRepoPath, targetDir, config, stagedChanges
		));
		findings.addAll(secretFirewall.evaluate(
				effectiveAgentId, effectiveRepoPath, targetDir, config, stagedChanges
		));

		for (PolicyFinding finding : findings) {
			if (isBlockingAction(finding.action())) {
				blockingReasons.add(finding.ruleType().name() + ": " + finding.detail());
			}
		}
	}

	private void evaluatePrePush(
			Path targetDir,
			String effectiveRepoPath,
			String normRepo,
			String effectiveAgentId,
			AgentRecord registeredAgent,
			ArbiterPolicyConfig config,
			List<String> blockingReasons,
			List<PolicyFinding> findings
	) {
		if (registeredAgent != null) {
			checkAgentFreezeAndViolations(registeredAgent, blockingReasons);
		} else {
			List<PolicyViolationRecord> repoViolations = violationRegistry.listViolations("OPEN", null, null).stream()
					.filter(v -> normRepo.equals(v.repoPath()) && isBlockingAction(v.action()))
					.toList();
			for (PolicyViolationRecord violation : repoViolations) {
				blockingReasons.add("Open policy violation (" + violation.ruleType().name()
						+ ") for " + violation.agentId() + ": " + violation.detail());
			}
		}

		List<ConflictRecord> openConflicts = leaseRegistry.listConflicts("OPEN").stream()
				.filter(c -> normRepo.equals(c.repoPath()))
				.filter(c -> registeredAgent == null
						|| registeredAgent.agentId().equals(c.ownerAgentId())
						|| registeredAgent.agentId().equals(c.collidingAgentId()))
				.toList();
		for (ConflictRecord conflict : openConflicts) {
			blockingReasons.add("Unresolved " + conflict.conflictType() + " conflict on "
					+ conflict.filePath() + " (" + conflict.ownerAgentId()
					+ " vs " + conflict.collidingAgentId() + ")");
		}

		List<ParsedFileChange> uncommittedChanges = collectStagedAndUnstagedChanges(targetDir, normRepo);
		if (!uncommittedChanges.isEmpty()) {
			List<PolicyFinding> secretFindings = secretFirewall.evaluate(
					effectiveAgentId, effectiveRepoPath, targetDir, config, uncommittedChanges
			);
			findings.addAll(secretFindings);
			for (PolicyFinding finding : secretFindings) {
				if (isBlockingAction(finding.action())) {
					blockingReasons.add(finding.ruleType().name() + ": " + finding.detail());
				}
			}
		}
	}

	private void checkAgentFreezeAndViolations(AgentRecord agent, List<String> blockingReasons) {
		if ("FROZEN".equals(agent.status())) {
			blockingReasons.add("Agent '" + agent.agentId() + "' is currently FROZEN");
		}
		List<PolicyViolationRecord> openViolations = violationRegistry.listViolations("OPEN", agent.agentId(), null);
		for (PolicyViolationRecord violation : openViolations) {
			if (isBlockingAction(violation.action())) {
				blockingReasons.add("Open policy violation (" + violation.ruleType().name()
						+ "): " + violation.detail());
			}
		}
	}

	private List<ParsedFileChange> collectStagedChanges(Path targetDir, String normRepo) {
		GitResult nameRes = gitWorktreeService.runGitCommand(
				targetDir,
				List.of("-c", "core.quotePath=false", "diff", "--cached", "--name-only")
		);
		GitResult diffRes = gitWorktreeService.runGitCommand(
				targetDir,
				List.of("-c", "core.quotePath=false", "diff", "--cached", "--unified=0")
		);
		if (nameRes.exitCode() != 0 || diffRes.exitCode() != 0) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to inspect staged Git changes in " + targetDir + ": "
							+ (diffRes.exitCode() != 0 ? diffRes.output() : nameRes.output())
			);
		}

		Map<String, ParsedFileChange> byKey = new LinkedHashMap<>();
		for (ParsedFileChange parsed : DiffHunkParser.parse(diffRes.output(), "")) {
			String fileKey = safeFileKey(normRepo, parsed.filePath());
			byKey.put(fileKey, parsed);
		}

		if (!nameRes.output().isBlank()) {
			for (String rawLine : nameRes.output().split("\\r?\\n")) {
				String trimmed = DiffHunkParser.cleanGitPath(rawLine.trim()).replace('\\', '/');
				if (trimmed.isEmpty()) {
					continue;
				}
				String fileKey = safeFileKey(normRepo, trimmed);
				byKey.putIfAbsent(fileKey, new ParsedFileChange(trimmed, List.of(LineRange.fullFile()), ""));
			}
		}
		return List.copyOf(byKey.values());
	}

	private List<ParsedFileChange> collectStagedAndUnstagedChanges(Path targetDir, String normRepo) {
		GitResult stagedRes = gitWorktreeService.runGitCommand(
				targetDir,
				List.of("-c", "core.quotePath=false", "diff", "--cached", "--unified=0")
		);
		GitResult unstagedRes = gitWorktreeService.runGitCommand(
				targetDir,
				List.of("-c", "core.quotePath=false", "diff", "--unified=0")
		);
		List<ParsedFileChange> combined = new ArrayList<>();
		if (stagedRes.exitCode() == 0 && !stagedRes.output().isBlank()) {
			combined.addAll(DiffHunkParser.parse(stagedRes.output(), ""));
		}
		if (unstagedRes.exitCode() == 0 && !unstagedRes.output().isBlank()) {
			combined.addAll(DiffHunkParser.parse(unstagedRes.output(), ""));
		}
		return List.copyOf(combined);
	}

	private Optional<AgentRecord> findRegisteredAgent(Path targetDir) {
		String normTarget = LeaseRegistry.normalizeRepoPath(targetDir.toString());
		return gitWorktreeService.listAgents().stream()
				.filter(agent -> agent.worktreePath() != null
						&& LeaseRegistry.normalizeRepoPath(agent.worktreePath()).equals(normTarget))
				.findFirst();
	}

	private ArbiterPolicyConfig loadEffectivePolicy(Path targetDir, Path repoDir, String effectiveRepoPath) {
		if (Files.isRegularFile(targetDir.resolve("arbiter.yml"))
				|| Files.isRegularFile(targetDir.resolve(".arbiter.yml"))) {
			return policyLoader.load(targetDir);
		}
		if (Files.isRegularFile(repoDir.resolve("arbiter.yml"))
				|| Files.isRegularFile(repoDir.resolve(".arbiter.yml"))) {
			return policyLoader.load(repoDir);
		}
		return policyLoader.load(effectiveRepoPath);
	}

	private static Path resolveExistingDirectory(String rawPath, String fieldName) {
		if (rawPath == null || rawPath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " is required");
		}
		try {
			Path resolved = Path.of(rawPath.trim()).toAbsolutePath().normalize();
			if (!Files.isDirectory(resolved)) {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						fieldName + " is not an existing directory: " + rawPath
				);
			}
			return resolved;
		} catch (InvalidPathException ex) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid " + fieldName + ": " + rawPath, ex);
		}
	}

	private static String safeFileKey(String normRepo, String rawPath) {
		try {
			return LeaseRegistry.normalizeFileKey(normRepo, rawPath);
		} catch (RuntimeException ex) {
			return rawPath.replace('\\', '/').toLowerCase();
		}
	}

	private static boolean isBlockingAction(PolicyAction action) {
		return action == PolicyAction.FREEZE || action == PolicyAction.BLOCK;
	}

}

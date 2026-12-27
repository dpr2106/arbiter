package io.arbiter.hooks;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.policy.ArbiterPolicyConfig;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.PathAndBudgetPolicyEvaluator;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.SecretFirewall;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Evaluates live AI coding tool hook calls ({@code Claude Code}, {@code Codex}) against Arbiter
 * pre-write secret scanning, protected-path rules, cross-agent file claims and worktree leases,
 * and destructive Git command guards.
 */
@Service
public class ToolHookEvaluationService {

	private static final Duration CLAIM_TTL = Duration.ofMinutes(30);
	private static final Set<String> WRITE_TOOLS = Set.of(
			"edit", "write", "multiedit", "notebookedit", "apply_patch", "patch", "replace_file_content"
	);
	private static final Set<String> READ_TOOLS = Set.of("read", "glob", "grep", "ls", "view", "view_file");
	private static final Set<String> SHELL_TOOLS = Set.of("bash", "shell", "exec_command", "run_command");
	private static final Pattern FORCE_PUSH_OR_PROTECTED = Pattern.compile(
			"(?i)\\bgit\\s+push\\b(?:[^\\n]*\\s)?(?:--force|-f)\\b"
	);
	private static final Pattern GIT_PUSH_DEST = Pattern.compile(
			"(?i)\\bgit\\s+push\\b\\s+\\S+\\s+(?:HEAD:)?(?:refs/heads/)?([A-Za-z0-9._/-]+)"
	);
	private static final Pattern DESTRUCTIVE_RM = Pattern.compile(
			"(?i)(?:^|[;&|]\\s*)rm\\s+-[A-Za-z]*r[A-Za-z]*f\\s+(?:\\.|/|\\*|\\.\\.)(?:\\s|$|[;&|])"
	);

	public record ToolSessionClaim(
			String sessionKey,
			String vendor,
			String repoPath,
			String filePath,
			String fileKey,
			String worktreePath,
			Instant claimedAt,
			Instant expiresAt
	) {
	}

	private record ClaimKey(String normRepo, String fileKey) {
	}

	private final GitWorktreeService gitWorktreeService;
	private final ArbiterPolicyLoader policyLoader;
	private final PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator;
	private final SecretFirewall secretFirewall;
	private final LeaseRegistry leaseRegistry;
	private final AuditLedgerService auditLedgerService;
	private final EventBus eventBus;

	private final ConcurrentHashMap<ClaimKey, ToolSessionClaim> activeClaims = new ConcurrentHashMap<>();

	public ToolHookEvaluationService(
			GitWorktreeService gitWorktreeService,
			ArbiterPolicyLoader policyLoader,
			PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator,
			SecretFirewall secretFirewall,
			LeaseRegistry leaseRegistry,
			AuditLedgerService auditLedgerService,
			EventBus eventBus
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.policyLoader = policyLoader;
		this.pathAndBudgetEvaluator = pathAndBudgetEvaluator;
		this.secretFirewall = secretFirewall;
		this.leaseRegistry = leaseRegistry;
		this.auditLedgerService = auditLedgerService;
		this.eventBus = eventBus;
	}

	public ToolHookResult evaluate(ToolHookRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Tool hook request body is required");
		}
		pruneExpiredClaims();

		String vendor = normalizeToken(request.vendor(), "claude");
		String event = normalizeEvent(request.event());
		String sessionKey = buildSessionKey(vendor, request.sessionId());
		Path targetDir = resolveDirectoryOrNull(request.cwd());
		if (targetDir == null) {
			return allow(sessionKey, "", "", null);
		}

		Optional<AgentRecord> registeredAgent = findRegisteredAgent(targetDir);
		Path repoRoot = resolveRepoRoot(targetDir, registeredAgent.orElse(null));
		String normRepo = LeaseRegistry.normalizeRepoPath(repoRoot.toString());
		ArbiterPolicyConfig config = loadEffectivePolicy(targetDir, repoRoot);

		if ("stop".equals(event) || "sessionend".equals(event)) {
			int released = releaseSessionClaims(normRepo, sessionKey);
			return allow(
					sessionKey,
					normRepo,
					"",
					released > 0 ? "Arbiter released " + released + " active file claim(s) for " + sessionKey + "." : null
			);
		}

		if ("sessionstart".equals(event)) {
			return handleSessionStart(normRepo, sessionKey);
		}

		String toolName = normalizeToken(request.toolName(), "");
		boolean isPre = "pretooluse".equals(event);
		boolean isPost = "posttooluse".equals(event);
		if (!isPre && !isPost) {
			return allow(sessionKey, normRepo, "", null);
		}

		if (SHELL_TOOLS.contains(toolName) && isPre) {
			return evaluateShellPreToolUse(normRepo, sessionKey, request.command(), config);
		}

		String relPath = resolveRelativePath(repoRoot, targetDir, normRepo, request.filePath());
		if (relPath == null || relPath.isBlank()) {
			return allow(sessionKey, normRepo, "", null);
		}

		if (READ_TOOLS.contains(toolName) && isPre) {
			return evaluateReadPreToolUse(normRepo, sessionKey, targetDir, relPath, config);
		}

		if (WRITE_TOOLS.contains(toolName) && isPre) {
			return evaluateWritePreToolUse(
					normRepo,
					targetDir,
					vendor,
					sessionKey,
					registeredAgent.orElse(null),
					relPath,
					request.proposedContent(),
					config
			);
		}

		if (WRITE_TOOLS.contains(toolName) && isPost) {
			refreshClaim(normRepo, targetDir, vendor, sessionKey, relPath);
		}

		return allow(sessionKey, normRepo, relPath, null);
	}

	public List<ToolSessionClaim> listClaims(String repoPath) {
		pruneExpiredClaims();
		String filterRepo = (repoPath == null || repoPath.isBlank())
				? null
				: LeaseRegistry.normalizeRepoPath(repoPath);
		return activeClaims.values().stream()
				.filter(c -> filterRepo == null || c.repoPath().equals(filterRepo))
				.sorted(Comparator.comparing(ToolSessionClaim::claimedAt).reversed())
				.toList();
	}

	private ToolHookResult handleSessionStart(String normRepo, String sessionKey) {
		List<ToolSessionClaim> otherClaims = listClaims(normRepo).stream()
				.filter(c -> !c.sessionKey().equals(sessionKey))
				.toList();
		List<AgentRecord> activeAgents = gitWorktreeService.listAgents().stream()
				.filter(a -> LeaseRegistry.normalizeRepoPath(a.repoPath()).equals(normRepo)
						&& "ACTIVE".equalsIgnoreCase(a.status()))
				.toList();

		if (otherClaims.isEmpty() && activeAgents.isEmpty()) {
			return allow(sessionKey, normRepo, "", null);
		}

		Set<String> claimedPaths = new LinkedHashSet<>();
		for (ToolSessionClaim c : otherClaims) {
			claimedPaths.add(c.filePath() + " (" + c.sessionKey() + ")");
			if (claimedPaths.size() >= 4) {
				break;
			}
		}
		StringBuilder msg = new StringBuilder("Arbiter active on repo: ");
		if (!activeAgents.isEmpty()) {
			msg.append(activeAgents.size()).append(" active worktree agent(s)");
		}
		if (!claimedPaths.isEmpty()) {
			if (!activeAgents.isEmpty()) {
				msg.append("; ");
			}
			msg.append("claimed files: ").append(String.join(", ", claimedPaths));
		}
		msg.append(". Avoid overlapping edits or spawn a dedicated worktree.");
		return allow(sessionKey, normRepo, "", msg.toString());
	}

	private ToolHookResult evaluateReadPreToolUse(
			String normRepo,
			String sessionKey,
			Path targetDir,
			String relPath,
			ArbiterPolicyConfig config
	) {
		List<PolicyFinding> protectedFindings = pathAndBudgetEvaluator.evaluate(
				sessionKey,
				normRepo,
				targetDir,
				config,
				List.of(new ParsedFileChange(relPath, List.of(), ""))
		);
		if (protectedFindings.isEmpty()) {
			return allow(sessionKey, normRepo, relPath, null);
		}
		String detail = protectedFindings.getFirst().detail();
		return block(
				normRepo,
				sessionKey,
				relPath,
				"Arbiter blocked reading protected secret path: " + detail,
				List.of(detail),
				protectedFindings
		);
	}

	private ToolHookResult evaluateWritePreToolUse(
			String normRepo,
			Path targetDir,
			String vendor,
			String sessionKey,
			AgentRecord registeredAgent,
			String relPath,
			String proposedContent,
			ArbiterPolicyConfig config
	) {
		List<PolicyFinding> findings = new ArrayList<>();
		List<String> blockingReasons = new ArrayList<>();

		// 1. Pre-write protected path check
		List<PolicyFinding> pathFindings = pathAndBudgetEvaluator.evaluate(
				sessionKey,
				normRepo,
				targetDir,
				config,
				List.of(new ParsedFileChange(relPath, List.of(), ""))
		);
		if (!pathFindings.isEmpty()) {
			findings.addAll(pathFindings);
			for (PolicyFinding f : pathFindings) {
				blockingReasons.add(f.detail());
			}
		}

		// 2. Pre-write Secret Firewall scan BEFORE bytes touch disk
		if (proposedContent != null && !proposedContent.isBlank()) {
			List<PolicyFinding> secretFindings = secretFirewall.scanRawContent(
					sessionKey,
					normRepo,
					relPath,
					proposedContent,
					config
			);
			if (!secretFindings.isEmpty()) {
				findings.addAll(secretFindings);
				for (PolicyFinding f : secretFindings) {
					blockingReasons.add("Pre-write Secret Firewall blocked: " + f.detail());
				}
			}
		}

		// 3. Cross-agent collision check (live worktree leases + concurrent AI session claims)
		String fileKey = safeFileKey(normRepo, relPath);
		String effectiveOwner = registeredAgent != null ? registeredAgent.agentId() : sessionKey;

		List<LeaseRecord> conflictingLeases = leaseRegistry.listLeases().stream()
				.filter(l -> l.repoPath().equals(normRepo)
						&& safeFileKey(normRepo, l.filePath()).equals(fileKey)
						&& !l.agentId().equals(effectiveOwner))
				.toList();
		if (!conflictingLeases.isEmpty()) {
			String holder = conflictingLeases.getFirst().agentId();
			blockingReasons.add(
					"File '" + relPath + "' has active worktree lease held by agent '" + holder
							+ "'. Work on another file or run inside an isolated Arbiter worktree."
			);
		}

		ToolSessionClaim existingClaim = activeClaims.get(new ClaimKey(normRepo, fileKey));
		if (existingClaim != null
				&& existingClaim.expiresAt().isAfter(Instant.now())
				&& !existingClaim.sessionKey().equals(sessionKey)) {
			blockingReasons.add(
					"File '" + relPath + "' is actively claimed by " + existingClaim.sessionKey()
							+ " (" + existingClaim.vendor() + "). Wait for release or isolate in an Arbiter worktree."
			);
		}

		if (!blockingReasons.isEmpty()) {
			return block(
					normRepo,
					sessionKey,
					relPath,
					String.join(" | ", blockingReasons),
					blockingReasons,
					findings
			);
		}

		refreshClaim(normRepo, targetDir, vendor, sessionKey, relPath);
		return allow(sessionKey, normRepo, relPath, null);
	}

	private ToolHookResult evaluateShellPreToolUse(
			String normRepo,
			String sessionKey,
			String command,
			ArbiterPolicyConfig config
	) {
		if (command == null || command.isBlank()) {
			return allow(sessionKey, normRepo, "", null);
		}
		List<String> blocking = new ArrayList<>();
		if (DESTRUCTIVE_RM.matcher(command).find()) {
			blocking.add("Blocked destructive recursive delete command: " + command.trim());
		}
		if (FORCE_PUSH_OR_PROTECTED.matcher(command).find()) {
			blocking.add("Blocked force git push via AI tool session; run manually if intended.");
		}
		Matcher pushMatcher = GIT_PUSH_DEST.matcher(command);
		if (pushMatcher.find()) {
			String branch = pushMatcher.group(1);
			if ("main".equalsIgnoreCase(branch) || "master".equalsIgnoreCase(branch)) {
				blocking.add("Direct git push to protected branch '" + branch + "' blocked by Arbiter guard.");
			}
		}
		List<PolicyFinding> secretFindings = secretFirewall.scanRawContent(
				sessionKey,
				normRepo,
				"shell-command.sh",
				command,
				config
		);
		for (PolicyFinding f : secretFindings) {
			blocking.add("Blocked secret token inside shell command: " + f.detail());
		}

		if (!blocking.isEmpty()) {
			return block(normRepo, sessionKey, "", String.join(" | ", blocking), blocking, secretFindings);
		}
		return allow(sessionKey, normRepo, "", null);
	}

	private void refreshClaim(String normRepo, Path targetDir, String vendor, String sessionKey, String relPath) {
		String fileKey = safeFileKey(normRepo, relPath);
		Instant now = Instant.now();
		ToolSessionClaim claim = new ToolSessionClaim(
				sessionKey,
				vendor,
				normRepo,
				relPath,
				fileKey,
				targetDir.toString().replace('\\', '/'),
				now,
				now.plus(CLAIM_TTL)
		);
		activeClaims.put(new ClaimKey(normRepo, fileKey), claim);
	}

	private int releaseSessionClaims(String normRepo, String sessionKey) {
		int count = 0;
		var it = activeClaims.entrySet().iterator();
		while (it.hasNext()) {
			ToolSessionClaim c = it.next().getValue();
			if (c.repoPath().equals(normRepo) && c.sessionKey().equals(sessionKey)) {
				it.remove();
				count++;
			}
		}
		return count;
	}

	private void pruneExpiredClaims() {
		Instant now = Instant.now();
		activeClaims.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
	}

	private ToolHookResult allow(String sessionKey, String repoPath, String relPath, String systemMessage) {
		return new ToolHookResult(
				true,
				"ALLOW",
				null,
				systemMessage,
				sessionKey,
				repoPath,
				relPath,
				List.of(),
				List.of()
		);
	}

	private ToolHookResult block(
			String normRepo,
			String sessionKey,
			String relPath,
			String reason,
			List<String> blockingReasons,
			List<PolicyFinding> findings
	) {
		String safeReason = SecretFirewall.redactText(reason);
		try {
			auditLedgerService.record(
					normRepo,
					sessionKey,
					"tool-hook",
					AuditAction.HOOK_BLOCKED,
					"BLOCKED",
					relPath,
					Map.of(
							"blockingReasons", blockingReasons,
							"findingsCount", findings.size()
					)
			);
			if (eventBus != null) {
				eventBus.emit(
						ArbiterEventType.POLICY_VIOLATION_DETECTED,
						sessionKey,
						null,
						normRepo,
						relPath,
						safeReason,
						null,
						Map.of("blockingReasons", blockingReasons)
				);
			}
		} catch (RuntimeException ignored) {
		}
		return new ToolHookResult(
				false,
				"BLOCK",
				safeReason,
				safeReason,
				sessionKey,
				normRepo,
				relPath,
				List.copyOf(blockingReasons),
				List.copyOf(findings)
		);
	}

	private Optional<AgentRecord> findRegisteredAgent(Path targetDir) {
		String normTarget = LeaseRegistry.normalizeRepoPath(targetDir.toString());
		return gitWorktreeService.listAgents().stream()
				.filter(a -> a.worktreePath() != null
						&& LeaseRegistry.normalizeRepoPath(a.worktreePath()).equals(normTarget))
				.findFirst();
	}

	private Path resolveRepoRoot(Path targetDir, AgentRecord registeredAgent) {
		if (registeredAgent != null && registeredAgent.repoPath() != null && !registeredAgent.repoPath().isBlank()) {
			return Path.of(registeredAgent.repoPath()).toAbsolutePath().normalize();
		}
		try {
			GitResult res = gitWorktreeService.runGitCommand(
					targetDir,
					List.of("rev-parse", "--path-format=absolute", "--git-common-dir")
			);
			if (res.exitCode() == 0 && !res.output().isBlank()) {
				Path commonDir = Path.of(res.output().lines().findFirst().orElse("").trim()).normalize();
				if (".git".equals(commonDir.getFileName() != null ? commonDir.getFileName().toString() : "")
						&& commonDir.getParent() != null) {
					return commonDir.getParent();
				}
			}
		} catch (RuntimeException ignored) {
		}
		return targetDir;
	}

	private ArbiterPolicyConfig loadEffectivePolicy(Path targetDir, Path repoRoot) {
		if (Files.isRegularFile(targetDir.resolve("arbiter.yml"))
				|| Files.isRegularFile(targetDir.resolve(".arbiter.yml"))) {
			return policyLoader.load(targetDir);
		}
		return policyLoader.load(repoRoot);
	}

	private static String resolveRelativePath(Path repoRoot, Path targetDir, String normRepo, String rawFilePath) {
		if (rawFilePath == null || rawFilePath.isBlank()) {
			return null;
		}
		try {
			Path raw = Path.of(rawFilePath.trim());
			Path abs = raw.isAbsolute() ? raw.normalize() : targetDir.resolve(raw).normalize();
			Path rel = abs.startsWith(targetDir) && !targetDir.equals(repoRoot)
					? targetDir.relativize(abs)
					: (abs.startsWith(repoRoot) ? repoRoot.relativize(abs) : raw);
			return LeaseRegistry.normalizeFilePath(normRepo, rel.toString().replace('\\', '/'));
		} catch (RuntimeException ex) {
			return rawFilePath.replace('\\', '/');
		}
	}

	private static Path resolveDirectoryOrNull(String rawPath) {
		if (rawPath == null || rawPath.isBlank()) {
			return Path.of(".").toAbsolutePath().normalize();
		}
		try {
			Path p = Path.of(rawPath.trim()).toAbsolutePath().normalize();
			return Files.isDirectory(p) ? p : null;
		} catch (InvalidPathException ex) {
			return null;
		}
	}

	private static String normalizeToken(String value, String fallback) {
		return (value == null || value.isBlank()) ? fallback : value.trim().toLowerCase(Locale.ROOT);
	}

	private static String normalizeEvent(String raw) {
		if (raw == null || raw.isBlank()) {
			return "";
		}
		return raw.trim().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
	}

	private static String buildSessionKey(String vendor, String sessionId) {
		String cleanId = (sessionId == null || sessionId.isBlank())
				? "default"
				: sessionId.trim().replaceAll("[^a-zA-Z0-9_-]", "");
		if (cleanId.isEmpty()) {
			cleanId = "default";
		}
		String prefix = vendor + "-";
		String combined = cleanId.startsWith(prefix) ? cleanId : prefix + cleanId;
		return combined.length() > 40 ? combined.substring(0, 40) : combined;
	}

	private static String safeFileKey(String normRepo, String rawPath) {
		try {
			return LeaseRegistry.normalizeFileKey(normRepo, rawPath);
		} catch (RuntimeException ex) {
			return rawPath.replace('\\', '/').toLowerCase(Locale.ROOT);
		}
	}

}

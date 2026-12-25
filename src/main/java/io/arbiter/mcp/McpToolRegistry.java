package io.arbiter.mcp;

import io.arbiter.audit.AuditChainVerification;
import io.arbiter.audit.AuditEntry;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.merge.MergeQueueEntry;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.merge.SpeculativeMergeQueueService;
import io.arbiter.policy.ArbiterPolicyConfig;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.PathAndBudgetPolicyEvaluator;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyFinding;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.policy.SecretFirewall;
import io.arbiter.semantic.CallSite;
import io.arbiter.semantic.DependencyEdge;
import io.arbiter.semantic.FileSymbolSnapshot;
import io.arbiter.semantic.SignatureChange;
import io.arbiter.semantic.SymbolDefinition;
import io.arbiter.semantic.SymbolExtractorRegistry;
import io.arbiter.semantic.SymbolGraphSnapshot;
import io.arbiter.semantic.SymbolLeaseRecord;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Registers and executes the Arbiter MCP tool suite ({@code arbiter_list_agents},
 * {@code arbiter_check_conflicts}, {@code arbiter_check_policy},
 * {@code arbiter_get_symbol_impact}, {@code arbiter_create_snapshot}, {@code arbiter_scan_now}).
 */
@Component
public class McpToolRegistry implements McpToolProvider {

	private static final int MAX_IMPACT_FILES = 200;
	private static final long MAX_IMPACT_FILE_BYTES = 512 * 1024L;

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final SymbolExtractorRegistry extractorRegistry;
	private final ArbiterPolicyLoader policyLoader;
	private final PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator;
	private final SecretFirewall secretFirewall;
	private final PolicyViolationRegistry violationRegistry;
	private final SnapshotService snapshotService;
	private final WorktreeWatcherService worktreeWatcherService;
	private final SpeculativeMergeQueueService mergeQueueService;
	private final AuditLedgerService auditLedgerService;
	private final ObjectMapper objectMapper;

	private final List<McpToolDefinition> toolDefinitions;

	public McpToolRegistry(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			SymbolExtractorRegistry extractorRegistry,
			ArbiterPolicyLoader policyLoader,
			PathAndBudgetPolicyEvaluator pathAndBudgetEvaluator,
			SecretFirewall secretFirewall,
			PolicyViolationRegistry violationRegistry,
			SnapshotService snapshotService,
			WorktreeWatcherService worktreeWatcherService,
			SpeculativeMergeQueueService mergeQueueService,
			AuditLedgerService auditLedgerService,
			ObjectMapper objectMapper
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.extractorRegistry = extractorRegistry;
		this.policyLoader = policyLoader;
		this.pathAndBudgetEvaluator = pathAndBudgetEvaluator;
		this.secretFirewall = secretFirewall;
		this.violationRegistry = violationRegistry;
		this.snapshotService = snapshotService;
		this.worktreeWatcherService = worktreeWatcherService;
		this.mergeQueueService = mergeQueueService;
		this.auditLedgerService = auditLedgerService;
		this.objectMapper = objectMapper;
		this.toolDefinitions = buildDefinitions();
	}

	@Override
	public List<McpToolDefinition> listTools() {
		return toolDefinitions;
	}

	@Override
	public Map<String, Object> callTool(String name, Map<String, Object> arguments) {
		Map<String, Object> args = arguments == null ? Map.of() : arguments;
		Object payload = switch (name) {
			case "arbiter_list_agents" -> handleListAgents();
			case "arbiter_check_conflicts" -> handleCheckConflicts(args);
			case "arbiter_check_policy" -> handleCheckPolicy(args);
			case "arbiter_get_symbol_impact" -> handleGetSymbolImpact(args);
			case "arbiter_create_snapshot" -> handleCreateSnapshot(args);
			case "arbiter_scan_now" -> handleScanNow();
			case "arbiter_enqueue_merge" -> handleEnqueueMerge(args);
			case "arbiter_merge_queue_status" -> handleMergeQueueStatus(args);
			case "arbiter_verify_audit_chain" -> handleVerifyAuditChain(args);
			default -> throw new McpProtocolException(
					JsonRpcError.INVALID_PARAMS,
					"Unknown MCP tool: " + name
			);
		};
		return formatToolResult(payload, false);
	}

	private Object handleListAgents() {
		List<AgentRecord> agents = gitWorktreeService.listAgents();
		List<Map<String, Object>> items = new ArrayList<>(agents.size());
		for (AgentRecord agent : agents) {
			int openViolations = violationRegistry.listViolations("OPEN", agent.agentId(), null).size();
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("agentId", agent.agentId());
			item.put("repoPath", agent.repoPath());
			item.put("branch", agent.branchName());
			item.put("worktreePath", agent.worktreePath());
			item.put("status", agent.status());
			item.put("createdAt", agent.createdAt());
			item.put("openViolationsCount", openViolations);
			items.add(item);
		}
		return Map.of("agents", items, "count", items.size());
	}

	private Object handleCheckConflicts(Map<String, Object> args) {
		String agentId = optionalString(args, "agentId");
		String repoPath = optionalString(args, "repoPath");
		String normRepo = repoPath != null ? LeaseRegistry.normalizeRepoPath(repoPath) : null;

		List<ConflictRecord> filtered = leaseRegistry.listConflicts("OPEN").stream()
				.filter(c -> agentId == null
						|| agentId.equals(c.ownerAgentId())
						|| agentId.equals(c.collidingAgentId()))
				.filter(c -> normRepo == null || normRepo.equals(c.repoPath()))
				.toList();

		return Map.of("conflicts", filtered, "count", filtered.size());
	}

	private Object handleCheckPolicy(Map<String, Object> args) {
		String repoPath = requiredString(args, "repoPath");
		String filePath = requiredString(args, "filePath");
		String proposedContent = optionalStringRaw(args, "proposedContent");

		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, filePath);
		ArbiterPolicyConfig config = policyLoader.load(repoPath);

		ParsedFileChange change = buildSyntheticChange(displayFile, proposedContent);
		List<PolicyFinding> findings = new ArrayList<>();
		findings.addAll(pathAndBudgetEvaluator.evaluate("mcp-preflight", normRepo, null, config, List.of(change)));
		findings.addAll(secretFirewall.evaluate("mcp-preflight", normRepo, null, config, List.of(change)));

		PolicyAction highestAction = null;
		for (PolicyFinding finding : findings) {
			if (highestAction == null || severityRank(finding.action()) > severityRank(highestAction)) {
				highestAction = finding.action();
			}
		}

		boolean allowed = highestAction == null || highestAction == PolicyAction.WARN;
		String effectiveAction = highestAction != null ? highestAction.name() : "ALLOW";

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("allowed", allowed);
		result.put("action", effectiveAction);
		result.put("filePath", displayFile);
		result.put("findings", findings);
		return result;
	}

	private Object handleGetSymbolImpact(Map<String, Object> args) {
		String repoPath = requiredString(args, "repoPath");
		String filePath = requiredString(args, "filePath");
		String symbolName = optionalString(args, "symbolName");

		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, filePath);
		String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);

		SymbolGraphSnapshot graph = symbolLeaseRegistry.snapshotGraph(normRepo, extractorRegistry);

		List<SymbolLeaseRecord> activeSymbolLeases = graph.symbolLeases().stream()
				.filter(lease -> LeaseRegistry.normalizeFileKey(normRepo, lease.filePath()).equals(fileKey))
				.filter(lease -> symbolName == null || matchesSymbolName(lease.symbolName(), symbolName))
				.toList();

		List<SignatureChange> signatureChanges = graph.signatureChanges().stream()
				.filter(sc -> LeaseRegistry.normalizeFileKey(normRepo, sc.filePath()).equals(fileKey))
				.filter(sc -> symbolName == null
						|| matchesSymbolName(sc.symbolName(), symbolName)
						|| matchesSymbolName(sc.qualifiedName(), symbolName))
				.toList();

		Set<String> targetSimpleNames = new LinkedHashSet<>();
		if (symbolName != null) {
			targetSimpleNames.add(extractSimpleName(symbolName));
		} else {
			for (SymbolLeaseRecord lease : activeSymbolLeases) {
				targetSimpleNames.add(extractSimpleName(lease.symbolName()));
			}
			for (SignatureChange sc : signatureChanges) {
				targetSimpleNames.add(extractSimpleName(sc.symbolName()));
			}
			collectDefinedSymbolNamesFromDisk(Path.of(repoPath), displayFile, targetSimpleNames);
		}

		List<DependencyEdge> activeAgentCallers = graph.dependencyEdges().stream()
				.filter(edge -> !LeaseRegistry.normalizeFileKey(normRepo, edge.callerFilePath()).equals(fileKey))
				.filter(edge -> {
					boolean fileMatch = edge.calleeFilePath() != null
							&& LeaseRegistry.normalizeFileKey(normRepo, edge.calleeFilePath()).equals(fileKey);
					boolean symbolMatch = targetSimpleNames.contains(edge.symbolName());
					if (symbolName != null) {
						return symbolMatch && (fileMatch || edge.calleeFilePath() == null);
					}
					return fileMatch || symbolMatch;
				})
				.toList();

		List<Map<String, Object>> repoCallSites = scanRepoCallSites(
				Path.of(repoPath),
				normRepo,
				fileKey,
				targetSimpleNames
		);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("repoPath", normRepo);
		result.put("filePath", displayFile);
		if (symbolName != null) {
			result.put("symbolName", symbolName);
		}
		result.put("activeSymbolLeases", activeSymbolLeases);
		result.put("signatureChanges", signatureChanges);
		result.put("activeAgentCallers", activeAgentCallers);
		result.put("repoCallSites", repoCallSites);
		return result;
	}

	private Object handleCreateSnapshot(Map<String, Object> args) {
		String agentId = requiredString(args, "agentId");
		String reason = optionalString(args, "reason");
		SnapshotRecord snapshot = snapshotService.createSnapshot(
				agentId,
				reason != null ? reason : "mcp-snapshot"
		);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("snapshotId", snapshot.snapshotId());
		result.put("gitRef", snapshot.gitRef());
		result.put("agentId", snapshot.agentId());
		result.put("reason", snapshot.reason());
		result.put("createdAt", snapshot.createdAt());
		result.put("fileSummary", snapshot.fileSummary());
		return result;
	}

	private Object handleScanNow() {
		worktreeWatcherService.triggerScan();
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("scanned", true);
		result.put("openConflictsCount", leaseRegistry.listConflicts("OPEN").size());
		result.put("openViolationsCount", violationRegistry.listViolations("OPEN", null, null).size());
		result.put("activeLeasesCount", leaseRegistry.listLeases().size());
		return result;
	}

	private Object handleEnqueueMerge(Map<String, Object> args) {
		String repoPath = requiredString(args, "repoPath");
		String agentId = requiredString(args, "agentId");
		String branchName = requiredString(args, "branchName");
		String baseBranch = optionalString(args, "baseBranch");

		MergeQueueEntry entry = mergeQueueService.enqueue(repoPath, agentId, branchName, baseBranch);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("enqueued", true);
		result.put("entry", entry);
		return result;
	}

	private Object handleMergeQueueStatus(Map<String, Object> args) {
		String repoPath = optionalString(args, "repoPath");
		String baseBranch = optionalString(args, "baseBranch");

		List<MergeQueueEntry> entries = mergeQueueService.listEntries(repoPath, baseBranch, null);
		List<MergeRunRecord> recentRuns = mergeQueueService.listRuns(repoPath, 5);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("entries", entries);
		result.put("entryCount", entries.size());
		result.put("latestRun", recentRuns.isEmpty() ? null : recentRuns.getFirst());
		result.put("recentRuns", recentRuns);
		return result;
	}

	private Object handleVerifyAuditChain(Map<String, Object> args) {
		int limit = optionalBoundedInt(args, "limit", 20, 1, 500);
		AuditChainVerification verification = auditLedgerService.verifyChain();
		List<AuditEntry> recentEntries = auditLedgerService.query(null, null, null, limit);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("valid", verification.valid());
		result.put("totalEntries", verification.totalEntries());
		result.put("verifiedEntries", verification.verifiedEntries());
		result.put("headHash", verification.headHash());
		result.put("firstBrokenSeqId", verification.firstBrokenSeqId());
		result.put("failureReason", verification.failureReason());
		result.put("recentEntries", recentEntries);
		return result;
	}

	private void collectDefinedSymbolNamesFromDisk(Path repoRoot, String displayFile, Set<String> out) {
		if (!Files.isDirectory(repoRoot) || !extractorRegistry.supports(displayFile)) {
			return;
		}
		Path target = repoRoot.resolve(displayFile).normalize();
		if (!target.startsWith(repoRoot.toAbsolutePath().normalize()) || !Files.isRegularFile(target)) {
			return;
		}
		try {
			if (Files.size(target) > MAX_IMPACT_FILE_BYTES) {
				return;
			}
			String content = Files.readString(target, StandardCharsets.UTF_8);
			Optional<FileSymbolSnapshot> snap = extractorRegistry.extract(displayFile, content);
			snap.ifPresent(s -> {
				for (SymbolDefinition sym : s.symbols()) {
					out.add(sym.name());
				}
			});
		} catch (IOException ignored) {
		}
	}

	private List<Map<String, Object>> scanRepoCallSites(
			Path repoRoot,
			String normRepo,
			String targetFileKey,
			Set<String> targetSimpleNames
	) {
		if (!Files.isDirectory(repoRoot) || targetSimpleNames.isEmpty()) {
			return List.of();
		}
		Path absRoot = repoRoot.toAbsolutePath().normalize();
		List<Map<String, Object>> callers = new ArrayList<>();
		int[] scanned = {0};

		try {
			Files.walkFileTree(absRoot, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					Path name = dir.getFileName();
					if (name != null) {
						String dirName = name.toString();
						if (".git".equals(dirName) || ".arbiter".equals(dirName)
								|| "target".equals(dirName) || "node_modules".equals(dirName)) {
							return FileVisitResult.SKIP_SUBTREE;
						}
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					if (scanned[0] >= MAX_IMPACT_FILES) {
						return FileVisitResult.TERMINATE;
					}
					String rel = absRoot.relativize(file).toString().replace('\\', '/');
					if (!extractorRegistry.supports(rel)) {
						return FileVisitResult.CONTINUE;
					}
					String key = LeaseRegistry.normalizeFileKey(normRepo, rel);
					if (key.equals(targetFileKey) || attrs.size() > MAX_IMPACT_FILE_BYTES) {
						return FileVisitResult.CONTINUE;
					}
					scanned[0]++;
					try {
						String content = Files.readString(file, StandardCharsets.UTF_8);
						Optional<FileSymbolSnapshot> snap = extractorRegistry.extract(rel, content);
						if (snap.isPresent()) {
							for (CallSite cs : snap.get().callSites()) {
								if (targetSimpleNames.contains(cs.calleeName())) {
									Map<String, Object> item = new LinkedHashMap<>();
									item.put("callerFilePath", rel);
									item.put("symbolName", cs.calleeName());
									item.put("argCount", cs.argCount());
									item.put("lineNumber", cs.line());
									callers.add(item);
								}
							}
						}
					} catch (IOException ignored) {
					}
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException ignored) {
		}
		return List.copyOf(callers);
	}

	private static ParsedFileChange buildSyntheticChange(String displayFile, String proposedContent) {
		if (proposedContent == null || proposedContent.isEmpty()) {
			return new ParsedFileChange(displayFile, List.of(new LineRange(1, 1)), "");
		}
		String normalized = proposedContent.replace("\r\n", "\n").replace('\r', '\n');
		String[] lines = normalized.split("\n", -1);
		int count = lines.length;
		if (count > 1 && lines[count - 1].isEmpty()) {
			count--;
		}
		StringBuilder diff = new StringBuilder();
		diff.append("diff --git a/").append(displayFile).append(" b/").append(displayFile).append('\n');
		diff.append("--- a/").append(displayFile).append('\n');
		diff.append("+++ b/").append(displayFile).append('\n');
		diff.append("@@ -1,0 +1,").append(Math.max(1, count)).append(" @@\n");
		for (int i = 0; i < count; i++) {
			diff.append('+').append(lines[i]).append('\n');
		}
		return new ParsedFileChange(
				displayFile,
				List.of(new LineRange(1, Math.max(1, count))),
				diff.toString()
		);
	}

	private Map<String, Object> formatToolResult(Object payload, boolean isError) {
		String jsonText = objectMapper.writeValueAsString(payload);
		Map<String, Object> contentItem = new LinkedHashMap<>();
		contentItem.put("type", "text");
		contentItem.put("text", jsonText);

		Map<String, Object> response = new LinkedHashMap<>();
		response.put("content", List.of(contentItem));
		response.put("isError", isError);
		return response;
	}

	private static int severityRank(PolicyAction action) {
		return switch (action) {
			case WARN -> 1;
			case FREEZE -> 2;
			case BLOCK -> 3;
		};
	}

	private static boolean matchesSymbolName(String candidate, String filter) {
		if (candidate == null || filter == null) {
			return false;
		}
		String cleanFilter = filter.trim();
		return candidate.equals(cleanFilter)
				|| candidate.endsWith("." + cleanFilter)
				|| extractSimpleName(candidate).equals(extractSimpleName(cleanFilter));
	}

	private static String extractSimpleName(String symbolName) {
		if (symbolName == null) {
			return "";
		}
		int dot = symbolName.lastIndexOf('.');
		int colon = symbolName.lastIndexOf("::");
		int split = Math.max(dot >= 0 ? dot + 1 : -1, colon >= 0 ? colon + 2 : -1);
		return split > 0 ? symbolName.substring(split) : symbolName;
	}

	private static String requiredString(Map<String, Object> args, String key) {
		Object val = args.get(key);
		if (!(val instanceof String s) || s.isBlank()) {
			throw new McpProtocolException(
					JsonRpcError.INVALID_PARAMS,
					"Missing or blank required argument: " + key
			);
		}
		return s.trim();
	}

	private static String optionalString(Map<String, Object> args, String key) {
		Object val = args.get(key);
		if (val == null) {
			return null;
		}
		if (!(val instanceof String s)) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, key + " must be a string");
		}
		String trimmed = s.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	private static String optionalStringRaw(Map<String, Object> args, String key) {
		Object val = args.get(key);
		if (val == null) {
			return null;
		}
		if (!(val instanceof String s)) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, key + " must be a string");
		}
		return s;
	}

	private static int optionalBoundedInt(Map<String, Object> args, String key, int defaultValue, int min, int max) {
		Object val = args.get(key);
		if (val == null) {
			return defaultValue;
		}
		if (!(val instanceof Number num)) {
			throw new McpProtocolException(JsonRpcError.INVALID_PARAMS, key + " must be an integer");
		}
		int parsed = num.intValue();
		if (parsed < min || parsed > max) {
			throw new McpProtocolException(
					JsonRpcError.INVALID_PARAMS,
					key + " must be between " + min + " and " + max
			);
		}
		return parsed;
	}

	private static List<McpToolDefinition> buildDefinitions() {
		return List.of(
				new McpToolDefinition(
						"arbiter_list_agents",
						"Lists registered Arbiter agents with their status, branch, worktree path, and open policy violation count.",
						schema(Map.of(), List.of())
				),
				new McpToolDefinition(
						"arbiter_check_conflicts",
						"Checks active line-level and semantic conflicts, optionally filtered by agentId or repoPath.",
						schema(
								Map.of(
										"agentId", Map.of("type", "string", "description", "Optional agent ID filter"),
										"repoPath", Map.of("type", "string", "description", "Optional repository root filter")
								),
								List.of()
						)
				),
				new McpToolDefinition(
						"arbiter_check_policy",
						"Runs a pre-flight policy check (protected paths, file diff budget, and secret firewall) before applying an edit.",
						schema(
								Map.of(
										"repoPath", Map.of("type", "string", "description", "Target repository root path"),
										"filePath", Map.of("type", "string", "description", "Repo-relative path of file being edited"),
										"proposedContent", Map.of("type", "string", "description", "Optional proposed file content to scan")
								),
								List.of("repoPath", "filePath")
						)
				),
				new McpToolDefinition(
						"arbiter_get_symbol_impact",
						"Returns active symbol leases, breaking signature changes, and cross-file callers for a file or symbol before refactoring.",
						schema(
								Map.of(
										"repoPath", Map.of("type", "string", "description", "Target repository root path"),
										"filePath", Map.of("type", "string", "description", "Repo-relative path of target source file"),
										"symbolName", Map.of("type", "string", "description", "Optional symbol or method name filter")
								),
								List.of("repoPath", "filePath")
						)
				),
				new McpToolDefinition(
						"arbiter_create_snapshot",
						"Creates a non-destructive Git-ref snapshot under refs/arbiter/snapshots for an agent worktree.",
						schema(
								Map.of(
										"agentId", Map.of("type", "string", "description", "Registered agent ID"),
										"reason", Map.of("type", "string", "description", "Optional checkpoint reason")
								),
								List.of("agentId")
						)
				),
				new McpToolDefinition(
						"arbiter_scan_now",
						"Triggers an immediate worktree scan and returns updated open conflict, violation, and lease counts.",
						schema(Map.of(), List.of())
				),
				new McpToolDefinition(
						"arbiter_enqueue_merge",
						"Enqueues an agent branch into the speculative merge queue (enforcing clean policy & freeze gates).",
						schema(
								Map.of(
										"repoPath", Map.of("type", "string", "description", "Target repository root path"),
										"agentId", Map.of("type", "string", "description", "Agent identifier owning the branch"),
										"branchName", Map.of("type", "string", "description", "Branch name to merge"),
										"baseBranch", Map.of("type", "string", "description", "Optional target base branch (defaults to main)")
								),
								List.of("repoPath", "agentId", "branchName")
						)
				),
				new McpToolDefinition(
						"arbiter_merge_queue_status",
						"Returns merge queue entries and the latest speculative merge run (including blameReason, interactingAgentId, and errorTail).",
						schema(
								Map.of(
										"repoPath", Map.of("type", "string", "description", "Optional target repository root path"),
										"baseBranch", Map.of("type", "string", "description", "Optional target base branch filter")
								),
								List.of()
						)
				),
				new McpToolDefinition(
						"arbiter_verify_audit_chain",
						"Streams and verifies the entire SHA-256 hash-chained audit ledger and returns recent receipts.",
						schema(
								Map.of(
										"limit", Map.of("type", "integer", "description", "Optional max recent entries to return (1-500, default 20)")
								),
								List.of()
						)
				)
		);
	}

	private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
		Map<String, Object> s = new LinkedHashMap<>();
		s.put("type", "object");
		s.put("properties", properties);
		if (!required.isEmpty()) {
			s.put("required", required);
		}
		return s;
	}

}

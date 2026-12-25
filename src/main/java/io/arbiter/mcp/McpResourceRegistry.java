package io.arbiter.mcp;

import io.arbiter.audit.AuditChainVerification;
import io.arbiter.audit.AuditEntry;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.LeaseRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.merge.MergeQueueEntry;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.merge.SpeculativeMergeQueueService;
import io.arbiter.metrics.AgentTelemetryService;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.ArbiterPolicyLoader.LoadedPolicy;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.semantic.SymbolLeaseRecord;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Exposes read-only MCP resources ({@code arbiter://status}, {@code arbiter://leases},
 * {@code arbiter://policies}, {@code arbiter://violations}) for AI coding clients.
 */
@Component
public class McpResourceRegistry implements McpResourceProvider {

	public static final String URI_STATUS = "arbiter://status";
	public static final String URI_LEASES = "arbiter://leases";
	public static final String URI_POLICIES = "arbiter://policies";
	public static final String URI_VIOLATIONS = "arbiter://violations";
	public static final String URI_MERGE_QUEUE = "arbiter://merge-queue";
	public static final String URI_AUDIT = "arbiter://audit";
	public static final String URI_METRICS = "arbiter://metrics";

	private static final String MIME_JSON = "application/json";

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final ArbiterPolicyLoader policyLoader;
	private final PolicyViolationRegistry violationRegistry;
	private final SpeculativeMergeQueueService mergeQueueService;
	private final AuditLedgerService auditLedgerService;
	private final AgentTelemetryService telemetryService;
	private final ObjectMapper objectMapper;
	private final List<McpResourceDefinition> definitions;

	public McpResourceRegistry(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			ArbiterPolicyLoader policyLoader,
			PolicyViolationRegistry violationRegistry,
			SpeculativeMergeQueueService mergeQueueService,
			AuditLedgerService auditLedgerService,
			AgentTelemetryService telemetryService,
			ObjectMapper objectMapper
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.policyLoader = policyLoader;
		this.violationRegistry = violationRegistry;
		this.mergeQueueService = mergeQueueService;
		this.auditLedgerService = auditLedgerService;
		this.telemetryService = telemetryService;
		this.objectMapper = objectMapper;
		this.definitions = List.of(
				new McpResourceDefinition(
						URI_STATUS,
						"Arbiter Daemon Status",
						"Daemon health, Java/Virtual Thread runtime metrics, and agent/conflict/violation counts.",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_LEASES,
						"Active Line & Symbol Leases",
						"Current hunk-level file leases and semantic symbol leases held by active agents.",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_POLICIES,
						"Effective Repository Policies",
						"Active arbiter.yml policy configuration and its loading source (FILE or DEFAULTS).",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_VIOLATIONS,
						"Open Policy Violations",
						"Active OPEN policy violations (protected paths, diff budgets, redacted secrets, edit loops).",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_MERGE_QUEUE,
						"Speculative Merge Queue & Bisect Runs",
						"Current merge queue entries and recent speculative verification/bisection runs.",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_AUDIT,
						"Tamper-Evident Audit Ledger & Chain Verification",
						"SHA-256 hash-chain verification verdict alongside recent audit ledger receipts.",
						MIME_JSON
				),
				new McpResourceDefinition(
						URI_METRICS,
						"Control-Plane Telemetry & Agent Scorecards",
						"Live telemetry snapshot aggregating reliability scorecards, collision tiers, policy counts, and merge bisection metrics.",
						MIME_JSON
				)
		);
	}

	@Override
	public List<McpResourceDefinition> listResources() {
		return definitions;
	}

	@Override
	public Map<String, Object> readResource(String uri) {
		Object payload = switch (uri) {
			case URI_STATUS -> buildStatusPayload();
			case URI_LEASES -> buildLeasesPayload();
			case URI_POLICIES -> buildPoliciesPayload();
			case URI_VIOLATIONS -> buildViolationsPayload();
			case URI_MERGE_QUEUE -> buildMergeQueuePayload();
			case URI_AUDIT -> buildAuditPayload();
			case URI_METRICS -> telemetryService.snapshot(null);
			default -> throw new McpProtocolException(
					JsonRpcError.INVALID_PARAMS,
					"Unknown MCP resource URI: " + uri
			);
		};

		String json = objectMapper.writeValueAsString(payload);
		Map<String, Object> contentItem = new LinkedHashMap<>();
		contentItem.put("uri", uri);
		contentItem.put("mimeType", MIME_JSON);
		contentItem.put("text", json);
		return Map.of("contents", List.of(contentItem));
	}

	private Map<String, Object> buildStatusPayload() {
		List<AgentRecord> agents = gitWorktreeService.listAgents();
		long active = agents.stream().filter(a -> "ACTIVE".equals(a.status())).count();
		long frozen = agents.stream().filter(a -> "FROZEN".equals(a.status())).count();
		long completed = agents.stream().filter(a -> "COMPLETED".equals(a.status())).count();

		List<ConflictRecord> openConflicts = leaseRegistry.listConflicts("OPEN");
		List<PolicyViolationRecord> openViolations = violationRegistry.listViolations("OPEN", null, null);
		List<LeaseRecord> lineLeases = leaseRegistry.listLeases();
		List<SymbolLeaseRecord> symbolLeases = symbolLeaseRegistry.listSymbolLeases(null);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "UP");
		result.put("javaVersion", System.getProperty("java.version"));
		result.put("virtualThread", Thread.currentThread().isVirtual());
		result.put("agentsCount", agents.size());
		result.put("activeAgentsCount", active);
		result.put("frozenAgentsCount", frozen);
		result.put("completedAgentsCount", completed);
		result.put("openConflictsCount", openConflicts.size());
		result.put("openViolationsCount", openViolations.size());
		result.put("activeLeasesCount", lineLeases.size());
		result.put("activeSymbolLeasesCount", symbolLeases.size());
		return result;
	}

	private Map<String, Object> buildLeasesPayload() {
		List<LeaseRecord> lineLeases = leaseRegistry.listLeases();
		List<SymbolLeaseRecord> symbolLeases = symbolLeaseRegistry.listSymbolLeases(null);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("lineLeases", lineLeases);
		result.put("symbolLeases", symbolLeases);
		result.put("lineLeaseCount", lineLeases.size());
		result.put("symbolLeaseCount", symbolLeases.size());
		return result;
	}

	private LoadedPolicy buildPoliciesPayload() {
		List<AgentRecord> agents = gitWorktreeService.listAgents();
		String targetRepo = null;
		if (!agents.isEmpty()) {
			targetRepo = agents.stream()
					.filter(a -> "ACTIVE".equals(a.status()) || "FROZEN".equals(a.status()))
					.findFirst()
					.map(AgentRecord::repoPath)
					.orElse(agents.getFirst().repoPath());
		}
		return policyLoader.loadWithMetadata(targetRepo);
	}

	private Map<String, Object> buildViolationsPayload() {
		List<PolicyViolationRecord> openViolations = violationRegistry.listViolations("OPEN", null, null);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("violations", openViolations);
		result.put("count", openViolations.size());
		return result;
	}

	private Map<String, Object> buildMergeQueuePayload() {
		List<MergeQueueEntry> entries = mergeQueueService.listEntries(null, null, null);
		List<MergeRunRecord> recentRuns = mergeQueueService.listRuns(null, 10);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("entries", entries);
		result.put("entryCount", entries.size());
		result.put("latestRun", recentRuns.isEmpty() ? null : recentRuns.getFirst());
		result.put("recentRuns", recentRuns);
		return result;
	}

	private Map<String, Object> buildAuditPayload() {
		AuditChainVerification verification = auditLedgerService.verifyChain();
		List<AuditEntry> recentEntries = auditLedgerService.query(null, null, null, 25);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("verification", verification);
		result.put("recentEntries", recentEntries);
		result.put("entryCount", recentEntries.size());
		return result;
	}

}

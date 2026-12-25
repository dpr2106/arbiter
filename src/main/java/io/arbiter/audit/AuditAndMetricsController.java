package io.arbiter.audit;

import io.arbiter.metrics.AgentTelemetryService;
import io.arbiter.metrics.TelemetrySnapshot;
import io.arbiter.worktree.WorktreeException;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints exposing the SHA-256 hash-chained audit ledger, control-plane telemetry
 * scorecards, and Markdown/JSON post-mortem incident report exports.
 */
@RestController
@RequestMapping("/api")
public class AuditAndMetricsController {

	private static final MediaType TEXT_MARKDOWN_UTF8 = MediaType.parseMediaType("text/markdown; charset=UTF-8");

	private final AuditLedgerService auditLedgerService;
	private final AgentTelemetryService telemetryService;
	private final IncidentReportService incidentReportService;

	public AuditAndMetricsController(
			AuditLedgerService auditLedgerService,
			AgentTelemetryService telemetryService,
			IncidentReportService incidentReportService
	) {
		this.auditLedgerService = auditLedgerService;
		this.telemetryService = telemetryService;
		this.incidentReportService = incidentReportService;
	}

	@GetMapping("/audit")
	public List<AuditEntry> queryAuditLedger(
			@RequestParam(required = false) String repoPath,
			@RequestParam(required = false) String agentId,
			@RequestParam(required = false) String action,
			@RequestParam(defaultValue = "50") int limit
	) {
		validateLimit(limit);
		AuditAction parsedAction = parseAuditAction(action);
		return auditLedgerService.query(repoPath, agentId, parsedAction, limit);
	}

	@GetMapping("/audit/verify")
	public AuditChainVerification verifyAuditChain() {
		return auditLedgerService.verifyChain();
	}

	@GetMapping("/metrics")
	public TelemetrySnapshot getMetrics(@RequestParam(required = false) String repoPath) {
		return telemetryService.snapshot(repoPath);
	}

	@GetMapping("/reports/incident")
	public ResponseEntity<?> exportIncidentReport(
			@RequestParam(required = false) String repoPath,
			@RequestParam(defaultValue = "json") String format,
			@RequestParam(defaultValue = "50") int limit
	) {
		validateLimit(limit);
		String normalizedFormat = format == null ? "json" : format.trim().toLowerCase(Locale.ROOT);
		if (!"json".equals(normalizedFormat)
				&& !"markdown".equals(normalizedFormat)
				&& !"md".equals(normalizedFormat)) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid report format '" + format + "'. Allowed: json, markdown, md"
			);
		}

		IncidentReport report = incidentReportService.generateReport(repoPath, limit);
		if ("markdown".equals(normalizedFormat) || "md".equals(normalizedFormat)) {
			String markdown = incidentReportService.renderMarkdown(report);
			return ResponseEntity.ok()
					.contentType(TEXT_MARKDOWN_UTF8)
					.header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"arbiter-incident-report.md\"")
					.body(markdown);
		}

		return ResponseEntity.ok()
				.contentType(MediaType.APPLICATION_JSON)
				.body(report);
	}

	private static void validateLimit(int limit) {
		if (limit < 1 || limit > IncidentReportService.MAX_AUDIT_LIMIT) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"limit must be between 1 and " + IncidentReportService.MAX_AUDIT_LIMIT
			);
		}
	}

	private static AuditAction parseAuditAction(String rawAction) {
		if (rawAction == null || rawAction.isBlank()) {
			return null;
		}
		try {
			return AuditAction.valueOf(rawAction.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid audit action '" + rawAction + "'"
			);
		}
	}

}

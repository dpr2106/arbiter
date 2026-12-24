package io.arbiter.policy;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.WorktreeException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Thread-safe, SQLite-backed registry of policy violations with startup hydration
 * and deduplication for active {@code OPEN} findings.
 */
@Service
@Order(120)
public class PolicyViolationRegistry implements ApplicationRunner {

	private static final Set<String> VALID_QUERY_STATUSES = Set.of("OPEN", "DISMISSED", "RESOLVED");
	private static final Set<String> TERMINAL_STATUSES = Set.of("DISMISSED", "RESOLVED");

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;

	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	private final Map<String, PolicyViolationRecord> violationsById = new LinkedHashMap<>();
	private final Map<DedupeKey, String> openViolationIdByKey = new HashMap<>();
	private final Set<DedupeKey> suppressedDismissedKeys = new HashSet<>();

	@Autowired
	public PolicyViolationRegistry(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
	}

	public PolicyViolationRegistry(JdbcTemplate jdbcTemplate) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate));
	}

	private static PlatformTransactionManager createTransactionManager(JdbcTemplate jdbcTemplate) {
		DataSource dataSource = Objects.requireNonNull(
				jdbcTemplate.getDataSource(),
				"JdbcTemplate DataSource must not be null"
		);
		return new DataSourceTransactionManager(dataSource);
	}

	@Override
	public void run(ApplicationArguments args) {
		hydrateFromDatabase();
	}

	public void hydrateFromDatabase() {
		lock.writeLock().lock();
		try {
			violationsById.clear();
			openViolationIdByKey.clear();
			suppressedDismissedKeys.clear();

			List<PolicyViolationRecord> rows = jdbcTemplate.query(
					"""
					SELECT violation_id, agent_id, repo_path, file_path, rule_type, severity,
					       action, detail, redacted_snippet, status, fingerprint, detected_at, resolved_at
					FROM policy_violations
					ORDER BY detected_at ASC, violation_id ASC
					""",
					PolicyViolationRegistry::mapRow
			);
			for (PolicyViolationRecord row : rows) {
				String normRepo = LeaseRegistry.normalizeRepoPath(row.repoPath());
				String displayFile = row.filePath() != null && !row.filePath().isBlank()
						? LeaseRegistry.normalizeFilePath(normRepo, row.filePath())
						: null;
				PolicyViolationRecord normalized = new PolicyViolationRecord(
						row.violationId(),
						row.agentId(),
						normRepo,
						displayFile,
						row.ruleType(),
						row.severity(),
						row.action(),
						row.detail(),
						row.redactedSnippet(),
						row.status(),
						row.fingerprint(),
						row.detectedAt(),
						row.resolvedAt()
				);
				violationsById.put(normalized.violationId(), normalized);
				DedupeKey key = new DedupeKey(
						normRepo, normalized.agentId(), normalized.ruleType(), normalized.fingerprint()
				);
				if ("OPEN".equalsIgnoreCase(normalized.status())) {
					openViolationIdByKey.put(key, normalized.violationId());
				} else if ("DISMISSED".equalsIgnoreCase(normalized.status())) {
					suppressedDismissedKeys.add(key);
				}
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public List<PolicyViolationRecord> recordFindings(
			String agentId,
			String repoPath,
			List<PolicyFinding> findings
	) {
		if (agentId == null || agentId.isBlank() || findings == null || findings.isEmpty()) {
			return List.of();
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);

		lock.writeLock().lock();
		try {
			List<PolicyViolationRecord> created = new ArrayList<>();
			transactionTemplate.executeWithoutResult(status -> {
				for (PolicyFinding finding : findings) {
					if (finding == null) {
						continue;
					}
					DedupeKey key = new DedupeKey(normRepo, agentId, finding.ruleType(), finding.fingerprint());
					if (openViolationIdByKey.containsKey(key) || suppressedDismissedKeys.contains(key)) {
						continue;
					}

					String displayFile = finding.filePath() != null && !finding.filePath().isBlank()
							? LeaseRegistry.normalizeFilePath(normRepo, finding.filePath())
							: null;
					PolicyViolationRecord record = new PolicyViolationRecord(
							UUID.randomUUID().toString(),
							agentId,
							normRepo,
							displayFile,
							finding.ruleType(),
							finding.severity(),
							finding.action(),
							finding.detail(),
							finding.redactedSnippet(),
							"OPEN",
							finding.fingerprint(),
							Instant.now().toString(),
							null
					);

					jdbcTemplate.update(
							"""
							INSERT INTO policy_violations (
								violation_id, agent_id, repo_path, file_path, rule_type, severity,
								action, detail, redacted_snippet, status, fingerprint, detected_at, resolved_at
							) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
							""",
							record.violationId(),
							record.agentId(),
							record.repoPath(),
							record.filePath(),
							record.ruleType().name(),
							record.severity(),
							record.action().name(),
							record.detail(),
							record.redactedSnippet(),
							record.status(),
							record.fingerprint(),
							record.detectedAt(),
							record.resolvedAt()
					);

					violationsById.put(record.violationId(), record);
					openViolationIdByKey.put(key, record.violationId());
					created.add(record);
				}
			});
			return List.copyOf(created);
		} finally {
			lock.writeLock().unlock();
		}
	}

	public Optional<PolicyViolationRecord> recordFinding(
			String agentId,
			String repoPath,
			PolicyFinding finding
	) {
		if (finding == null) {
			return Optional.empty();
		}
		List<PolicyViolationRecord> recorded = recordFindings(agentId, repoPath, List.of(finding));
		return recorded.isEmpty() ? Optional.empty() : Optional.of(recorded.getFirst());
	}

	public List<PolicyViolationRecord> listViolations(String status, String agentId, PolicyRuleType ruleType) {
		String normalizedStatus = null;
		if (status != null && !status.isBlank()) {
			normalizedStatus = status.trim().toUpperCase(Locale.ROOT);
			if (!VALID_QUERY_STATUSES.contains(normalizedStatus)) {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						"Invalid policy violation status '" + status + "'. Allowed: OPEN, DISMISSED, RESOLVED"
				);
			}
		}
		String agentFilter = agentId != null && !agentId.isBlank() ? agentId.trim() : null;

		lock.readLock().lock();
		try {
			List<PolicyViolationRecord> result = new ArrayList<>();
			for (PolicyViolationRecord record : violationsById.values()) {
				if (normalizedStatus != null && !normalizedStatus.equalsIgnoreCase(record.status())) {
					continue;
				}
				if (agentFilter != null && !agentFilter.equals(record.agentId())) {
					continue;
				}
				if (ruleType != null && ruleType != record.ruleType()) {
					continue;
				}
				result.add(record);
			}
			result.sort(Comparator.comparing(PolicyViolationRecord::detectedAt).reversed()
					.thenComparing(PolicyViolationRecord::violationId));
			return List.copyOf(result);
		} finally {
			lock.readLock().unlock();
		}
	}

	public PolicyViolationRecord getViolation(String violationId) {
		if (violationId == null || violationId.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "violationId is required");
		}
		lock.readLock().lock();
		try {
			PolicyViolationRecord record = violationsById.get(violationId.trim());
			if (record == null) {
				throw new WorktreeException(HttpStatus.NOT_FOUND, "Policy violation not found: " + violationId);
			}
			return record;
		} finally {
			lock.readLock().unlock();
		}
	}

	public PolicyViolationRecord updateStatus(String violationId, String newStatus) {
		if (violationId == null || violationId.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "violationId is required");
		}
		if (newStatus == null || newStatus.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "status is required");
		}
		String normalizedStatus = newStatus.trim().toUpperCase(Locale.ROOT);
		if (!TERMINAL_STATUSES.contains(normalizedStatus)) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid target violation status '" + newStatus + "'. Allowed: DISMISSED, RESOLVED"
			);
		}

		lock.writeLock().lock();
		try {
			PolicyViolationRecord existing = violationsById.get(violationId.trim());
			if (existing == null) {
				throw new WorktreeException(HttpStatus.NOT_FOUND, "Policy violation not found: " + violationId);
			}
			if (!"OPEN".equalsIgnoreCase(existing.status())) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Policy violation " + existing.violationId() + " is already " + existing.status()
				);
			}

			String resolvedAt = Instant.now().toString();
			PolicyViolationRecord updated = new PolicyViolationRecord(
					existing.violationId(),
					existing.agentId(),
					existing.repoPath(),
					existing.filePath(),
					existing.ruleType(),
					existing.severity(),
					existing.action(),
					existing.detail(),
					existing.redactedSnippet(),
					normalizedStatus,
					existing.fingerprint(),
					existing.detectedAt(),
					resolvedAt
			);

			transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
					"UPDATE policy_violations SET status = ?, resolved_at = ? WHERE violation_id = ?",
					normalizedStatus,
					resolvedAt,
					existing.violationId()
			));

			violationsById.put(updated.violationId(), updated);
			DedupeKey key = new DedupeKey(
					existing.repoPath(), existing.agentId(), existing.ruleType(), existing.fingerprint()
			);
			openViolationIdByKey.remove(key);
			if ("DISMISSED".equals(normalizedStatus)) {
				suppressedDismissedKeys.add(key);
			}
			return updated;
		} finally {
			lock.writeLock().unlock();
		}
	}

	@EventListener
	public void onAgentDeleting(AgentDeletingEvent event) {
		if (event != null && event.agentId() != null) {
			purgeAgent(event.agentId());
		}
	}

	public int purgeAgent(String agentId) {
		if (agentId == null || agentId.isBlank()) {
			return 0;
		}
		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status -> jdbcTemplate.update(
					"DELETE FROM policy_violations WHERE agent_id = ?",
					agentId
			));
			violationsById.entrySet().removeIf(entry -> agentId.equals(entry.getValue().agentId()));
			openViolationIdByKey.keySet().removeIf(key -> agentId.equals(key.agentId()));
			suppressedDismissedKeys.removeIf(key -> agentId.equals(key.agentId()));
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	public int purgeRepo(String repoPath) {
		if (repoPath == null || repoPath.isBlank()) {
			return 0;
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status -> jdbcTemplate.update(
					"DELETE FROM policy_violations WHERE repo_path = ?",
					normRepo
			));
			violationsById.entrySet().removeIf(entry -> normRepo.equals(entry.getValue().repoPath()));
			openViolationIdByKey.keySet().removeIf(key -> normRepo.equals(key.repoKey()));
			suppressedDismissedKeys.removeIf(key -> normRepo.equals(key.repoKey()));
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	public int purgeAll() {
		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status ->
					jdbcTemplate.update("DELETE FROM policy_violations"));
			violationsById.clear();
			openViolationIdByKey.clear();
			suppressedDismissedKeys.clear();
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	private static PolicyViolationRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new PolicyViolationRecord(
				rs.getString("violation_id"),
				rs.getString("agent_id"),
				rs.getString("repo_path"),
				rs.getString("file_path"),
				PolicyRuleType.valueOf(rs.getString("rule_type")),
				rs.getString("severity"),
				PolicyAction.valueOf(rs.getString("action")),
				rs.getString("detail"),
				rs.getString("redacted_snippet"),
				rs.getString("status"),
				rs.getString("fingerprint"),
				rs.getString("detected_at"),
				rs.getString("resolved_at")
		);
	}

	private record DedupeKey(
			String repoKey,
			String agentId,
			PolicyRuleType ruleType,
			String fingerprint
	) {
	}

}

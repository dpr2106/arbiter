package io.arbiter.lease;

import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.semantic.SemanticCollision;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Thread-safe in-memory and SQLite-backed registry of hunk-level file leases and collision records.
 */
@Service
@Order(100)
public class LeaseRegistry implements ApplicationRunner {

	private static final Pattern AGENT_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,40}$");
	private static final Pattern STATUS_PATTERN = Pattern.compile("^[A-Za-z_]{1,20}$");
	private static final Pattern WINDOWS_DRIVE_PATTERN = Pattern.compile("^[a-zA-Z]:/.*$");
	private static final Pattern WINDOWS_DRIVE_PREFIX_PATTERN = Pattern.compile("^[a-zA-Z]:.*$");
	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;
	private final int lineBuffer;
	private final EventBus eventBus;

	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	private final ConcurrentHashMap<LeaseKey, List<LeaseRecord>> leasesByFile = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<AgentFileKey, String> diffSnippets = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, Set<LeaseKey>> watchedKeysByAgent = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, SuppressionEntry> resolvedSuppressions = new ConcurrentHashMap<>();

	@Autowired
	public LeaseRegistry(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager,
			@Value("${arbiter.lease.line-buffer:0}") int lineBuffer,
			EventBus eventBus
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.lineBuffer = Math.max(0, lineBuffer);
		this.eventBus = eventBus;
	}

	public LeaseRegistry(JdbcTemplate jdbcTemplate, int lineBuffer) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate), lineBuffer, null);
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

	/**
	 * Loads persisted leases for ACTIVE agents from SQLite into the in-memory index.
	 */
	public void hydrateFromDatabase() {
		lock.writeLock().lock();
		try {
			leasesByFile.clear();
			diffSnippets.clear();
			resolvedSuppressions.clear();
			List<HydratedLeaseRow> rows = jdbcTemplate.query(
					"""
					SELECT l.lease_id, l.agent_id, l.repo_path, l.file_path, l.start_line, l.end_line, l.acquired_at, l.updated_at, l.diff_snippet
					FROM leases l
					INNER JOIN agents a ON l.agent_id = a.agent_id
					WHERE a.status = 'ACTIVE'
					ORDER BY l.acquired_at ASC
					""",
					(rs, rowNum) -> new HydratedLeaseRow(mapLeaseRow(rs, rowNum), rs.getString("diff_snippet"))
			);
			for (HydratedLeaseRow hydratedRow : rows) {
				LeaseRecord row = hydratedRow.lease();
				String normRepo = normalizeRepoPath(row.repoPath());
				String displayFile = normalizeFilePath(normRepo, row.filePath());
				LeaseKey key = new LeaseKey(normRepo, normalizeFileKey(normRepo, displayFile));
				LeaseRecord normalizedRow = new LeaseRecord(
						row.leaseId(),
						row.agentId(),
						normRepo,
						displayFile,
						row.startLine(),
						row.endLine(),
						row.acquiredAt(),
						row.updatedAt()
				);
				leasesByFile.computeIfAbsent(key, ignored -> new ArrayList<>()).add(normalizedRow);
				if (hydratedRow.diffSnippet() != null) {
					diffSnippets.put(new AgentFileKey(row.agentId(), key), hydratedRow.diffSnippet());
				}
			}

			List<SuppressionEntry> suppressions = jdbcTemplate.query(
					"""
					SELECT suppression_id, repo_path, owner_agent_id, colliding_agent_id, fingerprint
					FROM resolved_suppressions
					""",
					(rs, rowNum) -> new SuppressionEntry(
							rs.getString("suppression_id"),
							normalizeRepoPath(rs.getString("repo_path")),
							rs.getString("owner_agent_id"),
							rs.getString("colliding_agent_id"),
							rs.getString("fingerprint")
					)
			);
			for (SuppressionEntry entry : suppressions) {
				resolvedSuppressions.put(entry.suppressionId(), entry);
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public List<LeaseRecord> listLeases() {
		lock.readLock().lock();
		try {
			List<LeaseRecord> snapshot = new ArrayList<>();
			for (List<LeaseRecord> bucket : leasesByFile.values()) {
				snapshot.addAll(bucket);
			}
			snapshot.sort(Comparator.comparing(LeaseRecord::updatedAt).reversed());
			return List.copyOf(snapshot);
		} finally {
			lock.readLock().unlock();
		}
	}

	public List<ConflictRecord> listConflicts(String statusFilter) {
		return listConflicts(statusFilter, null);
	}

	public List<ConflictRecord> listConflicts(String statusFilter, String typeFilter) {
		StringBuilder sql = new StringBuilder("""
				SELECT conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
				       owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at,
				       conflict_type, symbol_name, related_file_path, severity
				FROM conflicts
				""");
		List<Object> params = new ArrayList<>();
		List<String> clauses = new ArrayList<>();

		if (statusFilter != null && !statusFilter.isBlank()) {
			String normalized = statusFilter.trim().toUpperCase(Locale.ROOT);
			if (!STATUS_PATTERN.matcher(normalized).matches()) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid conflict status filter: " + statusFilter);
			}
			clauses.add("status = ?");
			params.add(normalized);
		}
		if (typeFilter != null && !typeFilter.isBlank()) {
			String normalizedType = typeFilter.trim().toUpperCase(Locale.ROOT);
			if (!List.of("LINE_HUNK", "SAME_SYMBOL", "SIGNATURE_DRIFT").contains(normalizedType)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid conflict type filter: " + typeFilter);
			}
			clauses.add("conflict_type = ?");
			params.add(normalizedType);
		}
		if (!clauses.isEmpty()) {
			sql.append(" WHERE ").append(String.join(" AND ", clauses));
		}
		sql.append(" ORDER BY detected_at DESC");

		return jdbcTemplate.query(sql.toString(), LeaseRegistry::mapConflictRow, params.toArray());
	}

	public LeaseCheckResponse checkAndAcquireLease(LeaseCheckRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		String agentId = validateAgentId(request.agentId());
		String normRepo = normalizeRepoPath(request.repoPath());
		String displayFile = normalizeFilePath(normRepo, request.filePath());
		if (request.startLine() == null || request.endLine() == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "startLine and endLine are required");
		}
		int startLine = request.startLine();
		int endLine = request.endLine();
		if (startLine < 1 || endLine < startLine) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid line range: require 1 <= startLine <= endLine"
			);
		}

		requireActiveAgent(agentId);

		LeaseKey key = new LeaseKey(normRepo, normalizeFileKey(normRepo, displayFile));
		lock.writeLock().lock();
		try {
			List<LeaseRecord> bucket = leasesByFile.getOrDefault(key, List.of());
			for (LeaseRecord existing : bucket) {
				if (!existing.agentId().equals(agentId)
						&& overlaps(startLine, endLine, existing.startLine(), existing.endLine(), lineBuffer)) {
					return LeaseCheckResponse.conflict(
							existing,
							agentId,
							new LineRange(startLine, endLine).format(),
							normRepo,
							existing.filePath()
					);
				}
			}

			LeaseRecord acquired = transactionTemplate.execute(status -> {
				String now = Instant.now().toString();
				List<LeaseRecord> mutableBucket = new ArrayList<>(leasesByFile.getOrDefault(key, List.of()));

				int mergedStart = startLine;
				int mergedEnd = endLine;
				String existingAcquiredAt = null;
				List<LeaseRecord> remaining = new ArrayList<>();
				List<String> toDeleteIds = new ArrayList<>();

				for (LeaseRecord existing : mutableBucket) {
					if (existing.agentId().equals(agentId)
							&& overlaps(startLine, endLine, existing.startLine(), existing.endLine(), 0)) {
						mergedStart = Math.min(mergedStart, existing.startLine());
						mergedEnd = Math.max(mergedEnd, existing.endLine());
						if (existingAcquiredAt == null || existing.acquiredAt().compareTo(existingAcquiredAt) < 0) {
							existingAcquiredAt = existing.acquiredAt();
						}
						toDeleteIds.add(existing.leaseId());
					} else {
						remaining.add(existing);
					}
				}

				for (String oldId : toDeleteIds) {
					jdbcTemplate.update("DELETE FROM leases WHERE lease_id = ?", oldId);
				}

				LeaseRecord newLease = new LeaseRecord(
						UUID.randomUUID().toString(),
						agentId,
						normRepo,
						displayFile,
						mergedStart,
						mergedEnd,
						existingAcquiredAt != null ? existingAcquiredAt : now,
						now
				);
				insertLeaseRow(newLease, null);
				remaining.add(newLease);
				leasesByFile.put(key, remaining);
				return newLease;
			});

			emitLeaseAcquired(acquired);
			return LeaseCheckResponse.allowed(acquired);
		} finally {
			lock.writeLock().unlock();
		}
	}

	/**
	 * Synchronizes an active agent's watched file changes with the lease registry and records
	 * any newly detected collisions with other active agents' leases.
	 */
	public SyncResult syncAgentWatchedChanges(String agentId, String repoPath, List<ParsedFileChange> changes) {
		validateAgentId(agentId);
		String normRepo = normalizeRepoPath(repoPath);

		Map<LeaseKey, DisplayFileChange> changesByKey = new LinkedHashMap<>();
		for (ParsedFileChange change : changes) {
			String displayFile = normalizeFilePath(normRepo, change.filePath());
			LeaseKey key = new LeaseKey(normRepo, normalizeFileKey(normRepo, displayFile));
			changesByKey.put(key, new DisplayFileChange(displayFile, change));
		}

		List<LeaseRecord> newlyAcquired = new ArrayList<>();
		List<ConflictRecord> newlyDetected = new ArrayList<>();

		lock.writeLock().lock();
		try {
			if (!isAgentActive(agentId)) {
				return new SyncResult(List.of(), List.of());
			}

			Set<LeaseKey> previousKeys = watchedKeysByAgent.getOrDefault(agentId, Set.of());
			Set<LeaseKey> currentKeys = changesByKey.keySet();

			transactionTemplate.executeWithoutResult(status -> {
				for (LeaseKey prevKey : previousKeys) {
					if (!currentKeys.contains(prevKey)) {
						removeAgentLeasesForKey(agentId, prevKey);
						diffSnippets.remove(new AgentFileKey(agentId, prevKey));
					}
				}

				for (Map.Entry<LeaseKey, DisplayFileChange> entry : changesByKey.entrySet()) {
					LeaseKey key = entry.getKey();
					String displayFile = entry.getValue().displayFile();
					ParsedFileChange change = entry.getValue().change();

					removeAgentLeasesForKey(agentId, key);
					diffSnippets.put(new AgentFileKey(agentId, key), change.diffSnippet());

					List<LeaseRecord> otherLeases = List.copyOf(leasesByFile.getOrDefault(key, List.of()));
					String now = Instant.now().toString();
					List<LeaseRecord> granted = new ArrayList<>();

					for (LineRange range : change.ranges()) {
						List<LeaseRecord> overlappingOwners = new ArrayList<>();
						for (LeaseRecord other : otherLeases) {
							if (!other.agentId().equals(agentId)
									&& overlaps(range.startLine(), range.endLine(), other.startLine(), other.endLine(), lineBuffer)) {
								overlappingOwners.add(other);
							}
						}

						if (!overlappingOwners.isEmpty()) {
							for (LeaseRecord owner : overlappingOwners) {
								String ownerRange = new LineRange(owner.startLine(), owner.endLine()).format();
								String collidingRange = range.format();
								String ownerDiff = diffSnippets.get(new AgentFileKey(owner.agentId(), key));
								ConflictRecord created = recordConflictIfAbsent(
										key.repoPath(),
										owner.filePath(),
										null,
										null,
										"LINE_HUNK",
										"HIGH",
										owner.agentId(),
										agentId,
										ownerRange,
										collidingRange,
										ownerDiff,
										change.diffSnippet(),
										now
								);
								if (created != null) {
									newlyDetected.add(created);
								}
							}
						} else {
							LeaseRecord lease = new LeaseRecord(
									UUID.randomUUID().toString(),
									agentId,
									key.repoPath(),
									displayFile,
									range.startLine(),
									range.endLine(),
									now,
									now
							);
							insertLeaseRow(lease, change.diffSnippet());
							granted.add(lease);
							newlyAcquired.add(lease);
						}
					}

					if (!granted.isEmpty()) {
						leasesByFile.compute(key, (ignored, existing) -> {
							List<LeaseRecord> updated = existing != null ? new ArrayList<>(existing) : new ArrayList<>();
							updated.addAll(granted);
							return updated;
						});
					}
				}
			});

			watchedKeysByAgent.put(agentId, Set.copyOf(currentKeys));
		} finally {
			lock.writeLock().unlock();
		}

		for (LeaseRecord lease : newlyAcquired) {
			emitLeaseAcquired(lease);
		}
		return new SyncResult(List.copyOf(newlyAcquired), List.copyOf(newlyDetected));
	}

	public boolean hasLeaseForFile(String agentId, String repoPath, String filePath) {
		String normRepo = normalizeRepoPath(repoPath);
		String fileKey = normalizeFileKey(normRepo, filePath);
		LeaseKey key = new LeaseKey(normRepo, fileKey);
		lock.readLock().lock();
		try {
			return leasesByFile.getOrDefault(key, List.of()).stream()
					.anyMatch(lease -> lease.agentId().equals(agentId));
		} finally {
			lock.readLock().unlock();
		}
	}

	public List<ConflictRecord> recordSemanticCollisions(List<SemanticCollision> collisions) {
		if (collisions == null || collisions.isEmpty()) {
			return List.of();
		}
		List<ConflictRecord> newlyCreated = new ArrayList<>();
		lock.writeLock().lock();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				String now = Instant.now().toString();
				for (SemanticCollision collision : collisions) {
					ConflictRecord record = recordConflictIfAbsent(
							collision.repoPath(),
							collision.filePath(),
							collision.relatedFilePath(),
							collision.symbolName(),
							collision.conflictType().name(),
							collision.severity(),
							collision.ownerAgentId(),
							collision.collidingAgentId(),
							collision.ownerRange(),
							collision.collidingRange(),
							collision.ownerDiff(),
							collision.collidingDiff(),
							now
					);
					if (record != null) {
						newlyCreated.add(record);
					}
				}
			});
		} finally {
			lock.writeLock().unlock();
		}
		return List.copyOf(newlyCreated);
	}

	public ConflictRecord getConflict(String conflictId) {
		if (conflictId == null || conflictId.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "conflictId is required");
		}
		List<ConflictRecord> found = jdbcTemplate.query(
				"""
				SELECT conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
				       owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at,
				       conflict_type, symbol_name, related_file_path, severity
				FROM conflicts
				WHERE conflict_id = ?
				""",
				LeaseRegistry::mapConflictRow,
				conflictId.trim()
		);
		if (found.isEmpty()) {
			throw new WorktreeException(HttpStatus.NOT_FOUND, "Conflict not found: " + conflictId);
		}
		return found.getFirst();
	}

	public ConflictRecord markConflictResolved(String conflictId) {
		String resolvedAt = Instant.now().toString();
		int updated = jdbcTemplate.update(
				"UPDATE conflicts SET status = 'RESOLVED', resolved_at = ? WHERE conflict_id = ? AND status = 'OPEN'",
				resolvedAt,
				conflictId
		);
		if (updated == 0) {
			ConflictRecord current = getConflict(conflictId);
			if ("RESOLVED".equals(current.status())) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Conflict already resolved: " + conflictId);
			}
		}
		return getConflict(conflictId);
	}

	/**
	 * Persists a suppression fingerprint for a {@code MARK_RESOLVED} resolution so unchanged
	 * edits remain suppressed across server restarts and poll order permutations.
	 */
	public void suppressResolvedConflict(ConflictRecord conflict) {
		if (conflict == null) {
			return;
		}
		String normRepo = normalizeRepoPath(conflict.repoPath());
		String displayFile = normalizeFilePath(normRepo, conflict.filePath());
		String displayRelated = conflict.relatedFilePath() != null && !conflict.relatedFilePath().isBlank()
				? normalizeFilePath(normRepo, conflict.relatedFilePath())
				: null;
		String fingerprint = computeSuppressionFingerprint(
				normRepo,
				displayFile,
				displayRelated,
				conflict.symbolName(),
				conflict.conflictType(),
				conflict.ownerAgentId(),
				conflict.collidingAgentId(),
				conflict.ownerDiff(),
				conflict.collidingDiff()
		);
		String suppressionId = UUID.randomUUID().toString();
		String createdAt = Instant.now().toString();

		lock.writeLock().lock();
		try {
			boolean alreadyPresent = resolvedSuppressions.values().stream()
					.anyMatch(e -> e.fingerprint().equals(fingerprint));
			if (alreadyPresent) {
				return;
			}
			jdbcTemplate.update(
					"""
					INSERT INTO resolved_suppressions (
						suppression_id, repo_path, file_path, related_file_path, symbol_name,
						conflict_type, owner_agent_id, colliding_agent_id, fingerprint, created_at
					) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					""",
					suppressionId,
					normRepo,
					displayFile,
					displayRelated,
					conflict.symbolName(),
					conflict.conflictType(),
					conflict.ownerAgentId(),
					conflict.collidingAgentId(),
					fingerprint,
					createdAt
			);
			resolvedSuppressions.put(
					suppressionId,
					new SuppressionEntry(
							suppressionId,
							normRepo,
							conflict.ownerAgentId(),
							conflict.collidingAgentId(),
							fingerprint
					)
			);
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void clearResolvedSuppressions(String repoPath, List<String> agentIds) {
		String normRepo = repoPath != null && !repoPath.isBlank() ? normalizeRepoPath(repoPath) : null;
		Set<String> targetAgents = agentIds != null ? new HashSet<>(agentIds) : Set.of();

		lock.writeLock().lock();
		try {
			resolvedSuppressions.entrySet().removeIf(entry -> {
				SuppressionEntry value = entry.getValue();
				boolean matchesRepo = normRepo != null && value.repoPath().equals(normRepo);
				boolean matchesAgent = targetAgents.contains(value.ownerAgentId())
						|| targetAgents.contains(value.collidingAgentId());
				return matchesRepo || matchesAgent;
			});
			if (normRepo != null) {
				jdbcTemplate.update("DELETE FROM resolved_suppressions WHERE repo_path = ?", normRepo);
			}
			for (String agentId : targetAgents) {
				jdbcTemplate.update(
						"DELETE FROM resolved_suppressions WHERE owner_agent_id = ? OR colliding_agent_id = ?",
						agentId,
						agentId
				);
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void releaseAgentFileLeases(String agentId, String repoPath, String filePath) {
		String normRepo = normalizeRepoPath(repoPath);
		String fileKey = normalizeFileKey(normRepo, filePath);
		LeaseKey key = new LeaseKey(normRepo, fileKey);
		lock.writeLock().lock();
		try {
			transactionTemplate.executeWithoutResult(status -> removeAgentLeasesForKey(agentId, key));
			diffSnippets.remove(new AgentFileKey(agentId, key));
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void transferFileLease(
			String repoPath,
			String filePath,
			String fromAgentId,
			String toAgentId,
			String rangeText
	) {
		String normRepo = normalizeRepoPath(repoPath);
		String displayFile = normalizeFilePath(normRepo, filePath);
		LeaseKey key = new LeaseKey(normRepo, normalizeFileKey(normRepo, displayFile));
		LineRange parsedRange = parseRangeText(rangeText);

		lock.writeLock().lock();
		try {
			LeaseRecord transferred = transactionTemplate.execute(status -> {
				removeAgentLeasesForKey(fromAgentId, key);
				removeAgentLeasesForKey(toAgentId, key);
				String now = Instant.now().toString();
				LeaseRecord lease = new LeaseRecord(
						UUID.randomUUID().toString(),
						toAgentId,
						normRepo,
						displayFile,
						parsedRange.startLine(),
						parsedRange.endLine(),
						now,
						now
				);
				insertLeaseRow(lease, null);
				leasesByFile.compute(key, (ignored, existing) -> {
					List<LeaseRecord> list = existing != null ? new ArrayList<>(existing) : new ArrayList<>();
					list.add(lease);
					return list;
				});
				return lease;
			});
			emitLeaseAcquired(transferred);
		} finally {
			lock.writeLock().unlock();
		}
	}

	/**
	 * Purges all in-memory and persisted leases held by {@code agentId}.
	 */
	public void releaseAgentLeases(String agentId) {
		lock.writeLock().lock();
		try {
			List<LeaseKey> emptyBuckets = new ArrayList<>();
			for (Map.Entry<LeaseKey, List<LeaseRecord>> entry : leasesByFile.entrySet()) {
				List<LeaseRecord> filtered = entry.getValue().stream()
						.filter(lease -> !lease.agentId().equals(agentId))
						.toList();
				if (filtered.isEmpty()) {
					emptyBuckets.add(entry.getKey());
				} else if (filtered.size() != entry.getValue().size()) {
					entry.setValue(new ArrayList<>(filtered));
				}
			}
			for (LeaseKey empty : emptyBuckets) {
				leasesByFile.remove(empty);
			}
			diffSnippets.keySet().removeIf(k -> k.agentId().equals(agentId));
			watchedKeysByAgent.remove(agentId);
			resolvedSuppressions.entrySet().removeIf(e ->
					e.getValue().ownerAgentId().equals(agentId)
							|| e.getValue().collidingAgentId().equals(agentId));
			jdbcTemplate.update("DELETE FROM leases WHERE agent_id = ?", agentId);
			jdbcTemplate.update(
					"DELETE FROM resolved_suppressions WHERE owner_agent_id = ? OR colliding_agent_id = ?",
					agentId,
					agentId
			);
		} finally {
			lock.writeLock().unlock();
		}
	}

	public static boolean overlaps(int startA, int endA, int startB, int endB, int buffer) {
		long safeBuffer = Math.max(0, buffer);
		return (long) startA <= (long) endB + safeBuffer
				&& (long) startB <= (long) endA + safeBuffer;
	}

	public static String normalizeRepoPath(String rawRepoPath) {
		if (rawRepoPath == null || rawRepoPath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath is required");
		}
		String trimmed = rawRepoPath.trim();
		String slashTrimmed = trimmed.replace('\\', '/');
		String normalized;
		if (!IS_WINDOWS && WINDOWS_DRIVE_PATTERN.matcher(slashTrimmed).matches()) {
			normalized = normalizeLogicalDrivePath(slashTrimmed);
		} else {
			try {
				Path path = Path.of(trimmed);
				if (Files.exists(path)) {
					path = path.toRealPath();
				} else {
					path = path.toAbsolutePath().normalize();
				}
				normalized = path.toString().replace('\\', '/');
			} catch (InvalidPathException | IOException ex) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid repoPath: " + rawRepoPath, ex);
			}
		}

		normalized = stripTrailingSlashes(normalized);
		if (shouldLowercasePath(normalized)) {
			normalized = normalized.toLowerCase(Locale.ROOT);
		}
		return normalized;
	}

	public static String normalizeFilePath(String normalizedRepoPath, String rawFilePath) {
		if (rawFilePath == null || rawFilePath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath is required");
		}
		for (int i = 0; i < rawFilePath.length(); i++) {
			if (Character.isISOControl(rawFilePath.charAt(i))) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath contains invalid control characters");
			}
		}

		String candidate = rawFilePath.trim().replace('\\', '/');
		while (candidate.startsWith("./")) {
			candidate = candidate.substring(2);
		}

		if (WINDOWS_DRIVE_PREFIX_PATTERN.matcher(candidate).matches()
				&& !WINDOWS_DRIVE_PATTERN.matcher(candidate).matches()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Drive-relative filePath is not allowed: " + rawFilePath);
		}

		boolean looksAbsolute = candidate.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(candidate).matches();
		if (looksAbsolute) {
			String absNormalized;
			if (!IS_WINDOWS && WINDOWS_DRIVE_PATTERN.matcher(candidate).matches()) {
				absNormalized = normalizeLogicalDrivePath(candidate);
			} else {
				try {
					absNormalized = Path.of(candidate).toAbsolutePath().normalize().toString().replace('\\', '/');
				} catch (InvalidPathException ex) {
					throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid filePath: " + rawFilePath, ex);
				}
			}
			absNormalized = stripTrailingSlashes(absNormalized);
			String absKey = shouldLowercasePath(absNormalized) ? absNormalized.toLowerCase(Locale.ROOT) : absNormalized;
			if (absKey.equals(normalizedRepoPath)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath must point to a file, not repository root");
			}
			String repoPrefix = normalizedRepoPath.endsWith("/") ? normalizedRepoPath : normalizedRepoPath + "/";
			if (absKey.startsWith(repoPrefix)) {
				candidate = absNormalized.substring(repoPrefix.length());
			} else {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						"filePath must reside within repository root: " + rawFilePath
				);
			}
		}

		List<String> cleanSegments = new ArrayList<>();
		for (String segment : candidate.split("/")) {
			if (segment.isEmpty() || ".".equals(segment)) {
				continue;
			}
			if ("..".equals(segment)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath must not contain '..' traversal");
			}
			cleanSegments.add(segment);
		}
		if (cleanSegments.isEmpty()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath is required");
		}

		return String.join("/", cleanSegments);
	}

	/**
	 * Returns a comparison/map key for {@code rawFilePath}, lowercased on Windows while
	 * {@link #normalizeFilePath(String, String)} preserves the original display casing.
	 */
	public static String normalizeFileKey(String normalizedRepoPath, String rawFilePath) {
		String displayPath = normalizeFilePath(normalizedRepoPath, rawFilePath);
		if (isCaseInsensitivePath(normalizedRepoPath) || isCaseInsensitivePath(displayPath)) {
			return displayPath.toLowerCase(Locale.ROOT);
		}
		return displayPath;
	}

	public static boolean isCaseInsensitivePath(String path) {
		return path != null && shouldLowercasePath(path);
	}

	private void removeAgentLeasesForKey(String agentId, LeaseKey key) {
		List<LeaseRecord> existing = leasesByFile.get(key);
		if (existing != null) {
			List<LeaseRecord> remaining = existing.stream()
					.filter(lease -> !lease.agentId().equals(agentId))
					.toList();
			if (remaining.isEmpty()) {
				leasesByFile.remove(key);
			} else {
				leasesByFile.put(key, new ArrayList<>(remaining));
			}
		}
		if (isCaseInsensitivePath(key.repoPath())) {
			jdbcTemplate.update(
					"DELETE FROM leases WHERE agent_id = ? AND repo_path = ? AND LOWER(file_path) = ?",
					agentId,
					key.repoPath(),
					key.filePath().toLowerCase(Locale.ROOT)
			);
		} else {
			jdbcTemplate.update(
					"DELETE FROM leases WHERE agent_id = ? AND repo_path = ? AND file_path = ?",
					agentId,
					key.repoPath(),
					key.filePath()
			);
		}
	}

	private void insertLeaseRow(LeaseRecord lease, String diffSnippet) {
		jdbcTemplate.update(
				"""
				INSERT INTO leases (lease_id, agent_id, repo_path, file_path, start_line, end_line, acquired_at, updated_at, diff_snippet)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
				""",
				lease.leaseId(),
				lease.agentId(),
				lease.repoPath(),
				lease.filePath(),
				lease.startLine(),
				lease.endLine(),
				lease.acquiredAt(),
				lease.updatedAt(),
				diffSnippet
		);
	}

	private ConflictRecord recordConflictIfAbsent(
			String repoPath,
			String filePath,
			String relatedFilePath,
			String symbolName,
			String conflictType,
			String severity,
			String ownerAgentId,
			String collidingAgentId,
			String ownerRange,
			String collidingRange,
			String ownerDiff,
			String collidingDiff,
			String detectedAt
	) {
		String fileCondition = isCaseInsensitivePath(repoPath)
				? "LOWER(file_path) = LOWER(?) AND COALESCE(LOWER(related_file_path), '') = COALESCE(LOWER(?), '')"
				: "file_path = ? AND COALESCE(related_file_path, '') = COALESCE(?, '')";
		Integer existingOpen = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM conflicts\n"
						+ "WHERE repo_path = ? AND " + fileCondition + "\n"
						+ "  AND COALESCE(symbol_name, '') = COALESCE(?, '')\n"
						+ "  AND conflict_type = ?\n"
						+ "  AND status = 'OPEN'\n"
						+ "  AND ((owner_agent_id = ? AND colliding_agent_id = ? AND owner_range = ? AND colliding_range = ?)\n"
						+ "       OR (owner_agent_id = ? AND colliding_agent_id = ?))\n",
				Integer.class,
				repoPath,
				filePath,
				relatedFilePath,
				symbolName,
				conflictType,
				ownerAgentId,
				collidingAgentId,
				ownerRange,
				collidingRange,
				collidingAgentId,
				ownerAgentId
		);
		if (existingOpen != null && existingOpen > 0) {
			return null;
		}

		String candidateFingerprint = computeSuppressionFingerprint(
				repoPath,
				filePath,
				relatedFilePath,
				symbolName,
				conflictType,
				ownerAgentId,
				collidingAgentId,
				ownerDiff,
				collidingDiff
		);
		if (hasSuppression(repoPath, conflictType, candidateFingerprint)) {
			return null;
		}
		if ("SAME_SYMBOL".equals(conflictType) && (relatedFilePath == null || relatedFilePath.isBlank())) {
			String subsumedLineHunkFingerprint = computeSuppressionFingerprint(
					repoPath,
					filePath,
					null,
					null,
					"LINE_HUNK",
					ownerAgentId,
					collidingAgentId,
					ownerDiff,
					collidingDiff
			);
			if (hasSuppression(repoPath, "LINE_HUNK", subsumedLineHunkFingerprint)) {
				return null;
			}
		}

		Integer suppressedByResolved = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM conflicts\n"
						+ "WHERE repo_path = ? AND " + fileCondition + "\n"
						+ "  AND COALESCE(symbol_name, '') = COALESCE(?, '')\n"
						+ "  AND conflict_type = ?\n"
						+ "  AND owner_agent_id = ? AND colliding_agent_id = ?\n"
						+ "  AND status = 'RESOLVED'\n"
						+ "  AND COALESCE(owner_diff, '') = COALESCE(?, '')\n"
						+ "  AND COALESCE(colliding_diff, '') = COALESCE(?, '')\n",
				Integer.class,
				repoPath,
				filePath,
				relatedFilePath,
				symbolName,
				conflictType,
				ownerAgentId,
				collidingAgentId,
				ownerDiff,
				collidingDiff
		);
		if (suppressedByResolved != null && suppressedByResolved > 0) {
			return null;
		}

		String conflictId = UUID.randomUUID().toString();
		jdbcTemplate.update(
				"""
				INSERT INTO conflicts (
					conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
					owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at,
					conflict_type, symbol_name, related_file_path, severity
				) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, NULL, ?, ?, ?, ?)
				""",
				conflictId,
				repoPath,
				filePath,
				ownerAgentId,
				collidingAgentId,
				ownerRange,
				collidingRange,
				ownerDiff,
				collidingDiff,
				detectedAt,
				conflictType,
				symbolName,
				relatedFilePath,
				severity
		);

		return new ConflictRecord(
				conflictId,
				repoPath,
				filePath,
				ownerAgentId,
				collidingAgentId,
				ownerRange,
				collidingRange,
				ownerDiff,
				collidingDiff,
				"OPEN",
				detectedAt,
				null,
				conflictType,
				symbolName,
				relatedFilePath,
				severity
		);
	}

	private void emitLeaseAcquired(LeaseRecord lease) {
		if (eventBus == null || lease == null) {
			return;
		}
		eventBus.emit(
				ArbiterEventType.LEASE_ACQUIRED,
				lease.agentId(),
				null,
				lease.repoPath(),
				lease.filePath(),
				"Lease acquired by " + lease.agentId() + " on " + lease.filePath()
						+ " [" + new LineRange(lease.startLine(), lease.endLine()).format() + "]",
				null,
				Map.of(
						"leaseId", lease.leaseId(),
						"startLine", lease.startLine(),
						"endLine", lease.endLine()
				)
		);
	}

	private static LineRange parseRangeText(String rangeText) {
		if (rangeText == null || rangeText.isBlank()) {
			return LineRange.fullFile();
		}
		String trimmed = rangeText.trim();
		if ("1-MAX".equals(trimmed)) {
			return LineRange.fullFile();
		}
		int dash = trimmed.indexOf('-');
		if (dash < 0) {
			int line = Integer.parseInt(trimmed);
			return new LineRange(line, line);
		}
		int start = Integer.parseInt(trimmed.substring(0, dash));
		String endPart = trimmed.substring(dash + 1);
		int end = "MAX".equals(endPart) ? Integer.MAX_VALUE : Integer.parseInt(endPart);
		return new LineRange(start, end);
	}

	private void requireActiveAgent(String agentId) {
		List<String> statuses = jdbcTemplate.query(
				"SELECT status FROM agents WHERE agent_id = ?",
				(rs, rowNum) -> rs.getString("status"),
				agentId
		);
		if (statuses.isEmpty()) {
			throw new WorktreeException(HttpStatus.NOT_FOUND, "Agent not found: " + agentId);
		}
		if (!"ACTIVE".equals(statuses.getFirst())) {
			throw new WorktreeException(HttpStatus.CONFLICT, "Agent is not ACTIVE: " + agentId);
		}
	}

	private boolean isAgentActive(String agentId) {
		List<String> statuses = jdbcTemplate.query(
				"SELECT status FROM agents WHERE agent_id = ?",
				(rs, rowNum) -> rs.getString("status"),
				agentId
		);
		return !statuses.isEmpty() && "ACTIVE".equals(statuses.getFirst());
	}

	private static String validateAgentId(String agentId) {
		if (agentId == null || !AGENT_ID_PATTERN.matcher(agentId).matches()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid agentId: must match ^[a-zA-Z0-9_-]{1,40}$"
			);
		}
		return agentId;
	}

	private static boolean shouldLowercasePath(String path) {
		return IS_WINDOWS || WINDOWS_DRIVE_PATTERN.matcher(path).matches();
	}

	static String normalizeLogicalDrivePath(String slashPath) {
		String drive = slashPath.substring(0, 2);
		String remainder = slashPath.length() > 3 ? slashPath.substring(3) : "";
		List<String> segments = new ArrayList<>();
		for (String segment : remainder.split("/")) {
			if (segment.isEmpty() || ".".equals(segment)) {
				continue;
			}
			if ("..".equals(segment)) {
				if (!segments.isEmpty()) {
					segments.removeLast();
				}
				continue;
			}
			segments.add(segment);
		}
		return segments.isEmpty() ? drive + "/" : drive + "/" + String.join("/", segments);
	}

	private static String stripTrailingSlashes(String path) {
		String result = path;
		while (result.length() > 1 && result.endsWith("/")) {
			if (result.length() == 3 && result.charAt(1) == ':') {
				break;
			}
			result = result.substring(0, result.length() - 1);
		}
		return result;
	}

	private static LeaseRecord mapLeaseRow(ResultSet rs, int rowNum) throws SQLException {
		return new LeaseRecord(
				rs.getString("lease_id"),
				rs.getString("agent_id"),
				rs.getString("repo_path"),
				rs.getString("file_path"),
				rs.getInt("start_line"),
				rs.getInt("end_line"),
				rs.getString("acquired_at"),
				rs.getString("updated_at")
		);
	}

	private static ConflictRecord mapConflictRow(ResultSet rs, int rowNum) throws SQLException {
		return new ConflictRecord(
				rs.getString("conflict_id"),
				rs.getString("repo_path"),
				rs.getString("file_path"),
				rs.getString("owner_agent_id"),
				rs.getString("colliding_agent_id"),
				rs.getString("owner_range"),
				rs.getString("colliding_range"),
				rs.getString("owner_diff"),
				rs.getString("colliding_diff"),
				rs.getString("status"),
				rs.getString("detected_at"),
				rs.getString("resolved_at"),
				rs.getString("conflict_type"),
				rs.getString("symbol_name"),
				rs.getString("related_file_path"),
				rs.getString("severity")
		);
	}

	public record LeaseKey(String repoPath, String filePath) {
	}

	public record SyncResult(List<LeaseRecord> newlyAcquired, List<ConflictRecord> newlyDetectedConflicts) {
	}

	private boolean hasSuppression(String repoPath, String conflictType, String candidateFingerprint) {
		boolean suppressedInMemory = resolvedSuppressions.values().stream()
				.anyMatch(e -> e.fingerprint().equals(candidateFingerprint));
		if (suppressedInMemory) {
			return true;
		}
		Integer persistedSuppression = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM resolved_suppressions WHERE repo_path = ? AND conflict_type = ? AND fingerprint = ?",
				Integer.class,
				repoPath,
				conflictType,
				candidateFingerprint
		);
		return persistedSuppression != null && persistedSuppression > 0;
	}

	private static String computeSuppressionFingerprint(
			String repoPath,
			String filePath,
			String relatedFilePath,
			String symbolName,
			String conflictType,
			String ownerAgentId,
			String collidingAgentId,
			String ownerDiff,
			String collidingDiff
	) {
		String normRepo = normalizeRepoPath(repoPath);
		String fileKey = filePath != null && !filePath.isBlank() ? normalizeFileKey(normRepo, filePath) : "";
		String relatedKey = relatedFilePath != null && !relatedFilePath.isBlank()
				? normalizeFileKey(normRepo, relatedFilePath)
				: "";
		String sym = symbolName == null ? "" : symbolName;
		String type = conflictType == null ? "LINE_HUNK" : conflictType;

		String partyA = (ownerAgentId == null ? "" : ownerAgentId) + ":" + sha256Hex(ownerDiff == null ? "" : ownerDiff);
		String partyB = (collidingAgentId == null ? "" : collidingAgentId) + ":" + sha256Hex(collidingDiff == null ? "" : collidingDiff);
		String pair = partyA.compareTo(partyB) <= 0 ? partyA + "|" + partyB : partyB + "|" + partyA;

		return sha256Hex(normRepo + "\n" + type + "\n" + fileKey + "\n" + relatedKey + "\n" + sym + "\n" + pair);
	}

	private static String sha256Hex(String input) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 unavailable", ex);
		}
	}

	private record AgentFileKey(String agentId, LeaseKey leaseKey) {
	}

	private record DisplayFileChange(String displayFile, ParsedFileChange change) {
	}

	private record HydratedLeaseRow(LeaseRecord lease, String diffSnippet) {
	}

	private record SuppressionEntry(
			String suppressionId,
			String repoPath,
			String ownerAgentId,
			String collidingAgentId,
			String fingerprint
	) {
	}

}

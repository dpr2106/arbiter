package io.arbiter.lease;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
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
	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;
	private final int lineBuffer;

	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	private final ConcurrentHashMap<LeaseKey, List<LeaseRecord>> leasesByFile = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<AgentFileKey, String> diffSnippets = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, Set<LeaseKey>> watchedKeysByAgent = new ConcurrentHashMap<>();

	@Autowired
	public LeaseRegistry(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager,
			@Value("${arbiter.lease.line-buffer:0}") int lineBuffer
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.lineBuffer = Math.max(0, lineBuffer);
	}

	public LeaseRegistry(JdbcTemplate jdbcTemplate, int lineBuffer) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate), lineBuffer);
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
			List<LeaseRecord> rows = jdbcTemplate.query(
					"""
					SELECT l.lease_id, l.agent_id, l.repo_path, l.file_path, l.start_line, l.end_line, l.acquired_at, l.updated_at
					FROM leases l
					INNER JOIN agents a ON l.agent_id = a.agent_id
					WHERE a.status = 'ACTIVE'
					ORDER BY l.acquired_at ASC
					""",
					LeaseRegistry::mapLeaseRow
			);
			for (LeaseRecord row : rows) {
				String normRepo = normalizeRepoPath(row.repoPath());
				String normFile = normalizeFilePath(normRepo, row.filePath());
				LeaseKey key = new LeaseKey(normRepo, normFile);
				LeaseRecord normalizedRow = new LeaseRecord(
						row.leaseId(),
						row.agentId(),
						normRepo,
						normFile,
						row.startLine(),
						row.endLine(),
						row.acquiredAt(),
						row.updatedAt()
				);
				leasesByFile.computeIfAbsent(key, ignored -> new ArrayList<>()).add(normalizedRow);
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
		if (statusFilter != null && !statusFilter.isBlank()) {
			String normalized = statusFilter.trim().toUpperCase(Locale.ROOT);
			if (!STATUS_PATTERN.matcher(normalized).matches()) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid conflict status filter: " + statusFilter);
			}
			return jdbcTemplate.query(
					"""
					SELECT conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
					       owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at
					FROM conflicts
					WHERE status = ?
					ORDER BY detected_at DESC
					""",
					LeaseRegistry::mapConflictRow,
					normalized
			);
		}
		return jdbcTemplate.query(
				"""
				SELECT conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
				       owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at
				FROM conflicts
				ORDER BY detected_at DESC
				""",
				LeaseRegistry::mapConflictRow
		);
	}

	public LeaseCheckResponse checkAndAcquireLease(LeaseCheckRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		String agentId = validateAgentId(request.agentId());
		String normRepo = normalizeRepoPath(request.repoPath());
		String normFile = normalizeFilePath(normRepo, request.filePath());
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

		LeaseKey key = new LeaseKey(normRepo, normFile);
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
							normFile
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
						normFile,
						mergedStart,
						mergedEnd,
						existingAcquiredAt != null ? existingAcquiredAt : now,
						now
				);
				insertLeaseRow(newLease);
				remaining.add(newLease);
				leasesByFile.put(key, remaining);
				return newLease;
			});

			return LeaseCheckResponse.allowed(acquired);
		} finally {
			lock.writeLock().unlock();
		}
	}

	/**
	 * Synchronizes an active agent's watched file changes with the lease registry and records
	 * any collisions with other active agents' leases.
	 */
	public void syncAgentWatchedChanges(String agentId, String repoPath, List<ParsedFileChange> changes) {
		validateAgentId(agentId);
		String normRepo = normalizeRepoPath(repoPath);

		Map<LeaseKey, ParsedFileChange> changesByKey = new LinkedHashMap<>();
		for (ParsedFileChange change : changes) {
			String normFile = normalizeFilePath(normRepo, change.filePath());
			changesByKey.put(new LeaseKey(normRepo, normFile), change);
		}

		lock.writeLock().lock();
		try {
			if (!isAgentActive(agentId)) {
				return;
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

				for (Map.Entry<LeaseKey, ParsedFileChange> entry : changesByKey.entrySet()) {
					LeaseKey key = entry.getKey();
					ParsedFileChange change = entry.getValue();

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
								recordConflictIfAbsent(
										key.repoPath(),
										key.filePath(),
										owner.agentId(),
										agentId,
										ownerRange,
										collidingRange,
										ownerDiff,
										change.diffSnippet(),
										now
								);
							}
						} else {
							LeaseRecord lease = new LeaseRecord(
									UUID.randomUUID().toString(),
									agentId,
									key.repoPath(),
									key.filePath(),
									range.startLine(),
									range.endLine(),
									now,
									now
							);
							insertLeaseRow(lease);
							granted.add(lease);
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
			jdbcTemplate.update("DELETE FROM leases WHERE agent_id = ?", agentId);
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
		String normalized;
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

		boolean looksAbsolute = candidate.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(candidate).matches();
		if (looksAbsolute) {
			String absNormalized;
			try {
				absNormalized = Path.of(candidate).toAbsolutePath().normalize().toString().replace('\\', '/');
			} catch (InvalidPathException ex) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid filePath: " + rawFilePath, ex);
			}
			absNormalized = stripTrailingSlashes(absNormalized);
			if (shouldLowercasePath(absNormalized)) {
				absNormalized = absNormalized.toLowerCase(Locale.ROOT);
			}
			if (absNormalized.equals(normalizedRepoPath)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "filePath must point to a file, not repository root");
			}
			String repoPrefix = normalizedRepoPath.endsWith("/") ? normalizedRepoPath : normalizedRepoPath + "/";
			if (absNormalized.startsWith(repoPrefix)) {
				candidate = absNormalized.substring(repoPrefix.length());
			} else {
				candidate = absNormalized;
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

		String joined = String.join("/", cleanSegments);
		if (shouldLowercasePath(normalizedRepoPath) || shouldLowercasePath(joined)) {
			joined = joined.toLowerCase(Locale.ROOT);
		}
		return joined;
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
		jdbcTemplate.update(
				"DELETE FROM leases WHERE agent_id = ? AND repo_path = ? AND file_path = ?",
				agentId,
				key.repoPath(),
				key.filePath()
		);
	}

	private void insertLeaseRow(LeaseRecord lease) {
		jdbcTemplate.update(
				"""
				INSERT INTO leases (lease_id, agent_id, repo_path, file_path, start_line, end_line, acquired_at, updated_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?)
				""",
				lease.leaseId(),
				lease.agentId(),
				lease.repoPath(),
				lease.filePath(),
				lease.startLine(),
				lease.endLine(),
				lease.acquiredAt(),
				lease.updatedAt()
		);
	}

	private void recordConflictIfAbsent(
			String repoPath,
			String filePath,
			String ownerAgentId,
			String collidingAgentId,
			String ownerRange,
			String collidingRange,
			String ownerDiff,
			String collidingDiff,
			String detectedAt
	) {
		Integer existingOpen = jdbcTemplate.queryForObject(
				"""
				SELECT COUNT(*) FROM conflicts
				WHERE repo_path = ? AND file_path = ? AND owner_agent_id = ? AND colliding_agent_id = ?
				  AND owner_range = ? AND colliding_range = ? AND status = 'OPEN'
				""",
				Integer.class,
				repoPath,
				filePath,
				ownerAgentId,
				collidingAgentId,
				ownerRange,
				collidingRange
		);
		if (existingOpen != null && existingOpen > 0) {
			return;
		}
		jdbcTemplate.update(
				"""
				INSERT INTO conflicts (
					conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
					owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at
				) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, NULL)
				""",
				UUID.randomUUID().toString(),
				repoPath,
				filePath,
				ownerAgentId,
				collidingAgentId,
				ownerRange,
				collidingRange,
				ownerDiff,
				collidingDiff,
				detectedAt
		);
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
				rs.getString("resolved_at")
		);
	}

	public record LeaseKey(String repoPath, String filePath) {
	}

	private record AgentFileKey(String agentId, LeaseKey leaseKey) {
	}

}

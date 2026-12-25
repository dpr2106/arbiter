package io.arbiter.policy;

import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.AgentRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tracks per-agent, per-file edit content hashes in SQLite ({@code agent_edit_history}) and a
 * sliding time window to detect {@code A -> B -> A} oscillation cycles and rapid file thrashing.
 */
@Service
@Order(130)
public class EditLoopBreaker implements ApplicationRunner {

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;

	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	private final Map<FileScopeKey, Deque<EditEntry>> windowByFile = new HashMap<>();
	private final Map<FileScopeKey, String> lastHashByFile = new HashMap<>();

	@Autowired
	public EditLoopBreaker(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager
	) {
		this(jdbcTemplate, transactionManager, Clock.systemUTC());
	}

	public EditLoopBreaker(JdbcTemplate jdbcTemplate) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate), Clock.systemUTC());
	}

	public EditLoopBreaker(JdbcTemplate jdbcTemplate, Clock clock) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate), clock);
	}

	public EditLoopBreaker(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager,
			Clock clock
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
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
			windowByFile.clear();
			lastHashByFile.clear();

			List<EditEntry> rows = jdbcTemplate.query(
					"""
					SELECT entry_id, agent_id, repo_path, file_path, content_hash, diff_lines, recorded_at
					FROM agent_edit_history
					ORDER BY recorded_at ASC, entry_id ASC
					""",
					(rs, rowNum) -> {
						String normRepo = LeaseRegistry.normalizeRepoPath(rs.getString("repo_path"));
						String displayFile = LeaseRegistry.normalizeFilePath(normRepo, rs.getString("file_path"));
						String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);
						return new EditEntry(
								rs.getString("entry_id"),
								rs.getString("agent_id"),
								normRepo,
								fileKey,
								displayFile,
								rs.getString("content_hash"),
								rs.getInt("diff_lines"),
								Instant.parse(rs.getString("recorded_at"))
						);
					}
			);

			for (EditEntry entry : rows) {
				FileScopeKey key = new FileScopeKey(entry.repoKey(), entry.agentId(), entry.fileKey());
				windowByFile.computeIfAbsent(key, ignored -> new ArrayDeque<>()).addLast(entry);
				lastHashByFile.put(key, entry.contentHash());
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public List<PolicyFinding> evaluate(
			AgentRecord agent,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (agent == null || config == null || !config.loopBreakerEnabled()
				|| changes == null || changes.isEmpty()) {
			return List.of();
		}
		Path worktreePath = agent.worktreePath() != null && !agent.worktreePath().isBlank()
				? Path.of(agent.worktreePath())
				: null;
		return evaluate(agent.agentId(), agent.repoPath(), worktreePath, config, changes);
	}

	public List<PolicyFinding> evaluate(
			String agentId,
			String repoPath,
			Path worktreePath,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (agentId == null || agentId.isBlank() || config == null || !config.loopBreakerEnabled()
				|| changes == null || changes.isEmpty()) {
			return List.of();
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		List<PolicyFinding> findings = new ArrayList<>();

		for (ParsedFileChange change : changes) {
			if (change == null || change.filePath() == null) {
				continue;
			}
			String displayFile = LeaseRegistry.normalizeFilePath(normRepo, change.filePath());
			String contentHash = computeFileContentHash(worktreePath, displayFile, change.diffSnippet());
			int diffLines = PathAndBudgetPolicyEvaluator.countChangedLines(change, worktreePath, displayFile);
			recordAndEvaluate(agentId, normRepo, displayFile, contentHash, diffLines, config)
					.ifPresent(findings::add);
		}
		return List.copyOf(findings);
	}

	/**
	 * Records a file state observation if {@code contentHash} differs from the agent's most recent
	 * recorded hash for that file, and evaluates oscillation and rapid-edit thresholds within
	 * {@code config.loopWindowSeconds()}.
	 */
	public Optional<PolicyFinding> recordAndEvaluate(
			String agentId,
			String repoPath,
			String filePath,
			String contentHash,
			int diffLines,
			ArbiterPolicyConfig config
	) {
		if (agentId == null || agentId.isBlank() || filePath == null || filePath.isBlank()
				|| contentHash == null || contentHash.isBlank()
				|| config == null || !config.loopBreakerEnabled()) {
			return Optional.empty();
		}

		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, filePath);
		String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);
		FileScopeKey scopeKey = new FileScopeKey(normRepo, agentId, fileKey);
		Instant now = clock.instant();
		Instant cutoff = now.minusSeconds(Math.max(1, config.loopWindowSeconds()));

		lock.writeLock().lock();
		try {
			String previousHash = lastHashByFile.get(scopeKey);
			if (contentHash.equals(previousHash)) {
				return Optional.empty();
			}

			pruneExpiredInMemory(cutoff);
			Deque<EditEntry> window = windowByFile.computeIfAbsent(scopeKey, ignored -> new ArrayDeque<>());

			EditEntry entry = new EditEntry(
					UUID.randomUUID().toString(),
					agentId,
					normRepo,
					fileKey,
					displayFile,
					contentHash,
					Math.max(0, diffLines),
					now
			);
			window.addLast(entry);
			lastHashByFile.put(scopeKey, contentHash);

			String cutoffIso = cutoff.toString();
			transactionTemplate.executeWithoutResult(status -> {
				jdbcTemplate.update("DELETE FROM agent_edit_history WHERE recorded_at < ?", cutoffIso);
				jdbcTemplate.update(
						"""
						INSERT INTO agent_edit_history (
							entry_id, agent_id, repo_path, file_path, content_hash, diff_lines, recorded_at
						) VALUES (?, ?, ?, ?, ?, ?, ?)
						""",
						entry.entryId(),
						entry.agentId(),
						entry.repoKey(),
						entry.displayFile(),
						entry.contentHash(),
						entry.diffLines(),
						entry.recordedAt().toString()
				);
			});

			int oscillations = countOscillations(window);
			if (config.maxOscillations() > 0 && oscillations >= config.maxOscillations()) {
				String severity = config.loopAction() == PolicyAction.WARN ? "MEDIUM" : "HIGH";
				String detail = "Edit oscillation loop detected on " + displayFile + ": "
						+ oscillations + " flip-flop cycles within " + config.loopWindowSeconds() + "s";
				String fp = PathAndBudgetPolicyEvaluator.fingerprint(
						PolicyRuleType.EDIT_LOOP,
						agentId,
						normRepo,
						fileKey,
						"oscillation:" + oscillations + ":" + contentHash
				);
				return Optional.of(new PolicyFinding(
						PolicyRuleType.EDIT_LOOP,
						severity,
						config.loopAction(),
						displayFile,
						detail,
						"oscillations=" + oscillations + "/" + config.maxOscillations(),
						fp
				));
			}

			if (config.maxRapidEditsSameFile() > 0 && window.size() > config.maxRapidEditsSameFile()) {
				String severity = config.loopAction() == PolicyAction.WARN ? "MEDIUM" : "HIGH";
				String detail = "Rapid edit thrashing detected on " + displayFile + ": "
						+ window.size() + " > " + config.maxRapidEditsSameFile()
						+ " transitions within " + config.loopWindowSeconds() + "s";
				String fp = PathAndBudgetPolicyEvaluator.fingerprint(
						PolicyRuleType.EDIT_LOOP,
						agentId,
						normRepo,
						fileKey,
						"rapid:" + window.size() + ":" + contentHash
				);
				return Optional.of(new PolicyFinding(
						PolicyRuleType.EDIT_LOOP,
						severity,
						config.loopAction(),
						displayFile,
						detail,
						"edits=" + window.size() + "/" + config.maxRapidEditsSameFile(),
						fp
				));
			}

			return Optional.empty();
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

	public int purgeAgentFile(String agentId, String repoPath, String filePath) {
		if (agentId == null || agentId.isBlank() || filePath == null || filePath.isBlank()) {
			return 0;
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, filePath);
		String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);
		FileScopeKey scopeKey = new FileScopeKey(normRepo, agentId, fileKey);

		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status -> {
				if (LeaseRegistry.isCaseInsensitivePath(normRepo)) {
					return jdbcTemplate.update(
							"DELETE FROM agent_edit_history WHERE agent_id = ? AND repo_path = ? AND LOWER(file_path) = ?",
							agentId,
							normRepo,
							fileKey
					);
				}
				return jdbcTemplate.update(
						"DELETE FROM agent_edit_history WHERE agent_id = ? AND repo_path = ? AND file_path = ?",
						agentId,
						normRepo,
						displayFile
				);
			});
			windowByFile.remove(scopeKey);
			lastHashByFile.remove(scopeKey);
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	private void pruneExpiredInMemory(Instant cutoff) {
		var it = windowByFile.entrySet().iterator();
		while (it.hasNext()) {
			Deque<EditEntry> deque = it.next().getValue();
			while (!deque.isEmpty() && deque.peekFirst().recordedAt().isBefore(cutoff)) {
				deque.removeFirst();
			}
			if (deque.isEmpty()) {
				it.remove();
			}
		}
	}

	public int purgeAgent(String agentId) {
		if (agentId == null || agentId.isBlank()) {
			return 0;
		}
		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status -> jdbcTemplate.update(
					"DELETE FROM agent_edit_history WHERE agent_id = ?",
					agentId
			));
			windowByFile.keySet().removeIf(key -> agentId.equals(key.agentId()));
			lastHashByFile.keySet().removeIf(key -> agentId.equals(key.agentId()));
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
					"DELETE FROM agent_edit_history WHERE repo_path = ?",
					normRepo
			));
			windowByFile.keySet().removeIf(key -> normRepo.equals(key.repoKey()));
			lastHashByFile.keySet().removeIf(key -> normRepo.equals(key.repoKey()));
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	public int purgeAll() {
		lock.writeLock().lock();
		try {
			Integer deleted = transactionTemplate.execute(status ->
					jdbcTemplate.update("DELETE FROM agent_edit_history"));
			windowByFile.clear();
			lastHashByFile.clear();
			return deleted != null ? deleted : 0;
		} finally {
			lock.writeLock().unlock();
		}
	}

	public int trackedEntryCount(String agentId) {
		lock.readLock().lock();
		try {
			int count = 0;
			for (Map.Entry<FileScopeKey, Deque<EditEntry>> entry : windowByFile.entrySet()) {
				if (agentId == null || agentId.equals(entry.getKey().agentId())) {
					count += entry.getValue().size();
				}
			}
			return count;
		} finally {
			lock.readLock().unlock();
		}
	}

	private static int countOscillations(Deque<EditEntry> window) {
		int oscillations = 0;
		Set<String> seenHashes = new HashSet<>();
		for (EditEntry entry : window) {
			if (!seenHashes.add(entry.contentHash())) {
				oscillations++;
			}
		}
		return oscillations;
	}

	private static String computeFileContentHash(Path worktreePath, String displayFile, String fallbackDiff) {
		if (worktreePath != null && displayFile != null) {
			Path target = worktreePath.resolve(displayFile);
			if (Files.isRegularFile(target)) {
				try {
					return sha256Hex(Files.readAllBytes(target));
				} catch (IOException ignored) {
				}
			}
		}
		String seed = "NO_FILE:" + (displayFile != null ? displayFile : "") + "\n"
				+ (fallbackDiff != null ? fallbackDiff : "");
		return sha256Hex(seed.getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256Hex(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 unavailable", ex);
		}
	}

	private record FileScopeKey(String repoKey, String agentId, String fileKey) {
	}

	private record EditEntry(
			String entryId,
			String agentId,
			String repoKey,
			String fileKey,
			String displayFile,
			String contentHash,
			int diffLines,
			Instant recordedAt
	) {
	}

}

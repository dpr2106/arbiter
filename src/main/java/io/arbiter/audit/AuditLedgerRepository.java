package io.arbiter.audit;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.WorktreeException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SQLite-backed SHA-256 hash-chained audit ledger.
 * Appends are serialized across JVM threads and SQLite transactions to guarantee strict
 * monotonic sequence numbers and tamper-evident {@code prevHash -> entryHash} linkage.
 */
@Repository
public class AuditLedgerRepository {

	public static final String GENESIS_HASH = "GENESIS";

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;
	private final ReentrantLock appendLock = new ReentrantLock();

	@Autowired
	public AuditLedgerRepository(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
	}

	public AuditLedgerRepository(JdbcTemplate jdbcTemplate) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate));
	}

	private static PlatformTransactionManager createTransactionManager(JdbcTemplate jdbcTemplate) {
		DataSource ds = Objects.requireNonNull(jdbcTemplate.getDataSource(), "JdbcTemplate DataSource required");
		return new DataSourceTransactionManager(ds);
	}

	public AuditEntry append(
			String repoKey,
			String agentId,
			String actor,
			AuditAction action,
			String outcome,
			String resourceRef,
			String detailsJson
	) {
		if (action == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Audit action must not be null");
		}
		String normalizedRepo = (repoKey == null || repoKey.isBlank())
				? "global"
				: LeaseRegistry.normalizeRepoPath(repoKey);
		String safeActor = (actor == null || actor.isBlank()) ? "system" : actor.trim();
		String safeOutcome = (outcome == null || outcome.isBlank()) ? "OK" : outcome.trim();
		String safeDetails = (detailsJson == null || detailsJson.isBlank()) ? "{}" : detailsJson;
		String entryId = UUID.randomUUID().toString();
		String timestamp = Instant.now().toString();

		appendLock.lock();
		try {
			return transactionTemplate.execute(status -> {
				List<HeadState> latest = jdbcTemplate.query(
						"SELECT seq_id, entry_hash FROM audit_ledger ORDER BY seq_id DESC LIMIT 1",
						(rs, rowNum) -> new HeadState(rs.getLong("seq_id"), rs.getString("entry_hash"))
				);
				long nextSeqId = latest.isEmpty() ? 1L : latest.getFirst().seqId() + 1L;
				String prevHash = latest.isEmpty() ? GENESIS_HASH : latest.getFirst().entryHash();

				String entryHash = computeEntryHash(
						nextSeqId,
						entryId,
						timestamp,
						normalizedRepo,
						agentId,
						safeActor,
						action,
						safeOutcome,
						resourceRef,
						safeDetails,
						prevHash
				);

				jdbcTemplate.update(
						"""
						INSERT INTO audit_ledger (
							seq_id, entry_id, timestamp, repo_key, agent_id, actor,
							action, outcome, resource_ref, details_json, prev_hash, entry_hash
						) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
						""",
						nextSeqId,
						entryId,
						timestamp,
						normalizedRepo,
						agentId,
						safeActor,
						action.name(),
						safeOutcome,
						resourceRef,
						safeDetails,
						prevHash,
						entryHash
				);

				return new AuditEntry(
						nextSeqId,
						entryId,
						timestamp,
						normalizedRepo,
						agentId,
						safeActor,
						action,
						safeOutcome,
						resourceRef,
						safeDetails,
						prevHash,
						entryHash
				);
			});
		} finally {
			appendLock.unlock();
		}
	}

	public List<AuditEntry> query(String repoKey, String agentId, AuditAction action, int limit) {
		int bounded = Math.max(1, Math.min(500, limit));
		StringBuilder sql = new StringBuilder("""
				SELECT seq_id, entry_id, timestamp, repo_key, agent_id, actor,
				       action, outcome, resource_ref, details_json, prev_hash, entry_hash
				FROM audit_ledger
				WHERE 1=1
				""");
		List<Object> params = new ArrayList<>();
		if (repoKey != null && !repoKey.isBlank()) {
			sql.append(" AND repo_key = ?");
			params.add(LeaseRegistry.normalizeRepoPath(repoKey));
		}
		if (agentId != null && !agentId.isBlank()) {
			sql.append(" AND agent_id = ?");
			params.add(agentId.trim());
		}
		if (action != null) {
			sql.append(" AND action = ?");
			params.add(action.name());
		}
		sql.append(" ORDER BY seq_id DESC LIMIT ?");
		params.add(bounded);
		return jdbcTemplate.query(sql.toString(), AuditLedgerRepository::mapRow, params.toArray());
	}

	public Optional<AuditEntry> findLatest() {
		List<AuditEntry> rows = jdbcTemplate.query(
				"""
				SELECT seq_id, entry_id, timestamp, repo_key, agent_id, actor,
				       action, outcome, resource_ref, details_json, prev_hash, entry_hash
				FROM audit_ledger
				ORDER BY seq_id DESC
				LIMIT 1
				""",
				AuditLedgerRepository::mapRow
		);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
	}

	public long count() {
		Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM audit_ledger", Long.class);
		return total != null ? total : 0L;
	}

	public AuditChainVerification verifyChain() {
		List<AuditEntry> all = jdbcTemplate.query(
				"""
				SELECT seq_id, entry_id, timestamp, repo_key, agent_id, actor,
				       action, outcome, resource_ref, details_json, prev_hash, entry_hash
				FROM audit_ledger
				ORDER BY seq_id ASC
				""",
				AuditLedgerRepository::mapRow
		);

		if (all.isEmpty()) {
			return new AuditChainVerification(true, 0L, 0L, GENESIS_HASH, null, null);
		}

		long total = all.size();
		long verified = 0L;
		String expectedPrev = GENESIS_HASH;
		String currentHead = GENESIS_HASH;

		for (AuditEntry row : all) {
			if (!Objects.equals(expectedPrev, row.prevHash())) {
				return new AuditChainVerification(
						false,
						total,
						verified,
						currentHead,
						row.seqId(),
						"Broken prevHash link at seqId=" + row.seqId()
								+ " (expected " + expectedPrev + ", found " + row.prevHash() + ")"
				);
			}

			String recomputed = computeEntryHash(
					row.seqId(),
					row.entryId(),
					row.timestamp(),
					row.repoKey(),
					row.agentId(),
					row.actor(),
					row.action(),
					row.outcome(),
					row.resourceRef(),
					row.detailsJson(),
					row.prevHash()
			);
			if (!Objects.equals(recomputed, row.entryHash())) {
				return new AuditChainVerification(
						false,
						total,
						verified,
						currentHead,
						row.seqId(),
						"SHA-256 hash mismatch at seqId=" + row.seqId()
								+ " (stored payload does not match entryHash)"
				);
			}

			verified++;
			expectedPrev = row.entryHash();
			currentHead = row.entryHash();
		}

		return new AuditChainVerification(true, total, verified, currentHead, null, null);
	}

	static String computeEntryHash(
			long seqId,
			String entryId,
			String timestamp,
			String repoKey,
			String agentId,
			String actor,
			AuditAction action,
			String outcome,
			String resourceRef,
			String detailsJson,
			String prevHash
	) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			updateLengthPrefixed(digest, Long.toString(seqId));
			updateLengthPrefixed(digest, entryId);
			updateLengthPrefixed(digest, timestamp);
			updateLengthPrefixed(digest, repoKey);
			updateLengthPrefixed(digest, agentId);
			updateLengthPrefixed(digest, actor);
			updateLengthPrefixed(digest, action.name());
			updateLengthPrefixed(digest, outcome);
			updateLengthPrefixed(digest, resourceRef);
			updateLengthPrefixed(digest, detailsJson);
			updateLengthPrefixed(digest, prevHash);
			return HexFormat.of().formatHex(digest.digest());
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 unavailable", ex);
		}
	}

	private static void updateLengthPrefixed(MessageDigest digest, String value) {
		if (value == null) {
			digest.update("-1|".getBytes(StandardCharsets.UTF_8));
			return;
		}
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
		digest.update(bytes);
		digest.update((byte) '|');
	}

	private static AuditEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new AuditEntry(
				rs.getLong("seq_id"),
				rs.getString("entry_id"),
				rs.getString("timestamp"),
				rs.getString("repo_key"),
				rs.getString("agent_id"),
				rs.getString("actor"),
				AuditAction.valueOf(rs.getString("action")),
				rs.getString("outcome"),
				rs.getString("resource_ref"),
				rs.getString("details_json"),
				rs.getString("prev_hash"),
				rs.getString("entry_hash")
		);
	}

	private record HeadState(long seqId, String entryHash) {
	}

}

package io.arbiter.merge;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.WorktreeException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * SQLite-backed persistence for {@link MergeQueueEntry} queue items and {@link MergeRunRecord} history.
 */
@Repository
public class MergeQueueRepository {

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;
	private final ObjectMapper objectMapper;

	@Autowired
	public MergeQueueRepository(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager,
			ObjectMapper objectMapper
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.objectMapper = objectMapper;
	}

	public MergeQueueRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate), objectMapper);
	}

	private static PlatformTransactionManager createTransactionManager(JdbcTemplate jdbcTemplate) {
		DataSource ds = Objects.requireNonNull(jdbcTemplate.getDataSource(), "JdbcTemplate DataSource required");
		return new DataSourceTransactionManager(ds);
	}

	public MergeQueueEntry enqueue(
			String repoPath,
			String agentId,
			String branchName,
			String baseBranch
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String now = Instant.now().toString();

		return transactionTemplate.execute(status -> {
			Integer activeCount = jdbcTemplate.queryForObject(
					"""
					SELECT COUNT(*) FROM merge_queue_entries
					WHERE repo_key = ? AND branch_name = ? AND status IN ('QUEUED', 'VERIFYING')
					""",
					Integer.class,
					normRepo,
					branchName
			);
			if (activeCount != null && activeCount > 0) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Branch '" + branchName + "' already has an active merge queue entry"
				);
			}

			Integer nextPos = jdbcTemplate.queryForObject(
					"""
					SELECT COALESCE(MAX(position), 0) + 1 FROM merge_queue_entries
					WHERE repo_key = ? AND base_branch = ?
					""",
					Integer.class,
					normRepo,
					baseBranch
			);
			int position = nextPos != null ? nextPos : 1;

			MergeQueueEntry entry = new MergeQueueEntry(
					UUID.randomUUID().toString(),
					normRepo,
					repoPath,
					agentId,
					branchName,
					baseBranch,
					MergeQueueStatus.QUEUED,
					position,
					null,
					null,
					null,
					now,
					now
			);

			jdbcTemplate.update(
					"""
					INSERT INTO merge_queue_entries (
						entry_id, repo_key, repo_path, agent_id, branch_name, base_branch,
						status, position, blame_reason, interacting_agent_id, error_tail,
						enqueued_at, updated_at
					) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					""",
					entry.entryId(),
					entry.repoKey(),
					entry.repoPath(),
					entry.agentId(),
					entry.branchName(),
					entry.baseBranch(),
					entry.status().name(),
					entry.position(),
					entry.blameReason(),
					entry.interactingAgentId(),
					entry.errorTail(),
					entry.enqueuedAt(),
					entry.updatedAt()
			);
			return entry;
		});
	}

	public Optional<MergeQueueEntry> findById(String entryId) {
		if (entryId == null || entryId.isBlank()) {
			return Optional.empty();
		}
		List<MergeQueueEntry> found = jdbcTemplate.query(
				"""
				SELECT entry_id, repo_key, repo_path, agent_id, branch_name, base_branch,
				       status, position, blame_reason, interacting_agent_id, error_tail,
				       enqueued_at, updated_at
				FROM merge_queue_entries
				WHERE entry_id = ?
				""",
				MergeQueueRepository::mapEntryRow,
				entryId.trim()
		);
		return found.isEmpty() ? Optional.empty() : Optional.of(found.getFirst());
	}

	public MergeQueueEntry getEntry(String entryId) {
		return findById(entryId).orElseThrow(() ->
				new WorktreeException(HttpStatus.NOT_FOUND, "Merge queue entry not found: " + entryId));
	}

	public List<MergeQueueEntry> listEntries(
			String repoPath,
			String baseBranch,
			MergeQueueStatus status
	) {
		StringBuilder sql = new StringBuilder("""
				SELECT entry_id, repo_key, repo_path, agent_id, branch_name, base_branch,
				       status, position, blame_reason, interacting_agent_id, error_tail,
				       enqueued_at, updated_at
				FROM merge_queue_entries
				WHERE 1=1
				""");
		List<Object> params = new ArrayList<>();
		if (repoPath != null && !repoPath.isBlank()) {
			sql.append(" AND repo_key = ?");
			params.add(LeaseRegistry.normalizeRepoPath(repoPath));
		}
		if (baseBranch != null && !baseBranch.isBlank()) {
			sql.append(" AND base_branch = ?");
			params.add(baseBranch.trim());
		}
		if (status != null) {
			sql.append(" AND status = ?");
			params.add(status.name());
		}
		sql.append(" ORDER BY position ASC, enqueued_at ASC");

		return jdbcTemplate.query(sql.toString(), MergeQueueRepository::mapEntryRow, params.toArray());
	}

	public List<MergeQueueEntry> listQueuedBatch(String repoPath, String baseBranch, int maxBatchSize) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		return jdbcTemplate.query(
				"""
				SELECT entry_id, repo_key, repo_path, agent_id, branch_name, base_branch,
				       status, position, blame_reason, interacting_agent_id, error_tail,
				       enqueued_at, updated_at
				FROM merge_queue_entries
				WHERE repo_key = ? AND base_branch = ? AND status = 'QUEUED'
				ORDER BY position ASC, enqueued_at ASC
				LIMIT ?
				""",
				MergeQueueRepository::mapEntryRow,
				normRepo,
				baseBranch,
				Math.max(1, maxBatchSize)
		);
	}

	public MergeQueueEntry updateStatus(
			String entryId,
			MergeQueueStatus newStatus,
			String blameReason,
			String interactingAgentId,
			String errorTail
	) {
		String now = Instant.now().toString();
		return transactionTemplate.execute(status -> {
			int updated = jdbcTemplate.update(
					"""
					UPDATE merge_queue_entries
					SET status = ?, blame_reason = ?, interacting_agent_id = ?, error_tail = ?, updated_at = ?
					WHERE entry_id = ?
					""",
					newStatus.name(),
					blameReason,
					interactingAgentId,
					errorTail,
					now,
					entryId
			);
			if (updated == 0) {
				throw new WorktreeException(HttpStatus.NOT_FOUND, "Merge queue entry not found: " + entryId);
			}
			return getEntry(entryId);
		});
	}

	public void updateStatusesBatch(List<StatusUpdate> updates) {
		if (updates == null || updates.isEmpty()) {
			return;
		}
		String now = Instant.now().toString();
		transactionTemplate.executeWithoutResult(status -> {
			for (StatusUpdate item : updates) {
				jdbcTemplate.update(
						"""
						UPDATE merge_queue_entries
						SET status = ?, blame_reason = ?, interacting_agent_id = ?, error_tail = ?, updated_at = ?
						WHERE entry_id = ?
						""",
						item.status().name(),
						item.blameReason(),
						item.interactingAgentId(),
						item.errorTail(),
						now,
						item.entryId()
				);
			}
		});
	}

	public MergeRunRecord saveRun(MergeRunRecord run) {
		String mergedJson = objectMapper.writeValueAsString(run.mergedAgentIds());
		String blamedJson = objectMapper.writeValueAsString(run.blamedAgentIds());
		String stepsJson = objectMapper.writeValueAsString(run.bisectSteps());

		transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
				"""
				INSERT INTO merge_runs (
					run_id, repo_key, base_branch, started_at, finished_at, verify_command,
					pre_merge_snapshot_ref, merged_agent_ids_json, blamed_agent_ids_json,
					bisect_steps_json, summary
				) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""",
				run.runId(),
				run.repoKey(),
				run.baseBranch(),
				run.startedAt(),
				run.finishedAt(),
				run.verifyCommand(),
				run.preMergeSnapshotRef(),
				mergedJson,
				blamedJson,
				stepsJson,
				run.summary()
		));
		return run;
	}

	public List<MergeRunRecord> listRuns(String repoPath, int limit) {
		int bounded = Math.max(1, Math.min(200, limit));
		if (repoPath != null && !repoPath.isBlank()) {
			String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
			return jdbcTemplate.query(
					"""
					SELECT run_id, repo_key, base_branch, started_at, finished_at, verify_command,
					       pre_merge_snapshot_ref, merged_agent_ids_json, blamed_agent_ids_json,
					       bisect_steps_json, summary
					FROM merge_runs
					WHERE repo_key = ?
					ORDER BY started_at DESC
					LIMIT ?
					""",
					this::mapRunRow,
					normRepo,
					bounded
			);
		}
		return jdbcTemplate.query(
				"""
				SELECT run_id, repo_key, base_branch, started_at, finished_at, verify_command,
				       pre_merge_snapshot_ref, merged_agent_ids_json, blamed_agent_ids_json,
				       bisect_steps_json, summary
				FROM merge_runs
				ORDER BY started_at DESC
				LIMIT ?
				""",
				this::mapRunRow,
				bounded
		);
	}

	public Optional<MergeRunRecord> findRunById(String runId) {
		if (runId == null || runId.isBlank()) {
			return Optional.empty();
		}
		List<MergeRunRecord> found = jdbcTemplate.query(
				"""
				SELECT run_id, repo_key, base_branch, started_at, finished_at, verify_command,
				       pre_merge_snapshot_ref, merged_agent_ids_json, blamed_agent_ids_json,
				       bisect_steps_json, summary
				FROM merge_runs
				WHERE run_id = ?
				""",
				this::mapRunRow,
				runId.trim()
		);
		return found.isEmpty() ? Optional.empty() : Optional.of(found.getFirst());
	}

	public MergeRunRecord getRun(String runId) {
		return findRunById(runId).orElseThrow(() ->
				new WorktreeException(HttpStatus.NOT_FOUND, "Merge run not found: " + runId));
	}

	public int purgeRepo(String repoPath) {
		if (repoPath == null || repoPath.isBlank()) {
			return 0;
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		Integer deleted = transactionTemplate.execute(status -> {
			int e = jdbcTemplate.update("DELETE FROM merge_queue_entries WHERE repo_key = ?", normRepo);
			int r = jdbcTemplate.update("DELETE FROM merge_runs WHERE repo_key = ?", normRepo);
			return e + r;
		});
		return deleted != null ? deleted : 0;
	}

	private static MergeQueueEntry mapEntryRow(ResultSet rs, int rowNum) throws SQLException {
		return new MergeQueueEntry(
				rs.getString("entry_id"),
				rs.getString("repo_key"),
				rs.getString("repo_path"),
				rs.getString("agent_id"),
				rs.getString("branch_name"),
				rs.getString("base_branch"),
				MergeQueueStatus.valueOf(rs.getString("status")),
				rs.getInt("position"),
				rs.getString("blame_reason"),
				rs.getString("interacting_agent_id"),
				rs.getString("error_tail"),
				rs.getString("enqueued_at"),
				rs.getString("updated_at")
		);
	}

	private MergeRunRecord mapRunRow(ResultSet rs, int rowNum) throws SQLException {
		List<String> merged = objectMapper.readValue(
				rs.getString("merged_agent_ids_json"),
				new TypeReference<>() {
				}
		);
		List<String> blamed = objectMapper.readValue(
				rs.getString("blamed_agent_ids_json"),
				new TypeReference<>() {
				}
		);
		List<BisectStepRecord> steps = objectMapper.readValue(
				rs.getString("bisect_steps_json"),
				new TypeReference<>() {
				}
		);
		return new MergeRunRecord(
				rs.getString("run_id"),
				rs.getString("repo_key"),
				rs.getString("base_branch"),
				rs.getString("started_at"),
				rs.getString("finished_at"),
				rs.getString("verify_command"),
				rs.getString("pre_merge_snapshot_ref"),
				merged,
				blamed,
				steps,
				rs.getString("summary")
		);
	}

	public record StatusUpdate(
			String entryId,
			MergeQueueStatus status,
			String blameReason,
			String interactingAgentId,
			String errorTail
	) {
	}

}

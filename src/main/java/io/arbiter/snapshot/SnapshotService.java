package io.arbiter.snapshot;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.WorktreeStateChangedEvent;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Creates, lists, restores, and cleans up non-destructive Git-ref snapshots under
 * {@code refs/arbiter/snapshots/<agentId>/<snapshotId>} without mutating {@code HEAD}.
 */
@Service
public class SnapshotService {

	private final JdbcTemplate jdbcTemplate;
	private final GitWorktreeService gitWorktreeService;
	private final EventBus eventBus;
	private final ApplicationEventPublisher eventPublisher;
	private final AuditLedgerService auditLedgerService;

	public SnapshotService(
			JdbcTemplate jdbcTemplate,
			GitWorktreeService gitWorktreeService,
			EventBus eventBus,
			ApplicationEventPublisher eventPublisher,
			AuditLedgerService auditLedgerService
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.gitWorktreeService = gitWorktreeService;
		this.eventBus = eventBus;
		this.eventPublisher = eventPublisher;
		this.auditLedgerService = auditLedgerService;
	}

	public List<SnapshotRecord> listSnapshots(String agentId) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		return jdbcTemplate.query(
				"""
				SELECT snapshot_id, agent_id, repo_path, git_ref, reason, created_at, file_summary
				FROM snapshots
				WHERE agent_id = ?
				ORDER BY created_at DESC
				""",
				SnapshotService::mapRow,
				agent.agentId()
		);
	}

	public SnapshotRecord createSnapshot(String rawAgentId, String rawReason) {
		AgentRecord agent = gitWorktreeService.getAgent(rawAgentId);
		String reason = (rawReason == null || rawReason.isBlank()) ? "manual" : rawReason.trim();
		Path repoRoot = Path.of(agent.repoPath());
		Path worktreePath = Path.of(agent.worktreePath());

		if (!Files.isDirectory(worktreePath)) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Worktree directory does not exist for agent " + agent.agentId()
			);
		}

		String snapshotId = UUID.randomUUID().toString();
		String gitRef = "refs/arbiter/snapshots/" + agent.agentId() + "/" + snapshotId;

		GitResult statusRes = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
		String fileSummary = summarizeStatus(statusRes.exitCode() == 0 ? statusRes.output() : "");

		Path tempIndexDir;
		try {
			tempIndexDir = Files.createTempDirectory("arbiter-idx-");
		} catch (IOException ex) {
			throw new WorktreeException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to allocate snapshot temp index", ex);
		}
		Path tempIndexFile = tempIndexDir.resolve("index");

		try {
			Map<String, String> indexEnv = Map.of("GIT_INDEX_FILE", tempIndexFile.toString());

			GitResult readTree = gitWorktreeService.runGitCommand(worktreePath, indexEnv, List.of("read-tree", "HEAD"));
			if (readTree.exitCode() != 0) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot read-tree failed: " + readTree.output());
			}

			GitResult addAll = gitWorktreeService.runGitCommand(worktreePath, indexEnv, List.of("add", "-A"));
			if (addAll.exitCode() != 0) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot staging failed: " + addAll.output());
			}

			GitResult writeTree = gitWorktreeService.runGitCommand(worktreePath, indexEnv, List.of("write-tree"));
			if (writeTree.exitCode() != 0 || writeTree.output().isBlank()) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot write-tree failed: " + writeTree.output());
			}
			String treeSha = writeTree.output().trim();

			GitResult headRes = gitWorktreeService.runGitCommand(worktreePath, List.of("rev-parse", "HEAD"));
			if (headRes.exitCode() != 0 || headRes.output().isBlank()) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot rev-parse HEAD failed: " + headRes.output());
			}
			String headSha = headRes.output().trim();

			GitResult commitTree = gitWorktreeService.runGitCommand(
					worktreePath,
					List.of("commit-tree", treeSha, "-p", headSha, "-m", "arbiter snapshot " + snapshotId + " (" + reason + ")")
			);
			if (commitTree.exitCode() != 0 || commitTree.output().isBlank()) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot commit-tree failed: " + commitTree.output());
			}
			String commitSha = commitTree.output().trim();

			GitResult updateRef = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("update-ref", gitRef, commitSha)
			);
			if (updateRef.exitCode() != 0) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot update-ref failed: " + updateRef.output());
			}
		} finally {
			try {
				Files.deleteIfExists(tempIndexFile);
				Files.deleteIfExists(tempIndexDir);
			} catch (IOException ignored) {
			}
		}

		SnapshotRecord record = new SnapshotRecord(
				snapshotId,
				agent.agentId(),
				agent.repoPath(),
				gitRef,
				reason,
				Instant.now().toString(),
				fileSummary
		);

		jdbcTemplate.update(
				"""
				INSERT INTO snapshots (snapshot_id, agent_id, repo_path, git_ref, reason, created_at, file_summary)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				""",
				record.snapshotId(),
				record.agentId(),
				record.repoPath(),
				record.gitRef(),
				record.reason(),
				record.createdAt(),
				record.fileSummary()
		);

		eventBus.emit(
				ArbiterEventType.SNAPSHOT_CREATED,
				record.agentId(),
				null,
				record.repoPath(),
				null,
				"Created snapshot " + record.snapshotId() + " (" + reason + ")",
				null,
				Map.of("snapshotId", record.snapshotId(), "gitRef", record.gitRef(), "fileSummary", record.fileSummary())
		);

		return record;
	}

	public SnapshotRecord restoreSnapshot(String rawAgentId, String snapshotId) {
		if (snapshotId == null || snapshotId.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "snapshotId is required");
		}
		AgentRecord agent = gitWorktreeService.getAgent(rawAgentId);
		List<SnapshotRecord> found = jdbcTemplate.query(
				"""
				SELECT snapshot_id, agent_id, repo_path, git_ref, reason, created_at, file_summary
				FROM snapshots
				WHERE snapshot_id = ? AND agent_id = ?
				""",
				SnapshotService::mapRow,
				snapshotId.trim(),
				agent.agentId()
		);
		if (found.isEmpty()) {
			throw new WorktreeException(HttpStatus.NOT_FOUND, "Snapshot not found: " + snapshotId);
		}
		SnapshotRecord snapshot = found.getFirst();

		Path repoRoot = Path.of(agent.repoPath());
		Path worktreePath = Path.of(agent.worktreePath());
		if (!Files.isDirectory(worktreePath)) {
			throw new WorktreeException(HttpStatus.CONFLICT, "Worktree directory does not exist for agent " + agent.agentId());
		}

		GitResult verifyRef = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("rev-parse", "--verify", "--quiet", snapshot.gitRef())
		);
		if (verifyRef.exitCode() != 0) {
			throw new WorktreeException(HttpStatus.NOT_FOUND, "Snapshot Git ref not found: " + snapshot.gitRef());
		}

		GitResult deletedInSnap = gitWorktreeService.runGitCommand(
				worktreePath,
				List.of("diff", "--name-only", "--diff-filter=D", "HEAD", snapshot.gitRef())
		);

		// Reset index before cleaning so post-snapshot staged untracked files are also removed.
		gitWorktreeService.runGitCommand(worktreePath, List.of("reset", "--quiet"));

		GitResult cleanRes = gitWorktreeService.runGitCommand(worktreePath, List.of("clean", "-fd"));
		if (cleanRes.exitCode() != 0) {
			throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot clean failed: " + cleanRes.output());
		}

		GitResult treeList = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("ls-tree", "-r", "--name-only", snapshot.gitRef())
		);
		if (treeList.exitCode() == 0 && !treeList.output().isBlank()) {
			GitResult checkoutRes = gitWorktreeService.runGitCommand(
					worktreePath,
					List.of("checkout", snapshot.gitRef(), "--", ".")
			);
			if (checkoutRes.exitCode() != 0) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Snapshot checkout failed: " + checkoutRes.output());
			}
		}

		if (deletedInSnap.exitCode() == 0 && !deletedInSnap.output().isBlank()) {
			for (String rel : deletedInSnap.output().split("\\r?\\n")) {
				String trimmed = rel.trim();
				if (!trimmed.isEmpty()) {
					try {
						Files.deleteIfExists(worktreePath.resolve(trimmed));
					} catch (IOException ignored) {
					}
				}
			}
		}

		// Reset index so restored edits stay in the working tree cleanly relative to HEAD.
		gitWorktreeService.runGitCommand(worktreePath, List.of("reset", "--quiet"));

		eventPublisher.publishEvent(new WorktreeStateChangedEvent(agent.agentId()));
		eventBus.emit(
				ArbiterEventType.SNAPSHOT_RESTORED,
				agent.agentId(),
				null,
				agent.repoPath(),
				null,
				"Restored snapshot " + snapshot.snapshotId() + " for agent " + agent.agentId(),
				null,
				Map.of("snapshotId", snapshot.snapshotId(), "gitRef", snapshot.gitRef())
		);

		auditLedgerService.record(
				agent.repoPath(),
				agent.agentId(),
				"operator",
				AuditAction.SNAPSHOT_RESTORED,
				"RESTORED",
				snapshot.gitRef(),
				Map.of("snapshotId", snapshot.snapshotId(), "reason", snapshot.reason())
		);

		return snapshot;
	}

	@EventListener
	public void onAgentDeleting(AgentDeletingEvent event) {
		deleteAgentSnapshots(event.agentId(), event.repoPath());
	}

	public void deleteAgentSnapshots(String agentId, String repoPath) {
		Set<String> refs = new LinkedHashSet<>(jdbcTemplate.query(
				"SELECT git_ref FROM snapshots WHERE agent_id = ?",
				(rs, rowNum) -> rs.getString("git_ref"),
				agentId
		));

		if (repoPath != null && !repoPath.isBlank()) {
			Path repoRoot = Path.of(repoPath);
			if (Files.isDirectory(repoRoot)) {
				GitResult foundRefs = gitWorktreeService.runGitCommand(
						repoRoot,
						List.of("for-each-ref", "--format=%(refname)", "refs/arbiter/snapshots/" + agentId)
				);
				if (foundRefs.exitCode() == 0 && !foundRefs.output().isBlank()) {
					for (String line : foundRefs.output().split("\\r?\\n")) {
						String ref = line.trim();
						if (!ref.isEmpty()) {
							refs.add(ref);
						}
					}
				}
				for (String ref : refs) {
					try {
						gitWorktreeService.runGitCommand(repoRoot, List.of("update-ref", "-d", ref));
					} catch (RuntimeException ignored) {
					}
				}
			}
		}

		jdbcTemplate.update("DELETE FROM snapshots WHERE agent_id = ?", agentId);
	}

	private static String summarizeStatus(String statusOutput) {
		if (statusOutput == null || statusOutput.isBlank()) {
			return "clean";
		}
		List<String> items = new ArrayList<>();
		for (String line : statusOutput.split("\\r?\\n")) {
			String trimmed = line.trim();
			if (!trimmed.isEmpty()) {
				items.add(trimmed);
			}
		}
		return items.isEmpty() ? "clean" : String.join(", ", items);
	}

	private static SnapshotRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new SnapshotRecord(
				rs.getString("snapshot_id"),
				rs.getString("agent_id"),
				rs.getString("repo_path"),
				rs.getString("git_ref"),
				rs.getString("reason"),
				rs.getString("created_at"),
				rs.getString("file_summary")
		);
	}

}

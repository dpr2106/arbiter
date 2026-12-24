package io.arbiter.runner;

import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.DiffHunkParser;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.snapshot.SnapshotRecord;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Executes conflict resolution strategies ({@code KEEP_OWNER}, {@code PROMOTE_COLLIDING},
 * {@code MARK_RESOLVED}) with pre-rollback Git-ref snapshots and watcher synchronization.
 */
@Service
public class ConflictResolutionService {

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final SnapshotService snapshotService;
	private final AgentRunnerService agentRunnerService;
	private final WorktreeWatcherService worktreeWatcherService;
	private final EventBus eventBus;

	public ConflictResolutionService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			SnapshotService snapshotService,
			AgentRunnerService agentRunnerService,
			WorktreeWatcherService worktreeWatcherService,
			EventBus eventBus
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.snapshotService = snapshotService;
		this.agentRunnerService = agentRunnerService;
		this.worktreeWatcherService = worktreeWatcherService;
		this.eventBus = eventBus;
	}

	public record ResolutionResult(
			ConflictRecord conflict,
			String strategy,
			SnapshotRecord snapshot
	) {
	}

	public ResolutionResult resolve(String conflictId, ResolveConflictRequest request) {
		if (request == null || request.strategy() == null || request.strategy().isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "strategy is required");
		}

		ResolutionStrategy strategy;
		try {
			strategy = ResolutionStrategy.valueOf(request.strategy().trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid resolution strategy: " + request.strategy()
			);
		}

		ConflictRecord conflict = leaseRegistry.getConflict(conflictId);
		if ("RESOLVED".equals(conflict.status())) {
			throw new WorktreeException(HttpStatus.CONFLICT, "Conflict already resolved: " + conflictId);
		}

		SnapshotRecord snapshot = switch (strategy) {
			case KEEP_OWNER -> resolveKeepOwner(conflict);
			case PROMOTE_COLLIDING -> resolvePromoteColliding(conflict);
			case MARK_RESOLVED -> resolveMarkResolved(conflict);
		};

		ConflictRecord resolved = leaseRegistry.getConflict(conflictId);
		eventBus.emit(
				ArbiterEventType.CONFLICT_RESOLVED,
				conflict.collidingAgentId(),
				conflict.conflictId(),
				conflict.repoPath(),
				conflict.filePath(),
				"Resolved conflict " + conflict.conflictId() + " with strategy " + strategy.name(),
				null,
				Map.of(
						"strategy", strategy.name(),
						"ownerAgentId", conflict.ownerAgentId(),
						"collidingAgentId", conflict.collidingAgentId(),
						"snapshotId", snapshot != null ? snapshot.snapshotId() : ""
				)
		);

		return new ResolutionResult(resolved, strategy.name(), snapshot);
	}

	private SnapshotRecord resolveKeepOwner(ConflictRecord conflict) {
		AgentRecord colliding = gitWorktreeService.getAgent(conflict.collidingAgentId());
		SnapshotRecord snapshot = snapshotService.createSnapshot(
				colliding.agentId(),
				"pre-resolve-KEEP_OWNER:" + conflict.conflictId()
		);

		Path collidingWt = Path.of(colliding.worktreePath());
		String targetFile = resolveRollbackTargetFile(collidingWt, conflict);
		rollbackFileInWorktree(collidingWt, targetFile);
		leaseRegistry.releaseAgentFileLeases(colliding.agentId(), conflict.repoPath(), targetFile);
		symbolLeaseRegistry.removeAgentFileState(colliding.agentId(), conflict.repoPath(), targetFile);
		leaseRegistry.markConflictResolved(conflict.conflictId());
		worktreeWatcherService.refreshAgentHash(colliding.agentId());
		if (!"FROZEN".equals(colliding.status())) {
			agentRunnerService.freezeAgent(
					colliding.agentId(),
					"Frozen by KEEP_OWNER on conflict " + conflict.conflictId(),
					null
			);
		}
		agentRunnerService.appendLog(
				colliding.agentId(),
				"RUNNER",
				"KEEP_OWNER applied on " + targetFile + " (snapshot=" + snapshot.snapshotId() + "); agent remains FROZEN"
		);

		return snapshot;
	}

	private SnapshotRecord resolvePromoteColliding(ConflictRecord conflict) {
		AgentRecord owner = gitWorktreeService.getAgent(conflict.ownerAgentId());
		AgentRecord colliding = gitWorktreeService.getAgent(conflict.collidingAgentId());

		SnapshotRecord snapshot = snapshotService.createSnapshot(
				owner.agentId(),
				"pre-resolve-PROMOTE_COLLIDING:" + conflict.conflictId()
		);

		Path ownerWt = Path.of(owner.worktreePath());
		String ownerTargetFile = resolveRollbackTargetFile(ownerWt, conflict);

		if (conflict.relatedFilePath() == null || conflict.relatedFilePath().isBlank()) {
			leaseRegistry.transferFileLease(
					conflict.repoPath(),
					conflict.filePath(),
					owner.agentId(),
					colliding.agentId(),
					conflict.collidingRange()
			);
		} else {
			leaseRegistry.releaseAgentFileLeases(owner.agentId(), conflict.repoPath(), ownerTargetFile);
		}
		rollbackFileInWorktree(ownerWt, ownerTargetFile);
		symbolLeaseRegistry.removeAgentFileState(owner.agentId(), conflict.repoPath(), ownerTargetFile);
		worktreeWatcherService.refreshAgentHash(owner.agentId());
		agentRunnerService.freezeAgent(
				owner.agentId(),
				"Frozen after PROMOTE_COLLIDING on conflict " + conflict.conflictId(),
				null
		);

		leaseRegistry.markConflictResolved(conflict.conflictId());
		agentRunnerService.resumeAgentIfFrozen(colliding.agentId());
		worktreeWatcherService.refreshAgentHash(colliding.agentId());
		agentRunnerService.appendLog(
				colliding.agentId(),
				"RUNNER",
				"PROMOTE_COLLIDING promoted changes on " + conflict.filePath() + " from " + owner.agentId()
		);

		return snapshot;
	}

	private String resolveRollbackTargetFile(Path worktreePath, ConflictRecord conflict) {
		String primary = conflict.filePath();
		String related = conflict.relatedFilePath();
		if (related == null || related.isBlank() || !Files.isDirectory(worktreePath)) {
			return primary;
		}

		GitResult status = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
		if (status.exitCode() == 0 && !status.output().isBlank()) {
			boolean primaryChanged = false;
			boolean relatedChanged = false;
			for (String line : status.output().split("\\r?\\n")) {
				String candidate = extractPorcelainPath(line);
				if (candidate == null) {
					continue;
				}
				if (candidate.equalsIgnoreCase(related)) {
					relatedChanged = true;
				} else if (candidate.equalsIgnoreCase(primary)) {
					primaryChanged = true;
				}
			}
			if (relatedChanged && !primaryChanged) {
				return related;
			}
			if (primaryChanged) {
				return primary;
			}
		}
		return related;
	}

	private SnapshotRecord resolveMarkResolved(ConflictRecord conflict) {
		leaseRegistry.markConflictResolved(conflict.conflictId());
		leaseRegistry.suppressResolvedConflict(conflict);
		return null;
	}

	private void rollbackFileInWorktree(Path worktreePath, String normalizedFilePath) {
		if (!Files.isDirectory(worktreePath)) {
			return;
		}
		String actualRelPath = resolveActualRepoRelativePath(worktreePath, normalizedFilePath);

		GitResult trackedCheck = gitWorktreeService.runGitCommand(
				worktreePath,
				List.of("ls-files", "--error-unmatch", "--", actualRelPath)
		);

		if (trackedCheck.exitCode() == 0) {
			gitWorktreeService.runGitCommand(worktreePath, List.of("reset", "--quiet", "HEAD", "--", actualRelPath));
			GitResult checkout = gitWorktreeService.runGitCommand(
					worktreePath,
					List.of("checkout", "HEAD", "--", actualRelPath)
			);
			if (checkout.exitCode() != 0) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Failed to rollback file " + actualRelPath + ": " + checkout.output()
				);
			}
			return;
		}

		try {
			Files.deleteIfExists(worktreePath.resolve(actualRelPath));
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Failed to delete untracked colliding file " + actualRelPath,
					ex
			);
		}
	}

	private String resolveActualRepoRelativePath(Path worktreePath, String normalizedFilePath) {
		GitResult status = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
		if (status.exitCode() == 0 && !status.output().isBlank()) {
			for (String line : status.output().split("\\r?\\n")) {
				String candidate = extractPorcelainPath(line);
				if (candidate != null && candidate.equalsIgnoreCase(normalizedFilePath)) {
					return candidate;
				}
			}
		}

		GitResult lsFiles = gitWorktreeService.runGitCommand(worktreePath, List.of("ls-files"));
		if (lsFiles.exitCode() == 0 && !lsFiles.output().isBlank()) {
			for (String line : lsFiles.output().split("\\r?\\n")) {
				String candidate = DiffHunkParser.cleanGitPath(line).replace('\\', '/');
				if (candidate.equalsIgnoreCase(normalizedFilePath)) {
					return candidate;
				}
			}
		}

		return normalizedFilePath;
	}

	private static String extractPorcelainPath(String line) {
		if (line == null || line.length() < 4) {
			return null;
		}
		String raw = line.substring(3).trim();
		int renameSep = raw.indexOf(" -> ");
		if (renameSep >= 0) {
			raw = raw.substring(renameSep + 4).trim();
		}
		return DiffHunkParser.cleanGitPath(raw).replace('\\', '/');
	}

}

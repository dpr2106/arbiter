package io.arbiter.worktree;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.DiffHunkParser;
import io.arbiter.lease.LeaseRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Manages isolated Git worktrees stored under .arbiter/worktrees/ and their SQLite state.
 */
@Service
public class GitWorktreeService {

	static final Pattern AGENT_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,40}$");
	private static final String STATUS_ACTIVE = "ACTIVE";

	private final JdbcTemplate jdbcTemplate;
	private final Path worktreesRoot;
	private final long gitTimeoutMs;
	private final LeaseRegistry leaseRegistry;
	private final EventBus eventBus;
	private final ApplicationEventPublisher eventPublisher;
	private final AuditLedgerService auditLedgerService;
	private final ConcurrentHashMap<String, ReentrantLock> agentLocks = new ConcurrentHashMap<>();

	@Autowired
	public GitWorktreeService(
			JdbcTemplate jdbcTemplate,
			@Value("${arbiter.worktrees-dir:.arbiter/worktrees}") String worktreesDir,
			@Value("${arbiter.git.timeout-ms:30000}") long gitTimeoutMs,
			LeaseRegistry leaseRegistry,
			EventBus eventBus,
			ApplicationEventPublisher eventPublisher,
			AuditLedgerService auditLedgerService
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.worktreesRoot = Path.of(worktreesDir).toAbsolutePath().normalize();
		this.gitTimeoutMs = gitTimeoutMs;
		this.leaseRegistry = leaseRegistry;
		this.eventBus = eventBus;
		this.eventPublisher = eventPublisher;
		this.auditLedgerService = auditLedgerService;
	}

	public GitWorktreeService(
			JdbcTemplate jdbcTemplate,
			String worktreesDir,
			long gitTimeoutMs,
			LeaseRegistry leaseRegistry,
			EventBus eventBus,
			ApplicationEventPublisher eventPublisher
	) {
		this(jdbcTemplate, worktreesDir, gitTimeoutMs, leaseRegistry, eventBus, eventPublisher, null);
	}

	public GitWorktreeService(
			JdbcTemplate jdbcTemplate,
			String worktreesDir,
			long gitTimeoutMs
	) {
		this(jdbcTemplate, worktreesDir, gitTimeoutMs, null, null, null, null);
	}

	public List<AgentRecord> listAgents() {
		return jdbcTemplate.query(
				"SELECT agent_id, repo_path, branch_name, worktree_path, status, created_at FROM agents ORDER BY created_at DESC",
				GitWorktreeService::mapRow
		);
	}

	public AgentRecord getAgent(String rawAgentId) {
		String agentId = validateAgentId(rawAgentId);
		List<AgentRecord> found = jdbcTemplate.query(
				"SELECT agent_id, repo_path, branch_name, worktree_path, status, created_at FROM agents WHERE agent_id = ?",
				GitWorktreeService::mapRow,
				agentId
		);
		if (found.isEmpty()) {
			throw new WorktreeException(HttpStatus.NOT_FOUND, "Agent not found: " + agentId);
		}
		return found.getFirst();
	}

	public AgentRecord createAgent(CreateAgentRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		String agentId = validateAgentId(request.agentId());
		Path requestedRepoDir = validateRepoDirectory(request.repoPath());
		String baseRef = validateOptionalRef(request.baseRef());

		Path canonicalRepoRoot = resolveCanonicalRepoRoot(requestedRepoDir);
		String branchName = "arbiter/" + agentId;
		validateRefSafety(branchName);

		ReentrantLock agentLock = agentLocks.computeIfAbsent(agentId, ignored -> new ReentrantLock());
		agentLock.lock();
		try {
			ensureWorktreesRootExists();
			Path worktreePath = worktreesRoot.resolve(agentId).normalize();
			if (!worktreePath.startsWith(worktreesRoot)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid worktree path for agentId: " + agentId);
			}

			if (agentExists(agentId)) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Agent already exists: " + agentId);
			}
			if (Files.exists(worktreePath)) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Worktree path already exists: " + worktreePath);
			}
			if (branchExists(canonicalRepoRoot, branchName)) {
				throw new WorktreeException(HttpStatus.CONFLICT, "Branch already exists: " + branchName);
			}

			List<String> addArgs = new ArrayList<>();
			addArgs.add("worktree");
			addArgs.add("add");
			addArgs.add("-b");
			addArgs.add(branchName);
			addArgs.add(worktreePath.toString());
			if (baseRef != null) {
				addArgs.add(baseRef);
			}

			GitResult addResult = runGit(canonicalRepoRoot, addArgs);
			if (addResult.exitCode() != 0) {
				throw mapWorktreeAddFailure(addResult.output());
			}

			AgentRecord record = new AgentRecord(
					agentId,
					canonicalRepoRoot.toString(),
					branchName,
					worktreePath.toString(),
					STATUS_ACTIVE,
					Instant.now().toString()
			);

			try {
				jdbcTemplate.update(
						"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
						record.agentId(),
						record.repoPath(),
						record.branchName(),
						record.worktreePath(),
						record.status(),
						record.createdAt()
				);
			} catch (DataIntegrityViolationException ex) {
				cleanupGitWorktreeAndBranch(canonicalRepoRoot, worktreePath, branchName);
				throw new WorktreeException(HttpStatus.CONFLICT, "Agent already exists: " + agentId, ex);
			} catch (RuntimeException ex) {
				cleanupGitWorktreeAndBranch(canonicalRepoRoot, worktreePath, branchName);
				throw ex;
			}

			if (eventBus != null) {
				eventBus.emit(
						ArbiterEventType.AGENT_CREATED,
						record.agentId(),
						null,
						record.repoPath(),
						null,
						"Created worktree for agent " + record.agentId() + " on branch " + record.branchName(),
						null,
						Map.of("branchName", record.branchName(), "worktreePath", record.worktreePath())
				);
			}

			if (auditLedgerService != null) {
				auditLedgerService.record(
						record.repoPath(),
						record.agentId(),
						"control-plane",
						AuditAction.AGENT_CREATED,
						"ACTIVE",
						record.branchName(),
						Map.of("worktreePath", record.worktreePath(), "branchName", record.branchName())
				);
			}

			return record;
		} finally {
			agentLock.unlock();
		}
	}

	public void deleteAgent(String rawAgentId) {
		String validatedId = validateAgentId(rawAgentId);
		ReentrantLock agentLock = agentLocks.computeIfAbsent(validatedId, ignored -> new ReentrantLock());
		agentLock.lock();
		try {
			AgentRecord agent = getAgent(validatedId);
			String agentId = agent.agentId();
			Path repoRoot = Path.of(agent.repoPath());
			Path worktreePath = Path.of(agent.worktreePath());

			if (eventPublisher != null) {
				eventPublisher.publishEvent(new AgentDeletingEvent(agentId, agent.repoPath(), agent.worktreePath()));
			}

			try {
				if (Files.isDirectory(repoRoot)) {
					GitResult removeResult = removeWorktreeWithRetry(repoRoot, worktreePath);
					if (removeResult.exitCode() != 0 && !isMissingWorktreeMessage(removeResult.output())) {
						throw new WorktreeException(
								HttpStatus.CONFLICT,
								"Failed to remove git worktree: " + removeResult.output()
						);
					}

					GitResult pruneResult = runGit(repoRoot, List.of("worktree", "prune"));
					if (pruneResult.exitCode() != 0) {
						throw new WorktreeException(
								HttpStatus.CONFLICT,
								"Failed to prune git worktrees: " + pruneResult.output()
						);
					}

					GitResult branchResult = runGit(repoRoot, List.of("branch", "-D", agent.branchName()));
					if (branchResult.exitCode() != 0 && !isMissingBranchMessage(branchResult.output())) {
						throw new WorktreeException(
								HttpStatus.CONFLICT,
								"Failed to delete branch " + agent.branchName() + ": " + branchResult.output()
						);
					}
				}

				if (leaseRegistry != null) {
					leaseRegistry.releaseAgentLeases(agentId);
				}
				jdbcTemplate.update("DELETE FROM agents WHERE agent_id = ?", agentId);

				if (eventBus != null) {
					eventBus.emit(
							ArbiterEventType.AGENT_KILLED,
							agentId,
							null,
							agent.repoPath(),
							null,
							"Killed and cleaned up agent " + agentId,
							null,
							Map.of("branchName", agent.branchName())
					);
				}
			} finally {
				if (eventPublisher != null) {
					eventPublisher.publishEvent(new AgentDeletedEvent(agentId));
				}
			}
		} finally {
			agentLock.unlock();
		}
	}

	private GitResult removeWorktreeWithRetry(Path repoRoot, Path worktreePath) {
		GitResult first = runGit(repoRoot, List.of("worktree", "remove", "--force", worktreePath.toString()));
		if (first.exitCode() == 0 || isMissingWorktreeMessage(first.output())) {
			return first;
		}
		String lower = first.output().toLowerCase(Locale.ROOT);
		if (lower.contains("permission denied") || lower.contains("unable to unlink")) {
			try {
				Thread.sleep(150);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return first;
			}
			return runGit(repoRoot, List.of("worktree", "remove", "--force", worktreePath.toString()));
		}
		return first;
	}

	public GitResult runGitCommand(Path workingDir, List<String> args) {
		return runGit(workingDir, args);
	}

	/**
	 * Resolves the repository-exact relative path (matching Windows case/quoting) and restores a
	 * tracked file to {@code HEAD} or deletes an untracked file inside {@code worktreePath}.
	 */
	public void rollbackFileInWorktree(Path worktreePath, String normalizedFilePath) {
		if (worktreePath == null || !Files.isDirectory(worktreePath)
				|| normalizedFilePath == null || normalizedFilePath.isBlank()) {
			return;
		}
		String actualRelPath = resolveActualRepoRelativePath(worktreePath, normalizedFilePath);
		Path normalizedWorktree = worktreePath.toAbsolutePath().normalize();
		Path resolvedTarget = normalizedWorktree.resolve(actualRelPath).normalize();
		if (!resolvedTarget.startsWith(normalizedWorktree) || resolvedTarget.equals(normalizedWorktree)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid rollback target path: " + normalizedFilePath);
		}

		runGit(worktreePath, List.of("reset", "--quiet", "HEAD", "--", actualRelPath));

		GitResult headCheck = runGit(
				worktreePath,
				List.of("ls-tree", "-r", "--name-only", "HEAD", "--", actualRelPath)
		);

		if (headCheck.exitCode() == 0 && !headCheck.output().isBlank()) {
			GitResult checkout = runGit(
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
			Files.deleteIfExists(resolvedTarget);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Failed to delete untracked file " + actualRelPath,
					ex
			);
		}
	}

	private String resolveActualRepoRelativePath(Path worktreePath, String normalizedFilePath) {
		GitResult status = runGit(worktreePath, List.of("status", "--porcelain", "-uall"));
		if (status.exitCode() == 0 && !status.output().isBlank()) {
			for (String line : status.output().split("\\r?\\n")) {
				String candidate = extractPorcelainPath(line);
				if (candidate != null && candidate.equalsIgnoreCase(normalizedFilePath)) {
					return candidate;
				}
			}
		}

		GitResult lsFiles = runGit(worktreePath, List.of("ls-files"));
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

	public GitResult runGitCommand(Path workingDir, Map<String, String> extraEnv, List<String> args) {
		return runGit(workingDir, extraEnv, args);
	}

	private Path resolveCanonicalRepoRoot(Path requestedRepoDir) {
		GitResult topLevel = runGit(requestedRepoDir, List.of("rev-parse", "--show-toplevel"));
		if (topLevel.exitCode() != 0 || topLevel.output().isBlank()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Target path is not a valid Git repository: " + topLevel.output()
			);
		}
		try {
			return Path.of(topLevel.output()).toRealPath();
		} catch (IOException | InvalidPathException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to resolve canonical repository path: " + topLevel.output(),
					ex
			);
		}
	}

	private boolean agentExists(String agentId) {
		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM agents WHERE agent_id = ?",
				Integer.class,
				agentId
		);
		return count != null && count > 0;
	}

	private boolean branchExists(Path repoRoot, String branchName) {
		GitResult result = runGit(repoRoot, List.of("show-ref", "--verify", "--quiet", "refs/heads/" + branchName));
		return result.exitCode() == 0;
	}

	private void cleanupGitWorktreeAndBranch(Path repoRoot, Path worktreePath, String branchName) {
		try {
			runGit(repoRoot, List.of("worktree", "remove", "--force", worktreePath.toString()));
			runGit(repoRoot, List.of("worktree", "prune"));
			runGit(repoRoot, List.of("branch", "-D", branchName));
		} catch (RuntimeException ignored) {
			// Best-effort rollback if DB insert fails after worktree creation.
		}
	}

	private void ensureWorktreesRootExists() {
		try {
			Files.createDirectories(worktreesRoot);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to prepare worktrees directory: " + worktreesRoot,
					ex
			);
		}
	}

	private WorktreeException mapWorktreeAddFailure(String output) {
		String lower = output.toLowerCase(Locale.ROOT);
		if (lower.contains("invalid reference")
				|| lower.contains("not a valid object name")
				|| lower.contains("unknown revision")) {
			return new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid base ref or repository has no commits: " + output
			);
		}
		if (lower.contains("already exists")
				|| lower.contains("already checked out")
				|| lower.contains("already used by worktree")
				|| lower.contains("is a missing but locked worktree")) {
			return new WorktreeException(HttpStatus.CONFLICT, "Git worktree conflict: " + output);
		}
		return new WorktreeException(HttpStatus.CONFLICT, "Git worktree creation failed: " + output);
	}

	private static boolean isMissingWorktreeMessage(String output) {
		String lower = output.toLowerCase(Locale.ROOT);
		return lower.contains("is not a working tree")
				|| lower.contains("does not exist")
				|| lower.contains("not a git repository");
	}

	private static boolean isMissingBranchMessage(String output) {
		String lower = output.toLowerCase(Locale.ROOT);
		return lower.contains("not found");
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

	private static Path validateRepoDirectory(String repoPath) {
		if (repoPath == null || repoPath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath is required");
		}
		try {
			Path path = Path.of(repoPath.trim());
			if (!Files.isDirectory(path)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath is not an existing directory: " + repoPath);
			}
			return path;
		} catch (InvalidPathException ex) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid repoPath: " + repoPath, ex);
		}
	}

	private static String validateOptionalRef(String baseRef) {
		if (baseRef == null || baseRef.isBlank()) {
			return null;
		}
		String trimmed = baseRef.trim();
		validateRefSafety(trimmed);
		return trimmed;
	}

	private static void validateRefSafety(String ref) {
		if (ref.startsWith("-")) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid Git ref: cannot start with '-'");
		}
		for (int i = 0; i < ref.length(); i++) {
			char c = ref.charAt(i);
			if (Character.isWhitespace(c) || Character.isISOControl(c)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid Git ref: contains whitespace or control characters");
			}
		}
	}

	protected ProcessBuilder createGitProcessBuilder(Path workingDir, List<String> args) {
		List<String> command = new ArrayList<>(args.size() + 1);
		command.add("git");
		command.addAll(args);

		ProcessBuilder pb = new ProcessBuilder(command);
		pb.directory(workingDir.toFile());
		pb.redirectErrorStream(true);
		return pb;
	}

	protected GitResult runGit(Path workingDir, List<String> args) {
		return runGit(workingDir, null, args);
	}

	protected GitResult runGit(Path workingDir, Map<String, String> extraEnv, List<String> args) {
		ProcessBuilder pb = createGitProcessBuilder(workingDir, args);
		if (extraEnv != null && !extraEnv.isEmpty()) {
			pb.environment().putAll(extraEnv);
		}

		Process process;
		try {
			process = pb.start();
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to execute git command: " + ex.getMessage(),
					ex
			);
		}

		CompletableFuture<String> outputFuture = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> {
			try (InputStream is = process.getInputStream()) {
				outputFuture.complete(new String(is.readAllBytes(), StandardCharsets.UTF_8).stripTrailing());
			} catch (IOException ex) {
				outputFuture.complete("");
			}
		});

		try {
			boolean finished = process.waitFor(gitTimeoutMs, TimeUnit.MILLISECONDS);
			if (!finished) {
				destroyProcessTree(process);
				process.waitFor(2, TimeUnit.SECONDS);
				drainQuietly(outputFuture);
				throw new WorktreeException(
						HttpStatus.GATEWAY_TIMEOUT,
						"Git command timed out after " + gitTimeoutMs + " ms: git " + String.join(" ", args)
				);
			}
			String output = drainQuietly(outputFuture);
			return new GitResult(process.exitValue(), output);
		} catch (InterruptedException ex) {
			destroyProcessTree(process);
			Thread.currentThread().interrupt();
			throw new WorktreeException(HttpStatus.GATEWAY_TIMEOUT, "Git command interrupted", ex);
		}
	}

	private static void destroyProcessTree(Process process) {
		process.descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroyForcibly();
	}

	private static String drainQuietly(CompletableFuture<String> outputFuture) {
		try {
			return outputFuture.get(5, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return "";
		} catch (ExecutionException | TimeoutException ex) {
			return "";
		}
	}

	private static AgentRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new AgentRecord(
				rs.getString("agent_id"),
				rs.getString("repo_path"),
				rs.getString("branch_name"),
				rs.getString("worktree_path"),
				rs.getString("status"),
				rs.getString("created_at")
		);
	}

	public record GitResult(int exitCode, String output) {
	}

}

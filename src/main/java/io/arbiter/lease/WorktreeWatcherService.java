package io.arbiter.lease;

import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Periodically polls active agent worktrees on a Virtual Thread scheduler, hashing
 * combined diff and status outputs to avoid redundant writes while syncing new edits
 * into {@link LeaseRegistry}.
 */
@Service
@Order(200)
public class WorktreeWatcherService implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(WorktreeWatcherService.class);

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final long pollIntervalMs;
	private final boolean enabled;

	private final ConcurrentHashMap<String, String> lastHashByAgent = new ConcurrentHashMap<>();
	private final AtomicBoolean polling = new AtomicBoolean(false);
	private volatile ScheduledExecutorService scheduler;

	public WorktreeWatcherService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			@Value("${arbiter.watcher.poll-interval-ms:2000}") long pollIntervalMs,
			@Value("${arbiter.watcher.enabled:true}") boolean enabled
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.pollIntervalMs = Math.max(50L, pollIntervalMs);
		this.enabled = enabled;
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!enabled) {
			return;
		}
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
				Thread.ofVirtual().name("arbiter-watcher-", 0).factory()
		);
		this.scheduler = executor;
		executor.scheduleWithFixedDelay(this::pollSafely, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
	}

	@PreDestroy
	public void shutdown() {
		ScheduledExecutorService executor = this.scheduler;
		if (executor != null) {
			executor.shutdownNow();
			try {
				executor.awaitTermination(2, TimeUnit.SECONDS);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private void pollSafely() {
		try {
			pollOnce();
		} catch (RuntimeException ex) {
			log.warn("Worktree watcher poll cycle failed: {}", ex.getMessage());
		}
	}

	/**
	 * Executes one synchronous poll pass across all ACTIVE agent worktrees.
	 */
	public void pollOnce() {
		if (!polling.compareAndSet(false, true)) {
			return;
		}
		try {
			List<AgentRecord> activeAgents = gitWorktreeService.listAgents().stream()
					.filter(agent -> "ACTIVE".equals(agent.status()))
					.toList();

			Set<String> activeIds = new HashSet<>();
			for (AgentRecord agent : activeAgents) {
				activeIds.add(agent.agentId());
				pollAgent(agent);
			}
			lastHashByAgent.keySet().retainAll(activeIds);
		} finally {
			polling.set(false);
		}
	}

	private void pollAgent(AgentRecord agent) {
		Path worktreePath = Path.of(agent.worktreePath());
		if (!Files.isDirectory(worktreePath)) {
			return;
		}

		GitResult diffResult;
		GitResult statusResult;
		try {
			diffResult = gitWorktreeService.runGitCommand(worktreePath, List.of("diff", "-U0", "HEAD"));
			statusResult = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
		} catch (RuntimeException ex) {
			log.debug("Skipping poll for agent {} due to git error: {}", agent.agentId(), ex.getMessage());
			return;
		}

		if (diffResult.exitCode() != 0 || statusResult.exitCode() != 0) {
			log.debug("Skipping poll for agent {} (diff exit={}, status exit={})",
					agent.agentId(), diffResult.exitCode(), statusResult.exitCode());
			return;
		}

		String stateToken = agent.createdAt() + ":" + sha256Hex(diffResult.output() + "\n---\n" + statusResult.output());
		String previousToken = lastHashByAgent.get(agent.agentId());
		if (stateToken.equals(previousToken)) {
			return;
		}

		List<ParsedFileChange> changes = DiffHunkParser.parse(diffResult.output(), statusResult.output());
		leaseRegistry.syncAgentWatchedChanges(agent.agentId(), agent.repoPath(), changes);
		lastHashByAgent.put(agent.agentId(), stateToken);
	}

	private static String sha256Hex(String input) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(bytes);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
		}
	}

}

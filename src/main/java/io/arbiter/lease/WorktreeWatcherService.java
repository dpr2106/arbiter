package io.arbiter.lease;

import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry.SyncResult;
import io.arbiter.policy.PolicyEnforcementService;
import io.arbiter.semantic.SemanticCollision;
import io.arbiter.semantic.SemanticConflictAnalyzer;
import io.arbiter.worktree.AgentDeletedEvent;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Periodically polls active agent worktrees on a Virtual Thread scheduler, hashing
 * combined diff and status outputs to avoid redundant writes while syncing new edits
 * into {@link LeaseRegistry} and publishing collision events.
 */
@Service
@Order(200)
public class WorktreeWatcherService implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(WorktreeWatcherService.class);

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SemanticConflictAnalyzer semanticConflictAnalyzer;
	private final PolicyEnforcementService policyEnforcementService;
	private final ApplicationEventPublisher eventPublisher;
	private final long pollIntervalMs;
	private final boolean enabled;

	private final ConcurrentHashMap<String, String> lastHashByAgent = new ConcurrentHashMap<>();
	private final Set<String> agentsBeingDeleted = ConcurrentHashMap.newKeySet();
	private final ReentrantLock activePollLock = new ReentrantLock();
	private volatile ScheduledExecutorService scheduler;

	@Autowired
	public WorktreeWatcherService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SemanticConflictAnalyzer semanticConflictAnalyzer,
			PolicyEnforcementService policyEnforcementService,
			ApplicationEventPublisher eventPublisher,
			@Value("${arbiter.watcher.poll-interval-ms:2000}") long pollIntervalMs,
			@Value("${arbiter.watcher.enabled:true}") boolean enabled
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.semanticConflictAnalyzer = semanticConflictAnalyzer;
		this.policyEnforcementService = policyEnforcementService;
		this.eventPublisher = eventPublisher;
		this.pollIntervalMs = Math.max(50L, pollIntervalMs);
		this.enabled = enabled;
	}

	public WorktreeWatcherService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SemanticConflictAnalyzer semanticConflictAnalyzer,
			ApplicationEventPublisher eventPublisher,
			long pollIntervalMs,
			boolean enabled
	) {
		this(
				gitWorktreeService,
				leaseRegistry,
				semanticConflictAnalyzer,
				null,
				eventPublisher,
				pollIntervalMs,
				enabled
		);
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
	 * Deterministic synchronous scan entry point for tests, simulator, and manual triggers.
	 */
	public void triggerScan() {
		pollOnce();
	}

	/**
	 * Executes one synchronous poll pass across all ACTIVE agent worktrees.
	 */
	public void pollOnce() {
		activePollLock.lock();
		try {
			List<AgentRecord> activeAgents = gitWorktreeService.listAgents().stream()
					.filter(agent -> "ACTIVE".equals(agent.status()))
					.toList();

			Set<String> activeIds = new HashSet<>();
			for (AgentRecord agent : activeAgents) {
				if (agentsBeingDeleted.contains(agent.agentId())) {
					continue;
				}
				activeIds.add(agent.agentId());
				pollAgent(agent);
			}
			lastHashByAgent.keySet().retainAll(activeIds);
		} finally {
			activePollLock.unlock();
		}
	}

	@EventListener
	public void onWorktreeStateChanged(WorktreeStateChangedEvent event) {
		resyncAgent(event.agentId());
	}

	/**
	 * Invalidates any cached worktree hash for {@code agentId} and immediately resynchronizes
	 * leases and semantic symbols if the agent is {@code ACTIVE}.
	 */
	public void resyncAgent(String agentId) {
		activePollLock.lock();
		try {
			lastHashByAgent.remove(agentId);
			AgentRecord agent;
			try {
				agent = gitWorktreeService.getAgent(agentId);
			} catch (RuntimeException ex) {
				return;
			}
			if ("ACTIVE".equals(agent.status()) && !agentsBeingDeleted.contains(agentId)) {
				pollAgent(agent);
			}
		} finally {
			activePollLock.unlock();
		}
	}

	@EventListener
	public void onAgentDeleting(AgentDeletingEvent event) {
		agentsBeingDeleted.add(event.agentId());
		activePollLock.lock();
		try {
			lastHashByAgent.remove(event.agentId());
		} finally {
			activePollLock.unlock();
		}
	}

	@EventListener
	public void onAgentDeleted(AgentDeletedEvent event) {
		agentsBeingDeleted.remove(event.agentId());
		lastHashByAgent.remove(event.agentId());
	}

	/**
	 * Recomputes and caches the agent's current diff/status hash without emitting new leases or conflicts.
	 */
	public void refreshAgentHash(String agentId) {
		activePollLock.lock();
		try {
			AgentRecord agent;
			try {
				agent = gitWorktreeService.getAgent(agentId);
			} catch (RuntimeException ex) {
				lastHashByAgent.remove(agentId);
				return;
			}
			Path worktreePath = Path.of(agent.worktreePath());
			if (!Files.isDirectory(worktreePath)) {
				lastHashByAgent.remove(agentId);
				return;
			}
			try {
				GitResult diffResult = gitWorktreeService.runGitCommand(worktreePath, List.of("diff", "-U0", "HEAD"));
				GitResult statusResult = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
				if (diffResult.exitCode() == 0 && statusResult.exitCode() == 0) {
					String stateToken = computeStateToken(agent, diffResult.output(), statusResult.output());
					lastHashByAgent.put(agentId, stateToken);
				}
			} catch (RuntimeException ex) {
				log.debug("Failed to refresh watcher hash for agent {}: {}", agentId, ex.getMessage());
			}
		} finally {
			activePollLock.unlock();
		}
	}

	private void pollAgent(AgentRecord agent) {
		Path worktreePath = Path.of(agent.worktreePath());
		if (!Files.isDirectory(worktreePath)) {
			return;
		}

		long scanStartNanos = System.nanoTime();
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

		String stateToken = computeStateToken(agent, diffResult.output(), statusResult.output());
		String previousToken = lastHashByAgent.get(agent.agentId());
		if (stateToken.equals(previousToken)) {
			return;
		}

		List<ParsedFileChange> changes = DiffHunkParser.parse(diffResult.output(), statusResult.output());
		boolean rolledBackByPolicy = false;
		if (policyEnforcementService != null) {
			rolledBackByPolicy = policyEnforcementService.evaluateAndEnforce(agent, changes, scanStartNanos);
		}

		if (rolledBackByPolicy) {
			GitResult postDiff = gitWorktreeService.runGitCommand(worktreePath, List.of("diff", "-U0", "HEAD"));
			GitResult postStatus = gitWorktreeService.runGitCommand(worktreePath, List.of("status", "--porcelain", "-uall"));
			if (postDiff.exitCode() == 0 && postStatus.exitCode() == 0) {
				stateToken = computeStateToken(agent, postDiff.output(), postStatus.output());
				changes = DiffHunkParser.parse(postDiff.output(), postStatus.output());
			}
		}

		AgentRecord currentAgentState = gitWorktreeService.getAgent(agent.agentId());
		if (!"ACTIVE".equals(currentAgentState.status())) {
			lastHashByAgent.put(agent.agentId(), stateToken);
			return;
		}

		SyncResult syncResult = leaseRegistry.syncAgentWatchedChanges(agent.agentId(), agent.repoPath(), changes);

		List<ConflictRecord> allNewConflicts = new ArrayList<>(syncResult.newlyDetectedConflicts());
		if (semanticConflictAnalyzer != null) {
			List<SemanticCollision> semanticCollisions =
					semanticConflictAnalyzer.analyze(agent, changes, leaseRegistry.listLeases());
			if (!semanticCollisions.isEmpty()) {
				allNewConflicts.addAll(leaseRegistry.recordSemanticCollisions(semanticCollisions));
			}
		}

		lastHashByAgent.put(agent.agentId(), stateToken);

		for (ConflictRecord conflict : allNewConflicts) {
			eventPublisher.publishEvent(new CollisionDetectedEvent(conflict, scanStartNanos));
		}
	}

	private static String computeStateToken(AgentRecord agent, String diffOutput, String statusOutput) {
		return agent.createdAt() + ":" + sha256Hex(diffOutput + "\n---\n" + statusOutput);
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

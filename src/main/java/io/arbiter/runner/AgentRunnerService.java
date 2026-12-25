package io.arbiter.runner;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.CollisionDetectedEvent;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.policy.PolicyEnforcementService;
import io.arbiter.policy.PolicyViolationDetectedEvent;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.runner.LogRingBuffer.LogEntry;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Manages Virtual Thread execution lanes per agent, cooperative pause/resume monitors,
 * active subprocess process-tree cleanup, bounded log ring buffers, and collision auto-freeze.
 */
@Service
public class AgentRunnerService {

	private static final Logger log = LoggerFactory.getLogger(AgentRunnerService.class);
	private static final int LOG_BUFFER_CAPACITY = 500;

	private final JdbcTemplate jdbcTemplate;
	private final GitWorktreeService gitWorktreeService;
	private final EventBus eventBus;
	private final AuditLedgerService auditLedgerService;
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	private final ConcurrentHashMap<String, AgentLaneHandle> lanes = new ConcurrentHashMap<>();

	public AgentRunnerService(
			JdbcTemplate jdbcTemplate,
			GitWorktreeService gitWorktreeService,
			EventBus eventBus,
			AuditLedgerService auditLedgerService
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.gitWorktreeService = gitWorktreeService;
		this.eventBus = eventBus;
		this.auditLedgerService = auditLedgerService;
	}

	@FunctionalInterface
	public interface AgentTask {
		void run(AgentExecutionContext context) throws Exception;
	}

	/**
	 * Cooperative execution context passed to tasks running inside an agent's Virtual Thread lane.
	 */
	public final class AgentExecutionContext {

		private final AgentLaneHandle lane;

		private AgentExecutionContext(AgentLaneHandle lane) {
			this.lane = lane;
		}

		public String agentId() {
			return lane.agentId;
		}

		public void log(String message) {
			lane.logs.append("RUNNER", message);
		}

		public boolean isFrozen() {
			return lane.frozen.get();
		}

		public boolean isCancelled() {
			return lane.cancelled.get() || Thread.currentThread().isInterrupted();
		}

		/**
		 * Cooperative pause/cancel barrier: blocks while frozen and throws {@link CancellationException} if cancelled.
		 */
		public void checkpoint() throws InterruptedException {
			if (isCancelled()) {
				throw new CancellationException("Agent lane cancelled: " + lane.agentId);
			}
			synchronized (lane.pauseMonitor) {
				while (lane.frozen.get() && !isCancelled()) {
					lane.pauseMonitor.wait();
				}
			}
			if (isCancelled()) {
				throw new CancellationException("Agent lane cancelled: " + lane.agentId);
			}
		}

		/**
		 * Runs an external command inside the agent lane, streaming combined output to the ring buffer
		 * and registering the {@link Process} so freeze/kill can destroy the process tree immediately.
		 */
		public int runCommand(Path workingDir, List<String> command, long timeoutMs)
				throws IOException, InterruptedException {
			checkpoint();
			ProcessBuilder pb = new ProcessBuilder(command);
			pb.directory(workingDir.toFile());
			pb.redirectErrorStream(true);

			Process process = pb.start();
			lane.activeProcess.set(process);
			Thread readerThread = Thread.ofVirtual().start(() -> {
				try (BufferedReader reader = new BufferedReader(
						new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
					String line;
					while ((line = reader.readLine()) != null) {
						lane.logs.append("STDOUT", line);
					}
				} catch (IOException ignored) {
				}
			});

			try {
				boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
				if (!finished) {
					destroyProcessTree(process);
					lane.logs.append("STDERR", "Command timed out after " + timeoutMs + " ms");
					return -1;
				}
				readerThread.join(2000);
				return process.exitValue();
			} finally {
				lane.activeProcess.compareAndSet(process, null);
				if (process.isAlive()) {
					destroyProcessTree(process);
				}
			}
		}
	}

	private static final class AgentLaneHandle {
		private final String agentId;
		private final AtomicReference<Future<?>> future = new AtomicReference<>();
		private final AtomicReference<Process> activeProcess = new AtomicReference<>();
		private final AtomicBoolean frozen = new AtomicBoolean(false);
		private final AtomicBoolean cancelled = new AtomicBoolean(false);
		private final Object pauseMonitor = new Object();
		private final LogRingBuffer logs = new LogRingBuffer(LOG_BUFFER_CAPACITY);

		private AgentLaneHandle(String agentId) {
			this.agentId = agentId;
		}
	}

	@PreDestroy
	public void shutdown() {
		for (AgentLaneHandle lane : lanes.values()) {
			cancelLaneInternal(lane);
		}
		executor.shutdownNow();
		try {
			executor.awaitTermination(2, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	public void submitAgentTask(String agentId, AgentTask task, boolean markCompletedOnFinish) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		AgentLaneHandle lane = getOrCreateLane(agent.agentId());
		lane.cancelled.set(false);
		lane.frozen.set("FROZEN".equals(agent.status()));

		Future<?> future = executor.submit(() -> {
			lane.logs.append("RUNNER", "Virtual Thread lane started for " + agent.agentId());
			try {
				AgentExecutionContext context = new AgentExecutionContext(lane);
				task.run(context);
				if (!lane.cancelled.get() && markCompletedOnFinish) {
					markAgentCompleted(agent);
					lane.logs.append("RUNNER", "Agent lane completed");
				}
			} catch (CancellationException | InterruptedException ex) {
				lane.logs.append("RUNNER", "Agent lane stopped: " + ex.getMessage());
				if (ex instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
			} catch (Exception ex) {
				lane.logs.append("STDERR", "Agent lane failed: " + ex.getMessage());
				log.warn("Agent lane {} failed: {}", agent.agentId(), ex.getMessage());
			}
		});
		lane.future.set(future);
	}

	public void appendLog(String agentId, String stream, String message) {
		getOrCreateLane(agentId).logs.append(stream, message);
	}

	public List<LogEntry> getLogs(String agentId, int limit) {
		if (limit < 1 || limit > LOG_BUFFER_CAPACITY) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"limit must be between 1 and " + LOG_BUFFER_CAPACITY
			);
		}
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		AgentLaneHandle lane = lanes.get(agent.agentId());
		if (lane == null) {
			return List.of();
		}
		return lane.logs.tail(limit);
	}

	public AgentRecord freezeAgent(String agentId, String reason, Long latencyMs) {
		return freezeAgentInternal(agentId, reason, latencyMs, null);
	}

	public AgentRecord resumeAgent(String agentId) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		AgentLaneHandle lane = getOrCreateLane(agent.agentId());

		lane.frozen.set(false);
		synchronized (lane.pauseMonitor) {
			lane.pauseMonitor.notifyAll();
		}

		jdbcTemplate.update("UPDATE agents SET status = 'ACTIVE' WHERE agent_id = ?", agent.agentId());
		lane.logs.append("RUNNER", "Agent resumed -> ACTIVE");

		eventBus.emit(
				ArbiterEventType.AGENT_RESUMED,
				agent.agentId(),
				null,
				agent.repoPath(),
				null,
				"Resumed agent " + agent.agentId(),
				null,
				Map.of()
		);

		auditLedgerService.record(
				agent.repoPath(),
				agent.agentId(),
				"operator",
				AuditAction.AGENT_RESUMED,
				"ACTIVE",
				agent.branchName(),
				Map.of()
		);

		return gitWorktreeService.getAgent(agent.agentId());
	}

	public AgentRecord resumeAgentIfFrozen(String agentId) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		if ("FROZEN".equals(agent.status())) {
			return resumeAgent(agentId);
		}
		return agent;
	}

	public AgentRecord completeAgent(String agentId) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		AgentLaneHandle lane = lanes.get(agent.agentId());
		if (lane != null) {
			lane.frozen.set(false);
			synchronized (lane.pauseMonitor) {
				lane.pauseMonitor.notifyAll();
			}
		}
		int updated = jdbcTemplate.update(
				"UPDATE agents SET status = 'COMPLETED' WHERE agent_id = ? AND status IN ('ACTIVE', 'FROZEN')",
				agent.agentId()
		);
		if (updated > 0) {
			eventBus.emit(
					ArbiterEventType.AGENT_COMPLETED,
					agent.agentId(),
					null,
					agent.repoPath(),
					null,
					"Agent " + agent.agentId() + " marked completed",
					null,
					Map.of()
			);
			auditLedgerService.record(
					agent.repoPath(),
					agent.agentId(),
					"operator",
					AuditAction.AGENT_COMPLETED,
					"COMPLETED",
					agent.branchName(),
					Map.of()
			);
		}
		return gitWorktreeService.getAgent(agent.agentId());
	}

	@EventListener
	public void onCollisionDetected(CollisionDetectedEvent event) {
		ConflictRecord conflict = event.conflict();
		String collidingAgentId = conflict.collidingAgentId();

		freezeAgentStateOnly(
				collidingAgentId,
				"Auto-frozen on " + conflict.conflictType() + " collision with " + conflict.ownerAgentId()
						+ " in " + conflict.filePath(),
				conflict
		);
		long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - event.scanStartNanos()));

		Map<String, Object> detectedMeta = new LinkedHashMap<>();
		detectedMeta.put("ownerAgentId", conflict.ownerAgentId());
		detectedMeta.put("collidingAgentId", collidingAgentId);
		detectedMeta.put("ownerRange", conflict.ownerRange());
		detectedMeta.put("collidingRange", conflict.collidingRange());
		detectedMeta.put("conflictType", conflict.conflictType());
		if (conflict.symbolName() != null) {
			detectedMeta.put("symbolName", conflict.symbolName());
		}
		if (conflict.relatedFilePath() != null) {
			detectedMeta.put("relatedFilePath", conflict.relatedFilePath());
		}

		eventBus.emit(
				ArbiterEventType.CONFLICT_DETECTED,
				collidingAgentId,
				conflict.conflictId(),
				conflict.repoPath(),
				conflict.filePath(),
				"Collision (" + conflict.conflictType() + ") detected on " + conflict.filePath()
						+ ": owner=" + conflict.ownerAgentId()
						+ " [" + conflict.ownerRange() + "] vs colliding=" + collidingAgentId
						+ " [" + conflict.collidingRange() + "]",
				latencyMs,
				detectedMeta
		);

		Map<String, Object> frozenMeta = new LinkedHashMap<>();
		frozenMeta.put("reason", "collision_auto_freeze");
		frozenMeta.put("ownerAgentId", conflict.ownerAgentId());
		frozenMeta.put("conflictType", conflict.conflictType());
		if (conflict.symbolName() != null) {
			frozenMeta.put("symbolName", conflict.symbolName());
		}
		if (conflict.relatedFilePath() != null) {
			frozenMeta.put("relatedFilePath", conflict.relatedFilePath());
		}

		eventBus.emit(
				ArbiterEventType.AGENT_FROZEN,
				collidingAgentId,
				conflict.conflictId(),
				conflict.repoPath(),
				conflict.filePath(),
				"Auto-froze colliding agent " + collidingAgentId + " on " + conflict.filePath(),
				latencyMs,
				frozenMeta
		);

		auditLedgerService.record(
				conflict.repoPath(),
				collidingAgentId,
				"watcher",
				AuditAction.AGENT_FROZEN,
				"FROZEN",
				conflict.filePath(),
				frozenMeta
		);
	}

	@EventListener
	public void onPolicyViolationDetected(PolicyViolationDetectedEvent event) {
		PolicyViolationRecord violation = event.violation();
		if (violation == null) {
			return;
		}
		AgentRecord beforeFreeze = gitWorktreeService.getAgent(violation.agentId());
		boolean wasAlreadyFrozen = "FROZEN".equals(beforeFreeze.status());

		freezeAgentStateOnly(
				violation.agentId(),
				"Auto-frozen on policy " + violation.ruleType().name() + " violation: " + violation.detail(),
				null
		);

		long latencyMs = event.scanStartNanos() > 0
				? Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - event.scanStartNanos()))
				: Math.max(0L, event.latencyMs());

		Map<String, Object> detectedMeta = PolicyEnforcementService.redactedEventMetadata(violation);
		if (event.rollbackSnapshotId() != null && !event.rollbackSnapshotId().isBlank()) {
			detectedMeta.put("rollbackSnapshotId", event.rollbackSnapshotId());
		}

		eventBus.emit(
				ArbiterEventType.POLICY_VIOLATION_DETECTED,
				violation.agentId(),
				null,
				violation.repoPath(),
				violation.filePath(),
				"Policy " + violation.action().name() + " (" + violation.ruleType().name() + "): " + violation.detail(),
				latencyMs,
				detectedMeta
		);

		if (!wasAlreadyFrozen) {
			Map<String, Object> frozenMeta = new LinkedHashMap<>();
			frozenMeta.put("reason", "policy_" + violation.action().name().toLowerCase(Locale.ROOT)
					+ ":" + violation.ruleType().name());
			frozenMeta.put("violationId", violation.violationId());
			frozenMeta.put("ruleType", violation.ruleType().name());
			frozenMeta.put("action", violation.action().name());
			if (event.rollbackSnapshotId() != null && !event.rollbackSnapshotId().isBlank()) {
				frozenMeta.put("rollbackSnapshotId", event.rollbackSnapshotId());
			}

			eventBus.emit(
					ArbiterEventType.AGENT_FROZEN,
					violation.agentId(),
					null,
					violation.repoPath(),
					violation.filePath(),
					"Auto-froze agent " + violation.agentId() + " on " + violation.ruleType().name() + " violation",
					latencyMs,
					frozenMeta
			);

			auditLedgerService.record(
					violation.repoPath(),
					violation.agentId(),
					"policy-engine",
					AuditAction.AGENT_FROZEN,
					"FROZEN",
					violation.filePath(),
					frozenMeta
			);
		}
	}

	@EventListener
	public void onAgentDeleting(AgentDeletingEvent event) {
		AgentLaneHandle lane = lanes.remove(event.agentId());
		if (lane != null) {
			cancelLaneInternal(lane);
		}
	}

	private AgentRecord freezeAgentInternal(String agentId, String reason, Long latencyMs, ConflictRecord conflict) {
		AgentRecord updated = freezeAgentStateOnly(agentId, reason, conflict);
		String message = (reason != null && !reason.isBlank())
				? reason
				: "Froze agent " + updated.agentId();
		eventBus.emit(
				ArbiterEventType.AGENT_FROZEN,
				updated.agentId(),
				conflict != null ? conflict.conflictId() : null,
				updated.repoPath(),
				conflict != null ? conflict.filePath() : null,
				message,
				latencyMs,
				Map.of("reason", message)
		);
		auditLedgerService.record(
				updated.repoPath(),
				updated.agentId(),
				"operator",
				AuditAction.AGENT_FROZEN,
				"FROZEN",
				conflict != null ? conflict.filePath() : updated.branchName(),
				Map.of("reason", message)
		);
		return updated;
	}

	private AgentRecord freezeAgentStateOnly(String agentId, String reason, ConflictRecord conflict) {
		AgentRecord agent = gitWorktreeService.getAgent(agentId);
		AgentLaneHandle lane = getOrCreateLane(agent.agentId());

		lane.frozen.set(true);
		Process running = lane.activeProcess.getAndSet(null);
		if (running != null && running.isAlive()) {
			destroyProcessTree(running);
		}

		jdbcTemplate.update("UPDATE agents SET status = 'FROZEN' WHERE agent_id = ?", agent.agentId());
		String logMsg = (reason != null && !reason.isBlank()) ? reason : "Agent frozen";
		lane.logs.append("RUNNER", "FROZEN: " + logMsg);

		return gitWorktreeService.getAgent(agent.agentId());
	}

	private void markAgentCompleted(AgentRecord agent) {
		int updated = jdbcTemplate.update(
				"UPDATE agents SET status = 'COMPLETED' WHERE agent_id = ? AND status = 'ACTIVE'",
				agent.agentId()
		);
		if (updated > 0) {
			eventBus.emit(
					ArbiterEventType.AGENT_COMPLETED,
					agent.agentId(),
					null,
					agent.repoPath(),
					null,
					"Agent " + agent.agentId() + " completed work",
					null,
					Map.of()
			);
			auditLedgerService.record(
					agent.repoPath(),
					agent.agentId(),
					"runner",
					AuditAction.AGENT_COMPLETED,
					"COMPLETED",
					agent.branchName(),
					Map.of()
			);
		}
	}

	private AgentLaneHandle getOrCreateLane(String agentId) {
		return lanes.computeIfAbsent(agentId, AgentLaneHandle::new);
	}

	private static void cancelLaneInternal(AgentLaneHandle lane) {
		lane.cancelled.set(true);
		lane.frozen.set(false);
		synchronized (lane.pauseMonitor) {
			lane.pauseMonitor.notifyAll();
		}
		Process active = lane.activeProcess.getAndSet(null);
		if (active != null && active.isAlive()) {
			destroyProcessTree(active);
		}
		Future<?> future = lane.future.get();
		if (future != null) {
			future.cancel(true);
		}
	}

	private static void destroyProcessTree(Process process) {
		process.descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroyForcibly();
	}

}

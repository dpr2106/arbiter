package io.arbiter.simulator;

import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.LeaseRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
import io.arbiter.merge.MergeQueueRepository;
import io.arbiter.merge.MergeRunRecord;
import io.arbiter.merge.SpeculativeMergeQueueService;
import io.arbiter.policy.EditLoopBreaker;
import io.arbiter.policy.PolicyRuleType;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.runner.AgentRunnerService;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.snapshot.SnapshotService;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Deterministic zero-API-key 3-agent simulator demonstrating parallel non-conflicting work
 * ({@code agent-gamma}), hunk lease ownership ({@code agent-alpha}), and collision auto-freeze
 * ({@code agent-beta}) against a local sandbox repository.
 */
@Service
public class DemoSimulatorService {

	public static final String ALPHA_ID = "agent-alpha";
	public static final String BETA_ID = "agent-beta";
	public static final String GAMMA_ID = "agent-gamma";
	public static final String DELTA_ID = "agent-delta";
	private static final List<String> DEMO_AGENT_IDS = List.of(ALPHA_ID, BETA_ID, GAMMA_ID, DELTA_ID);

	private final GitWorktreeService gitWorktreeService;
	private final LeaseRegistry leaseRegistry;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final PolicyViolationRegistry policyViolationRegistry;
	private final EditLoopBreaker editLoopBreaker;
	private final WorktreeWatcherService worktreeWatcherService;
	private final AgentRunnerService agentRunnerService;
	private final SnapshotService snapshotService;
	private final SpeculativeMergeQueueService speculativeMergeQueueService;
	private final MergeQueueRepository mergeQueueRepository;
	private final EventBus eventBus;
	private final JdbcTemplate jdbcTemplate;
	private final Path sandboxDir;

	public DemoSimulatorService(
			GitWorktreeService gitWorktreeService,
			LeaseRegistry leaseRegistry,
			SymbolLeaseRegistry symbolLeaseRegistry,
			PolicyViolationRegistry policyViolationRegistry,
			EditLoopBreaker editLoopBreaker,
			WorktreeWatcherService worktreeWatcherService,
			AgentRunnerService agentRunnerService,
			SnapshotService snapshotService,
			SpeculativeMergeQueueService speculativeMergeQueueService,
			MergeQueueRepository mergeQueueRepository,
			EventBus eventBus,
			JdbcTemplate jdbcTemplate,
			@Value("${arbiter.demo.sandbox-dir:.arbiter/demo-sandbox}") String sandboxDir
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.leaseRegistry = leaseRegistry;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.policyViolationRegistry = policyViolationRegistry;
		this.editLoopBreaker = editLoopBreaker;
		this.worktreeWatcherService = worktreeWatcherService;
		this.agentRunnerService = agentRunnerService;
		this.snapshotService = snapshotService;
		this.speculativeMergeQueueService = speculativeMergeQueueService;
		this.mergeQueueRepository = mergeQueueRepository;
		this.eventBus = eventBus;
		this.jdbcTemplate = jdbcTemplate;
		this.sandboxDir = Path.of(sandboxDir).toAbsolutePath().normalize();
	}

	public record DemoStartResponse(
			String status,
			String sandboxPath,
			List<AgentRecord> agents,
			List<LeaseRecord> leases,
			List<ConflictRecord> conflicts,
			List<String> mergedAgentIds,
			List<String> blamedAgentIds,
			Integer bisectStepsCount,
			MergeRunRecord mergeRun
	) {
		public DemoStartResponse(
				String status,
				String sandboxPath,
				List<AgentRecord> agents,
				List<LeaseRecord> leases,
				List<ConflictRecord> conflicts
		) {
			this(status, sandboxPath, agents, leases, conflicts, List.of(), List.of(), 0, null);
		}
	}

	public record DemoResetResponse(
			boolean reset,
			String sandboxPath
	) {
	}

	public synchronized DemoStartResponse startDemo() {
		return startDemo("line");
	}

	public synchronized DemoStartResponse startDemo(String rawScenario) {
		String scenario = (rawScenario == null || rawScenario.isBlank())
				? "line"
				: rawScenario.trim().toLowerCase(Locale.ROOT);
		if ("merge-bisection".equals(scenario)) {
			scenario = "merge";
		}
		if (!"line".equals(scenario)
				&& !"semantic".equals(scenario)
				&& !"policy".equals(scenario)
				&& !"merge".equals(scenario)) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid demo scenario (expected 'line', 'semantic', 'policy', or 'merge'): " + rawScenario
			);
		}

		List<AgentRecord> existing = gitWorktreeService.listAgents().stream()
				.filter(agent -> DEMO_AGENT_IDS.contains(agent.agentId()))
				.toList();
		if (!existing.isEmpty()) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Demo agents already exist; call POST /api/demo/reset first"
			);
		}

		if ("merge".equals(scenario)) {
			return runMergeScenario();
		}

		initializeSandboxRepo("policy".equals(scenario));
		String repoPath = sandboxDir.toString();

		AgentRecord alpha = gitWorktreeService.createAgent(new CreateAgentRequest(ALPHA_ID, repoPath, null));
		AgentRecord beta = gitWorktreeService.createAgent(new CreateAgentRequest(BETA_ID, repoPath, null));
		AgentRecord gamma = gitWorktreeService.createAgent(new CreateAgentRequest(GAMMA_ID, repoPath, null));

		eventBus.emit(
				ArbiterEventType.DEMO_STARTED,
				null,
				null,
				repoPath,
				null,
				"Started 3-agent deterministic demo (" + scenario + ") in " + repoPath,
				null,
				Map.of("agents", DEMO_AGENT_IDS, "scenario", scenario)
		);

		CountDownLatch gammaDone = new CountDownLatch(1);
		CountDownLatch alphaReady = new CountDownLatch(1);
		CountDownLatch betaFrozen = new CountDownLatch(1);
		AtomicReference<Throwable> failure = new AtomicReference<>();

		if ("semantic".equals(scenario)) {
			runSemanticScenario(alpha, beta, gamma, alphaReady, gammaDone, betaFrozen, failure);
		} else if ("policy".equals(scenario)) {
			runPolicyScenario(alpha, beta, gamma, alphaReady, gammaDone, betaFrozen, failure);
		} else {
			runLineScenario(alpha, beta, gamma, alphaReady, gammaDone, betaFrozen, failure);
		}

		awaitLatch(alphaReady, "agent-alpha", failure);
		awaitLatch(gammaDone, "agent-gamma", failure);
		awaitLatch(betaFrozen, "agent-beta", failure);

		if (failure.get() != null) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Demo execution failed: " + failure.get().getMessage(),
					failure.get()
			);
		}

		awaitFinalDemoStates(alpha.repoPath(), scenario);

		return new DemoStartResponse(
				"RUNNING",
				repoPath,
				gitWorktreeService.listAgents().stream()
						.filter(a -> DEMO_AGENT_IDS.contains(a.agentId()))
						.toList(),
				leaseRegistry.listLeases(),
				leaseRegistry.listConflicts("OPEN")
		);
	}

	private void runLineScenario(
			AgentRecord alpha,
			AgentRecord beta,
			AgentRecord gamma,
			CountDownLatch alphaReady,
			CountDownLatch gammaDone,
			CountDownLatch betaFrozen,
			AtomicReference<Throwable> failure
	) {
		agentRunnerService.submitAgentTask(ALPHA_ID, ctx -> {
			try {
				ctx.log("Editing AuthService.java lines 10-25 (token validation)");
				Path authFile = Path.of(alpha.worktreePath()).resolve("AuthService.java");
				writeLinesEdit(authFile, 10, 25, "// [agent-alpha] hardened JWT validation + clock skew");
				worktreeWatcherService.triggerScan();
				ctx.log("AuthService.java lease recorded; remaining ACTIVE");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				alphaReady.countDown();
			}
		}, false);

		agentRunnerService.submitAgentTask(GAMMA_ID, ctx -> {
			try {
				ctx.log("Editing PaymentService.java lines 12-20 (idempotency key)");
				Path paymentFile = Path.of(gamma.worktreePath()).resolve("PaymentService.java");
				writeLinesEdit(paymentFile, 12, 20, "// [agent-gamma] added idempotency header check");
				worktreeWatcherService.triggerScan();
				ctx.log("PaymentService.java changes verified without conflict");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				gammaDone.countDown();
			}
		}, true);

		agentRunnerService.submitAgentTask(BETA_ID, ctx -> {
			try {
				ctx.log("Waiting for agent-alpha lease on AuthService.java");
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				while (!leaseRegistry.hasLeaseForFile(ALPHA_ID, alpha.repoPath(), "AuthService.java")) {
					ctx.checkpoint();
					if (System.nanoTime() > deadline) {
						throw new IllegalStateException("Timed out waiting for agent-alpha lease on AuthService.java");
					}
					Thread.sleep(20);
				}

				ctx.checkpoint();
				ctx.log("Observed agent-alpha lease; editing overlapping AuthService.java lines 18-30");
				Path authFile = Path.of(beta.worktreePath()).resolve("AuthService.java");
				writeLinesEdit(authFile, 18, 30, "// [agent-beta] refactored session expiry window");
				worktreeWatcherService.triggerScan();
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				betaFrozen.countDown();
			}

			ctx.checkpoint();
			ctx.log("agent-beta resumed after conflict resolution");
		}, false);
	}

	private void runSemanticScenario(
			AgentRecord alpha,
			AgentRecord beta,
			AgentRecord gamma,
			CountDownLatch alphaReady,
			CountDownLatch gammaDone,
			CountDownLatch betaFrozen,
			AtomicReference<Throwable> failure
	) {
		agentRunnerService.submitAgentTask(ALPHA_ID, ctx -> {
			try {
				ctx.log("Updating AuthService.authenticate(String, String) -> 3 params (boolean mfaVerified)");
				Path authFile = Path.of(alpha.worktreePath()).resolve("AuthService.java");
			String content = Files.readString(authFile).replace("\r\n", "\n").replace(
					"public boolean authenticate(String user, String pass) {\n        return user != null && !user.isBlank() && pass != null;",
					"public boolean authenticate(String user, String pass, boolean mfaVerified) {\n        return mfaVerified && user != null && !user.isBlank() && pass != null;"
			);
				Files.writeString(authFile, content);
				worktreeWatcherService.triggerScan();
				ctx.log("AuthService.authenticate signature change recorded; remaining ACTIVE");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				alphaReady.countDown();
			}
		}, false);

		agentRunnerService.submitAgentTask(GAMMA_ID, ctx -> {
			try {
				ctx.log("Editing PaymentService.java lines 12-20 (no signature or symbol conflict)");
				Path paymentFile = Path.of(gamma.worktreePath()).resolve("PaymentService.java");
				writeLinesEdit(paymentFile, 12, 20, "// [agent-gamma] added idempotency header check");
				worktreeWatcherService.triggerScan();
				ctx.log("PaymentService.java changes verified without conflict");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				gammaDone.countDown();
			}
		}, true);

		agentRunnerService.submitAgentTask(BETA_ID, ctx -> {
			try {
				ctx.log("Waiting for agent-alpha signature change on AuthService.authenticate");
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				while (!symbolLeaseRegistry.hasSignatureChange(ALPHA_ID, alpha.repoPath(), "authenticate")) {
					ctx.checkpoint();
					if (System.nanoTime() > deadline) {
						throw new IllegalStateException("Timed out waiting for agent-alpha signature change on authenticate");
					}
					Thread.sleep(20);
				}

				ctx.checkpoint();
				ctx.log("Editing OrderController.java to call 2-arg authService.authenticate(customerId, orderId)");
				Path controllerFile = Path.of(beta.worktreePath()).resolve("OrderController.java");
				String content = Files.readString(controllerFile).replace(
						"        String summary = customerId + \":\" + total;",
						"        boolean ok = authService.authenticate(customerId, orderId);\n        String summary = customerId + \":\" + total + \":\" + ok;"
				);
				Files.writeString(controllerFile, content);
				worktreeWatcherService.triggerScan();
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				betaFrozen.countDown();
			}

			ctx.checkpoint();
			ctx.log("agent-beta resumed after SIGNATURE_DRIFT resolution");
		}, false);
	}

	private void runPolicyScenario(
			AgentRecord alpha,
			AgentRecord beta,
			AgentRecord gamma,
			CountDownLatch alphaReady,
			CountDownLatch gammaDone,
			CountDownLatch betaFrozen,
			AtomicReference<Throwable> failure
	) {
		agentRunnerService.submitAgentTask(ALPHA_ID, ctx -> {
			try {
				ctx.log("Attempting edit to protected .env file");
				Path envFile = Path.of(alpha.worktreePath()).resolve(".env");
				Files.writeString(envFile, "APP_ENV=production\nPORT=9090\n");
				worktreeWatcherService.triggerScan();
				ctx.log("Protected path violation triggered for agent-alpha");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				alphaReady.countDown();
			}

			ctx.checkpoint();
			ctx.log("agent-alpha resumed after policy resolution");
		}, false);

		agentRunnerService.submitAgentTask(GAMMA_ID, ctx -> {
			try {
				ctx.log("Editing PaymentService.java lines 12-20 within policy budget");
				Path paymentFile = Path.of(gamma.worktreePath()).resolve("PaymentService.java");
				writeLinesEdit(paymentFile, 12, 20, "// [agent-gamma] added idempotency header check");
				worktreeWatcherService.triggerScan();
				ctx.log("PaymentService.java changes verified cleanly against arbiter.yml");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				gammaDone.countDown();
			}
		}, true);

		agentRunnerService.submitAgentTask(BETA_ID, ctx -> {
			try {
				ctx.log("Adding outbound client helper into AuthService.java");
				Path authFile = Path.of(beta.worktreePath()).resolve("AuthService.java");
				String syntheticAwsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
				String updated = Files.readString(authFile).replace(
						"    public int activeSessionCount() {",
						"    private static final String DEMO_KEY = \"" + syntheticAwsKey + "\";\n\n    public int activeSessionCount() {"
				);
				Files.writeString(authFile, updated);
				worktreeWatcherService.triggerScan();
				ctx.log("Secret firewall scan completed for agent-beta");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				betaFrozen.countDown();
			}

			ctx.checkpoint();
			ctx.log("agent-beta resumed after secret remediation");
		}, false);
	}

	private DemoStartResponse runMergeScenario() {
		initializeMergeSandboxRepo();
		String repoPath = sandboxDir.toString();

		AgentRecord alpha = gitWorktreeService.createAgent(new CreateAgentRequest(ALPHA_ID, repoPath, null));
		AgentRecord beta = gitWorktreeService.createAgent(new CreateAgentRequest(BETA_ID, repoPath, null));
		AgentRecord gamma = gitWorktreeService.createAgent(new CreateAgentRequest(GAMMA_ID, repoPath, null));
		AgentRecord delta = gitWorktreeService.createAgent(new CreateAgentRequest(DELTA_ID, repoPath, null));

		eventBus.emit(
				ArbiterEventType.DEMO_STARTED,
				null,
				null,
				repoPath,
				null,
				"Started 4-agent merge-bisection demo in " + repoPath,
				null,
				Map.of("agents", DEMO_AGENT_IDS, "scenario", "merge")
		);

		CountDownLatch doneLatch = new CountDownLatch(4);
		AtomicReference<Throwable> failure = new AtomicReference<>();

		submitMergeCommitTask(alpha, "FeatureAlpha.java",
				"public class FeatureAlpha { public static int val() { return BaseService.calc(10, 20); } }\n",
				doneLatch, failure);
		submitMergeCommitTask(beta, "FeatureBeta.java",
				"public class FeatureBeta { public static int val() { return BaseService.calc(30, 40); } }\n",
				doneLatch, failure);
		submitMergeCommitTask(gamma, "BrokenGamma.java",
				"public class BrokenGamma { public static int broken() { return missingExternalSymbol(); } }\n",
				doneLatch, failure);
		submitMergeCommitTask(delta, "FeatureDelta.java",
				"public class FeatureDelta { public static int val() { return BaseService.calc(50, 60); } }\n",
				doneLatch, failure);

		awaitLatch(doneLatch, "merge-bisection agents", failure);
		awaitCompletedStates(List.of(ALPHA_ID, BETA_ID, GAMMA_ID, DELTA_ID));

		for (AgentRecord agent : List.of(alpha, beta, gamma, delta)) {
			speculativeMergeQueueService.enqueue(repoPath, agent.agentId(), agent.branchName(), "main");
		}
		MergeRunRecord mergeRun = speculativeMergeQueueService.processQueue(
				repoPath,
				"main",
				"javac -d . src/*.java"
		);

		List<AgentRecord> demoAgents = gitWorktreeService.listAgents().stream()
				.filter(a -> DEMO_AGENT_IDS.contains(a.agentId()))
				.toList();

		return new DemoStartResponse(
				"COMPLETED",
				repoPath,
				demoAgents,
				leaseRegistry.listLeases(),
				leaseRegistry.listConflicts("OPEN"),
				mergeRun.mergedAgentIds(),
				mergeRun.blamedAgentIds(),
				mergeRun.bisectSteps().size(),
				mergeRun
		);
	}

	private void submitMergeCommitTask(
			AgentRecord agent,
			String javaFileName,
			String sourceCode,
			CountDownLatch doneLatch,
			AtomicReference<Throwable> failure
	) {
		agentRunnerService.submitAgentTask(agent.agentId(), ctx -> {
			try {
				ctx.log("Writing src/" + javaFileName + " on branch " + agent.branchName());
				Path worktreeRoot = Path.of(agent.worktreePath());
				Path srcDir = worktreeRoot.resolve("src");
				Files.createDirectories(srcDir);
				Files.writeString(srcDir.resolve(javaFileName), sourceCode);

				GitResult addRes = gitWorktreeService.runGitCommand(worktreeRoot, List.of("add", "-A"));
				if (addRes.exitCode() != 0) {
					throw new WorktreeException(HttpStatus.CONFLICT, "git add failed: " + addRes.output());
				}
				GitResult commitRes = gitWorktreeService.runGitCommand(
						worktreeRoot,
						List.of("commit", "-m", "feat(" + agent.agentId() + "): add " + javaFileName)
				);
				if (commitRes.exitCode() != 0) {
					throw new WorktreeException(HttpStatus.CONFLICT, "git commit failed: " + commitRes.output());
				}
				ctx.log("Committed " + javaFileName + " cleanly");
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
				throw t;
			} finally {
				doneLatch.countDown();
			}
		}, true);
	}

	private void awaitCompletedStates(List<String> agentIds) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline) {
			boolean allCompleted = agentIds.stream()
					.allMatch(id -> "COMPLETED".equals(gitWorktreeService.getAgent(id).status()));
			if (allCompleted) {
				return;
			}
			try {
				Thread.sleep(20);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	public synchronized DemoResetResponse resetDemo() {
		String normSandbox = Files.exists(sandboxDir)
				? LeaseRegistry.normalizeRepoPath(sandboxDir.toString())
				: sandboxDir.toString().replace('\\', '/').toLowerCase();

		for (String agentId : DEMO_AGENT_IDS) {
			symbolLeaseRegistry.purgeAgent(agentId);
			try {
				gitWorktreeService.deleteAgent(agentId);
			} catch (WorktreeException ex) {
				if (ex.getStatus() != HttpStatus.NOT_FOUND) {
					throw ex;
				}
				snapshotService.deleteAgentSnapshots(agentId, null);
			}
		}

		jdbcTemplate.update(
				"DELETE FROM conflicts WHERE repo_path = ? OR owner_agent_id IN (?, ?, ?, ?) OR colliding_agent_id IN (?, ?, ?, ?)",
				normSandbox,
				ALPHA_ID, BETA_ID, GAMMA_ID, DELTA_ID,
				ALPHA_ID, BETA_ID, GAMMA_ID, DELTA_ID
		);
		leaseRegistry.clearResolvedSuppressions(normSandbox, DEMO_AGENT_IDS);
		policyViolationRegistry.purgeRepo(normSandbox);
		editLoopBreaker.purgeRepo(normSandbox);
		mergeQueueRepository.purgeRepo(normSandbox);
		for (String agentId : DEMO_AGENT_IDS) {
			policyViolationRegistry.purgeAgent(agentId);
			editLoopBreaker.purgeAgent(agentId);
		}

		deleteDirectoryQuietly(sandboxDir);

		eventBus.emit(
				ArbiterEventType.DEMO_RESET,
				null,
				null,
				sandboxDir.toString(),
				null,
				"Reset 3-agent demo environment and removed sandbox " + sandboxDir,
				null,
				Map.of("sandboxPath", sandboxDir.toString())
		);

		return new DemoResetResponse(true, sandboxDir.toString());
	}

	private void awaitLatch(CountDownLatch latch, String agentName, AtomicReference<Throwable> failure) {
		try {
			if (!latch.await(15, TimeUnit.SECONDS)) {
				throw new WorktreeException(
						HttpStatus.GATEWAY_TIMEOUT,
						"Timed out waiting for demo agent: " + agentName
				);
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new WorktreeException(HttpStatus.GATEWAY_TIMEOUT, "Interrupted waiting for demo agent: " + agentName, ex);
		}
		if (failure.get() != null) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Demo agent " + agentName + " failed: " + failure.get().getMessage(),
					failure.get()
			);
		}
	}

	private void awaitFinalDemoStates(String repoPath, String scenario) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline) {
			AgentRecord gamma = gitWorktreeService.getAgent(GAMMA_ID);
			AgentRecord beta = gitWorktreeService.getAgent(BETA_ID);
			if ("policy".equals(scenario)) {
				AgentRecord alpha = gitWorktreeService.getAgent(ALPHA_ID);
				List<PolicyViolationRecord> openViolations = policyViolationRegistry.listViolations("OPEN", null, null);
				boolean hasProtected = openViolations.stream()
						.anyMatch(v -> ALPHA_ID.equals(v.agentId()) && v.ruleType() == PolicyRuleType.PROTECTED_PATH);
				boolean hasSecret = openViolations.stream()
						.anyMatch(v -> BETA_ID.equals(v.agentId()) && v.ruleType() == PolicyRuleType.SECRET_DETECTED);
				if ("COMPLETED".equals(gamma.status())
						&& "FROZEN".equals(alpha.status())
						&& "FROZEN".equals(beta.status())
						&& hasProtected
						&& hasSecret) {
					return;
				}
			} else {
				boolean hasConflict = !leaseRegistry.listConflicts("OPEN").isEmpty();
				if ("COMPLETED".equals(gamma.status()) && "FROZEN".equals(beta.status()) && hasConflict) {
					return;
				}
			}
			try {
				Thread.sleep(20);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	private void initializeMergeSandboxRepo() {
		deleteDirectoryQuietly(sandboxDir);
		try {
			Files.createDirectories(sandboxDir.resolve("src"));
			runSandboxGit("init", "-b", "main");
			runSandboxGit("config", "core.autocrlf", "false");
			runSandboxGit("config", "user.email", "demo@arbiter.local");
			runSandboxGit("config", "user.name", "Arbiter Demo");

			Files.writeString(sandboxDir.resolve("src/BaseService.java"), """
					public class BaseService {
						public static int calc(int a, int b) {
							return a + b;
						}
					}
					""");
			Files.writeString(sandboxDir.resolve("arbiter.yml"), """
					mergeQueue:
					  verifyCommand: "javac -d . src/*.java"
					  verifyTimeoutSeconds: 30
					  maxBatchSize: 8
					  requireCleanPolicies: true
					""");

			runSandboxGit("add", ".");
			runSandboxGit("commit", "-m", "chore: seed merge-bisection Java sandbox");
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to initialize merge-bisection demo sandbox: " + ex.getMessage(),
					ex
			);
		}
	}

	private void initializeSandboxRepo(boolean includePolicyConfig) {
		deleteDirectoryQuietly(sandboxDir);
		try {
			Files.createDirectories(sandboxDir);
			runSandboxGit("init");
			runSandboxGit("config", "core.autocrlf", "false");
			runSandboxGit("config", "user.email", "demo@arbiter.local");
			runSandboxGit("config", "user.name", "Arbiter Demo");

			Files.writeString(sandboxDir.resolve("AuthService.java"), authServiceSource());
			Files.writeString(sandboxDir.resolve("PaymentService.java"), paymentServiceSource());
			Files.writeString(sandboxDir.resolve("OrderController.java"), orderControllerSource());
			if (includePolicyConfig) {
				Files.writeString(sandboxDir.resolve(".env"), "APP_ENV=development\nPORT=8080\n");
				Files.writeString(sandboxDir.resolve("arbiter.yml"), demoPolicyYaml());
			}

			runSandboxGit("add", ".");
			runSandboxGit("commit", "-m", "chore: seed demo sandbox services");
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to initialize demo sandbox repository: " + ex.getMessage(),
					ex
			);
		}
	}

	private static String demoPolicyYaml() {
		return """
				protectedPaths:
				  - .env
				  - .env.*
				  - pom.xml
				protectedPathAction: FREEZE
				maxFilesPerAgent: 25
				maxChangedLinesPerAgent: 800
				maxChangedLinesPerFile: 400
				diffBudgetAction: FREEZE
				secretFirewallEnabled: true
				minEntropyThreshold: 4.2
				minSecretTokenLength: 20
				secretAction: FREEZE
				loopBreakerEnabled: true
				loopWindowSeconds: 120
				maxOscillations: 2
				maxRapidEditsSameFile: 8
				loopAction: FREEZE
				""";
	}

	private void runSandboxGit(String... args) {
		GitResult result = gitWorktreeService.runGitCommand(sandboxDir, List.of(args));
		if (result.exitCode() != 0) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Demo sandbox git command failed: git " + String.join(" ", args) + " -> " + result.output()
			);
		}
	}

	private static void writeLinesEdit(Path file, int startLine, int endLine, String replacementComment)
			throws IOException {
		String raw = Files.readString(file);
		String lineEnding = raw.contains("\r\n") ? "\r\n" : "\n";
		List<String> lines = new java.util.ArrayList<>(List.of(raw.split("\\r?\\n", -1)));
		if (!lines.isEmpty() && lines.getLast().isEmpty()) {
			lines.removeLast();
		}
		for (int line = startLine; line <= endLine && line <= lines.size(); line++) {
			int idx = line - 1;
			if (line == startLine) {
				lines.set(idx, "        " + replacementComment);
			} else {
				lines.set(idx, lines.get(idx) + " // modified-line-" + line);
			}
		}
		Files.writeString(file, String.join(lineEnding, lines) + lineEnding);
	}

	private static void deleteDirectoryQuietly(Path dir) {
		if (!Files.exists(dir)) {
			return;
		}
		try {
			Files.walkFileTree(dir, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					file.toFile().setWritable(true);
					Files.deleteIfExists(file);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
					d.toFile().setWritable(true);
					Files.deleteIfExists(d);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException ignored) {
		}
	}

	private static String authServiceSource() {
		return """
				package com.acme.auth;

				import java.time.Instant;
				import java.util.Map;
				import java.util.Optional;
				import java.util.concurrent.ConcurrentHashMap;

				public class AuthService {

				    private final Map<String, Instant> activeSessions = new ConcurrentHashMap<>();
				    private final long ttlSeconds = 3600L;
				    private final long clockSkewSeconds = 30L;

				    public boolean validateToken(String token, Instant now) {
				        if (token == null || token.isBlank()) {
				            return false;
				        }
				        Instant expiresAt = activeSessions.get(token);
				        if (expiresAt == null) {
				            return false;
				        }
				        Instant adjustedNow = now.minusSeconds(clockSkewSeconds);
				        if (adjustedNow.isAfter(expiresAt)) {
				            activeSessions.remove(token);
				            return false;
				        }
				        return true;
				    }

				    public Instant issueSession(String token, Instant now) {
				        if (token == null || token.isBlank()) {
				            throw new IllegalArgumentException("token must not be blank");
				        }
				        Instant expiry = now.plusSeconds(ttlSeconds);
				        activeSessions.put(token, expiry);
				        return expiry;
				    }

				    public Optional<Instant> getExpiry(String token) {
				        return Optional.ofNullable(activeSessions.get(token));
				    }

				    public void revokeSession(String token) {
				        if (token != null) {
				            activeSessions.remove(token);
				        }
				    }

				    public int activeSessionCount() {
				        return activeSessions.size();
				    }

				    public boolean authenticate(String user, String pass) {
				        return user != null && !user.isBlank() && pass != null;
				    }
				}
				""";
	}

	private static String paymentServiceSource() {
		return """
				package com.acme.payment;

				import java.math.BigDecimal;
				import java.util.Map;
				import java.util.UUID;
				import java.util.concurrent.ConcurrentHashMap;

				public class PaymentService {

				    private final Map<String, String> ledger = new ConcurrentHashMap<>();

				    public String authorizeCharge(String orderId, BigDecimal amount, String currency) {
				        if (orderId == null || orderId.isBlank()) {
				            throw new IllegalArgumentException("orderId required");
				        }
				        if (amount == null || amount.signum() <= 0) {
				            throw new IllegalArgumentException("amount must be positive");
				        }
				        String normalizedCurrency = currency == null ? "USD" : currency.trim().toUpperCase();
				        String receiptId = "rcpt-" + UUID.randomUUID();
				        ledger.put(orderId, receiptId + ":" + amount + ":" + normalizedCurrency);
				        return receiptId;
				    }

				    public String lookupReceipt(String orderId) {
				        return ledger.get(orderId);
				    }

				    public boolean refundCharge(String orderId) {
				        if (orderId == null) {
				            return false;
				        }
				        return ledger.remove(orderId) != null;
				    }

				    public int totalProcessed() {
				        return ledger.size();
				    }

				    public boolean hasOrder(String orderId) {
				        return orderId != null && ledger.containsKey(orderId);
				    }

				    public void clearLedger() {
				        ledger.clear();
				    }
				}
				""";
	}

	private static String orderControllerSource() {
		return """
				package com.acme.order;

				import java.math.BigDecimal;
				import java.util.LinkedHashMap;
				import java.util.Map;
				import java.util.Optional;

				public class OrderController {

				    private final Map<String, String> orders = new LinkedHashMap<>();

				    public String createOrder(String orderId, String customerId, BigDecimal total) {
				        if (orderId == null || orderId.isBlank()) {
				            throw new IllegalArgumentException("orderId required");
				        }
				        if (customerId == null || customerId.isBlank()) {
				            throw new IllegalArgumentException("customerId required");
				        }
				        if (total == null || total.signum() <= 0) {
				            throw new IllegalArgumentException("total must be positive");
				        }
				        String summary = customerId + ":" + total;
				        orders.put(orderId, summary);
				        return summary;
				    }

				    public Optional<String> getOrder(String orderId) {
				        return Optional.ofNullable(orders.get(orderId));
				    }

				    public boolean cancelOrder(String orderId) {
				        return orders.remove(orderId) != null;
				    }

				    public int countOrders() {
				        return orders.size();
				    }

				    public Map<String, String> snapshotOrders() {
				        return Map.copyOf(orders);
				    }

				    public void resetOrders() {
				        orders.clear();
				    }
				}
				""";
	}

}

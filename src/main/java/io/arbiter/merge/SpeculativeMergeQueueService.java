package io.arbiter.merge;

import io.arbiter.audit.AuditAction;
import io.arbiter.audit.AuditLedgerService;
import io.arbiter.events.ArbiterEventType;
import io.arbiter.events.EventBus;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.policy.ArbiterPolicyConfig;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.policy.PolicyAction;
import io.arbiter.policy.PolicyViolationRecord;
import io.arbiter.policy.PolicyViolationRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Speculative merge queue with safety snapshots, policy gating, and O(log N) binary-split
 * build-blame bisection to merge passing batches while isolating failing or conflicting branches.
 */
@Service
public class SpeculativeMergeQueueService {

	private static final Pattern AGENT_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,40}$");
	private static final String DEFAULT_BASE_BRANCH = "main";

	private final MergeQueueRepository mergeQueueRepository;
	private final MergePreflightService preflightService;
	private final MergeVerificationRunner verificationRunner;
	private final GitWorktreeService gitWorktreeService;
	private final ArbiterPolicyLoader policyLoader;
	private final PolicyViolationRegistry policyViolationRegistry;
	private final EventBus eventBus;
	private final AuditLedgerService auditLedgerService;
	private final ConcurrentHashMap<String, ReentrantLock> repoLocks = new ConcurrentHashMap<>();

	@Autowired
	public SpeculativeMergeQueueService(
			MergeQueueRepository mergeQueueRepository,
			MergePreflightService preflightService,
			MergeVerificationRunner verificationRunner,
			GitWorktreeService gitWorktreeService,
			ArbiterPolicyLoader policyLoader,
			PolicyViolationRegistry policyViolationRegistry,
			EventBus eventBus,
			AuditLedgerService auditLedgerService
	) {
		this.mergeQueueRepository = mergeQueueRepository;
		this.preflightService = preflightService;
		this.verificationRunner = verificationRunner;
		this.gitWorktreeService = gitWorktreeService;
		this.policyLoader = policyLoader;
		this.policyViolationRegistry = policyViolationRegistry;
		this.eventBus = eventBus;
		this.auditLedgerService = auditLedgerService;
	}

	public SpeculativeMergeQueueService(
			MergeQueueRepository mergeQueueRepository,
			MergePreflightService preflightService,
			MergeVerificationRunner verificationRunner,
			GitWorktreeService gitWorktreeService,
			ArbiterPolicyLoader policyLoader,
			PolicyViolationRegistry policyViolationRegistry,
			EventBus eventBus
	) {
		this(
				mergeQueueRepository,
				preflightService,
				verificationRunner,
				gitWorktreeService,
				policyLoader,
				policyViolationRegistry,
				eventBus,
				null
		);
	}

	public MergeQueueEntry enqueue(String repoPath, String agentId, String branchName, String baseBranch) {
		String validAgentId = validateAgentId(agentId);
		MergePreflightService.validateRef(branchName, "branchName");
		String effectiveBase = (baseBranch == null || baseBranch.isBlank())
				? DEFAULT_BASE_BRANCH
				: baseBranch.trim();
		MergePreflightService.validateRef(effectiveBase, "baseBranch");

		Path repoRoot = resolveRepoRoot(repoPath);
		String repoKey = LeaseRegistry.normalizeRepoPath(repoRoot.toString());

		ensureLocalBranchExists(repoRoot, branchName.trim(), "branchName");
		ensureLocalBranchExists(repoRoot, effectiveBase, "baseBranch");

		ArbiterPolicyConfig policy = policyLoader.load(repoRoot);
		if (policy.mergeQueue().requireCleanPolicies()) {
			enforceCleanPolicyGate(repoKey, validAgentId);
		}

		MergeQueueEntry entry = mergeQueueRepository.enqueue(
				repoRoot.toString(),
				validAgentId,
				branchName.trim(),
				effectiveBase
		);
		emitQueueUpdated(entry, "Enqueued branch " + entry.branchName() + " onto " + effectiveBase);
		if (auditLedgerService != null) {
			auditLedgerService.record(
					repoRoot.toString(),
					validAgentId,
					"merge-queue",
					AuditAction.MERGE_ENQUEUED,
					"QUEUED",
					entry.branchName(),
					Map.of(
							"entryId", entry.entryId(),
							"baseBranch", entry.baseBranch(),
							"position", entry.position()
					)
			);
		}
		return entry;
	}

	public MergeQueueEntry cancel(String entryId) {
		MergeQueueEntry existing = mergeQueueRepository.getEntry(entryId);
		if (existing.status() != MergeQueueStatus.QUEUED) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Cannot cancel merge queue entry in status " + existing.status()
			);
		}
		MergeQueueEntry cancelled = mergeQueueRepository.updateStatus(
				existing.entryId(),
				MergeQueueStatus.CANCELLED,
				"Cancelled by user",
				null,
				null
		);
		emitQueueUpdated(cancelled, "Cancelled queued merge entry for agent " + cancelled.agentId());
		return cancelled;
	}

	public List<MergeQueueEntry> listEntries(String repoPath, String baseBranch, MergeQueueStatus status) {
		return mergeQueueRepository.listEntries(repoPath, baseBranch, status);
	}

	public List<MergeRunRecord> listRuns(String repoPath, int limit) {
		return mergeQueueRepository.listRuns(repoPath, limit);
	}

	public MergeRunRecord getRun(String runId) {
		return mergeQueueRepository.getRun(runId);
	}

	public MergePreflightService.PreflightResult preflight(String repoPath, String baseBranch, String branchName) {
		String effectiveBase = (baseBranch == null || baseBranch.isBlank())
				? DEFAULT_BASE_BRANCH
				: baseBranch.trim();
		MergePreflightService.validateRef(effectiveBase, "baseBranch");
		MergePreflightService.validateRef(branchName, "branchName");

		Path repoRoot = resolveRepoRoot(repoPath);
		ensureLocalBranchExists(repoRoot, effectiveBase, "baseBranch");
		ensureLocalBranchExists(repoRoot, branchName.trim(), "branchName");

		return preflightService.checkMergeability(repoRoot, effectiveBase, branchName.trim());
	}

	public MergeRunRecord processQueue(String repoPath, String baseBranchOverride, String verifyCommandOverride) {
		Path repoRoot = resolveRepoRoot(repoPath);
		String repoKey = LeaseRegistry.normalizeRepoPath(repoRoot.toString());
		String baseBranch = (baseBranchOverride == null || baseBranchOverride.isBlank())
				? DEFAULT_BASE_BRANCH
				: baseBranchOverride.trim();
		MergePreflightService.validateRef(baseBranch, "baseBranch");

		ReentrantLock lock = repoLocks.computeIfAbsent(repoKey, ignored -> new ReentrantLock());
		lock.lock();
		try {
			ensureLocalBranchExists(repoRoot, baseBranch, "baseBranch");
			ArbiterPolicyConfig policy = policyLoader.load(repoRoot);

			String effectiveVerifyCmd = (verifyCommandOverride != null && !verifyCommandOverride.isBlank())
					? verifyCommandOverride.trim()
					: policy.mergeQueue().verifyCommand();
			int timeoutSeconds = policy.mergeQueue().verifyTimeoutSeconds();
			int maxBatchSize = policy.mergeQueue().maxBatchSize();

			List<MergeQueueEntry> batch = mergeQueueRepository.listQueuedBatch(
					repoRoot.toString(),
					baseBranch,
					maxBatchSize
			);
			String startedAt = Instant.now().toString();
			if (batch.isEmpty()) {
				return new MergeRunRecord(
						"mqrun-empty-" + UUID.randomUUID().toString().substring(0, 8),
						repoKey,
						baseBranch,
						startedAt,
						startedAt,
						effectiveVerifyCmd == null ? "" : effectiveVerifyCmd,
						null,
						List.of(),
						List.of(),
						List.of(),
						"No queued entries for " + baseBranch
				);
			}

			String runId = "mqrun-" + UUID.randomUUID().toString().substring(0, 8);
			String baseSha = resolveBranchCommitSha(repoRoot, baseBranch);
			String safetyRef = "refs/arbiter/snapshots/pre-merge/" + runId;
			createSafetySnapshotRef(repoRoot, safetyRef, baseSha);

			markBatchVerifying(batch);
			emitEvent(
					ArbiterEventType.MERGE_BATCH_STARTED,
					null,
					repoRoot.toString(),
					"Started speculative merge verification batch of " + batch.size() + " branch(es) targeting " + baseBranch,
					Map.of(
							"runId", runId,
							"baseBranch", baseBranch,
							"baseSha", baseSha,
							"safetyRef", safetyRef,
							"agentIds", batch.stream().map(MergeQueueEntry::agentId).toList()
					)
			);

			boolean finalized = false;
			try {
				List<BisectStepRecord> steps = new ArrayList<>();
				AtomicInteger stepCounter = new AtomicInteger(0);
				Map<String, BlamedOutcome> blamedByEntryId = new LinkedHashMap<>();
				List<MergeQueueEntry> cleanCandidates = classifyGroup(
						repoRoot,
						baseBranch,
						baseSha,
						batch,
						effectiveVerifyCmd,
						timeoutSeconds,
						stepCounter,
						steps,
						blamedByEntryId
				);

				if (!cleanCandidates.isEmpty()) {
					applyCleanMerges(repoRoot, baseBranch, baseSha, cleanCandidates);
				}

				List<MergeQueueRepository.StatusUpdate> updates = new ArrayList<>(batch.size());
				List<String> mergedAgents = new ArrayList<>();
				List<String> blamedAgents = new ArrayList<>();

				for (MergeQueueEntry entry : batch) {
					BlamedOutcome blame = blamedByEntryId.get(entry.entryId());
					if (blame != null) {
						blamedAgents.add(entry.agentId());
						updates.add(new MergeQueueRepository.StatusUpdate(
								entry.entryId(),
								blame.status(),
								blame.reason(),
								blame.interactingAgentId(),
								blame.errorTail()
						));
					} else {
						mergedAgents.add(entry.agentId());
						updates.add(new MergeQueueRepository.StatusUpdate(
								entry.entryId(),
								MergeQueueStatus.MERGED,
								null,
								null,
								null
						));
					}
				}

				mergeQueueRepository.updateStatusesBatch(updates);
				finalized = true;

				String finishedAt = Instant.now().toString();
				String summary = String.format(
						"Merged %d branch(es) [%s], blamed %d branch(es) [%s] in %d verification step(s)",
						mergedAgents.size(),
						String.join(", ", mergedAgents),
						blamedAgents.size(),
						String.join(", ", blamedAgents),
						steps.size()
				);

				MergeRunRecord runRecord = new MergeRunRecord(
						runId,
						repoKey,
						baseBranch,
						startedAt,
						finishedAt,
						effectiveVerifyCmd == null ? "" : effectiveVerifyCmd,
						safetyRef,
						mergedAgents,
						blamedAgents,
						steps,
						summary
				);
				mergeQueueRepository.saveRun(runRecord);

				emitEvent(
						ArbiterEventType.MERGE_RUN_COMPLETED,
						null,
						repoRoot.toString(),
						summary,
						Map.of(
								"runId", runId,
								"baseBranch", baseBranch,
								"safetyRef", safetyRef,
								"mergedAgentIds", mergedAgents,
								"blamedAgentIds", blamedAgents,
								"stepCount", steps.size()
						)
				);

				if (auditLedgerService != null) {
					auditLedgerService.record(
							repoRoot.toString(),
							null,
							"merge-queue",
							AuditAction.MERGE_RUN_COMPLETED,
							blamedAgents.isEmpty() ? "MERGED" : "PARTIAL",
							baseBranch,
							Map.of(
									"runId", runId,
									"mergedAgentIds", mergedAgents,
									"blamedAgentIds", blamedAgents,
									"stepCount", steps.size(),
									"preMergeSnapshotRef", safetyRef
							)
					);
				}

				return runRecord;
			} finally {
				if (!finalized) {
					restoreVerifyingToQueued(batch);
				}
			}
		} finally {
			lock.unlock();
		}
	}

	private List<MergeQueueEntry> classifyGroup(
			Path repoRoot,
			String baseBranch,
			String baseSha,
			List<MergeQueueEntry> group,
			String verifyCommand,
			int timeoutSeconds,
			AtomicInteger stepCounter,
			List<BisectStepRecord> steps,
			Map<String, BlamedOutcome> blamedByEntryId
	) {
		if (group.isEmpty()) {
			return List.of();
		}

		MergeVerificationRunner.VerificationOutcome outcome = runAndRecordStep(
				repoRoot,
				baseSha,
				group,
				verifyCommand,
				timeoutSeconds,
				stepCounter,
				steps
		);

		if (outcome.status() == MergeVerificationRunner.OutcomeStatus.PASS) {
			return group;
		}

		if (group.size() == 1) {
			MergeQueueEntry single = group.getFirst();
			BlamedOutcome blame = toSingleEntryBlame(baseBranch, outcome);
			blamedByEntryId.put(single.entryId(), blame);
			emitBlamedEvent(repoRoot, single, blame);
			return List.of();
		}

		int mid = group.size() / 2;
		List<MergeQueueEntry> left = group.subList(0, mid);
		List<MergeQueueEntry> right = group.subList(mid, group.size());

		List<MergeQueueEntry> leftClean = classifyGroup(
				repoRoot,
				baseBranch,
				baseSha,
				left,
				verifyCommand,
				timeoutSeconds,
				stepCounter,
				steps,
				blamedByEntryId
		);
		List<MergeQueueEntry> rightClean = classifyGroup(
				repoRoot,
				baseBranch,
				baseSha,
				right,
				verifyCommand,
				timeoutSeconds,
				stepCounter,
				steps,
				blamedByEntryId
		);

		if (leftClean.isEmpty()) {
			return rightClean;
		}
		if (rightClean.isEmpty()) {
			return leftClean;
		}

		boolean neitherHalfPruned = (leftClean.size() == left.size() && rightClean.size() == right.size());
		if (!neitherHalfPruned) {
			List<MergeQueueEntry> combined = new ArrayList<>(leftClean.size() + rightClean.size());
			combined.addAll(leftClean);
			combined.addAll(rightClean);
			MergeVerificationRunner.VerificationOutcome combinedOutcome = runAndRecordStep(
					repoRoot,
					baseSha,
					combined,
					verifyCommand,
					timeoutSeconds,
					stepCounter,
					steps
			);
			if (combinedOutcome.status() == MergeVerificationRunner.OutcomeStatus.PASS) {
				return combined;
			}
			return isolateInteractionCulprits(
					repoRoot,
					baseBranch,
					baseSha,
					leftClean,
					rightClean,
					combinedOutcome,
					verifyCommand,
					timeoutSeconds,
					stepCounter,
					steps,
					blamedByEntryId
			);
		}

		return isolateInteractionCulprits(
				repoRoot,
				baseBranch,
				baseSha,
				leftClean,
				rightClean,
				outcome,
				verifyCommand,
				timeoutSeconds,
				stepCounter,
				steps,
				blamedByEntryId
		);
	}

	private List<MergeQueueEntry> isolateInteractionCulprits(
			Path repoRoot,
			String baseBranch,
			String baseSha,
			List<MergeQueueEntry> leftClean,
			List<MergeQueueEntry> rightClean,
			MergeVerificationRunner.VerificationOutcome parentFailureOutcome,
			String verifyCommand,
			int timeoutSeconds,
			AtomicInteger stepCounter,
			List<BisectStepRecord> steps,
			Map<String, BlamedOutcome> blamedByEntryId
	) {
		List<MergeQueueEntry> accepted = new ArrayList<>(leftClean);
		for (int i = 0; i < rightClean.size(); i++) {
			MergeQueueEntry candidate = rightClean.get(i);
			boolean matchesAlreadyTestedPair = (i == 0 && rightClean.size() == 1 && accepted.size() == leftClean.size());

			MergeVerificationRunner.VerificationOutcome candidateOutcome;
			if (matchesAlreadyTestedPair) {
				candidateOutcome = parentFailureOutcome;
			} else {
				List<MergeQueueEntry> trial = new ArrayList<>(accepted.size() + 1);
				trial.addAll(accepted);
				trial.add(candidate);
				candidateOutcome = runAndRecordStep(
						repoRoot,
						baseSha,
						trial,
						verifyCommand,
						timeoutSeconds,
						stepCounter,
						steps
				);
			}

			if (candidateOutcome.status() == MergeVerificationRunner.OutcomeStatus.PASS) {
				accepted.add(candidate);
				continue;
			}

			BlamedOutcome blame = toInteractionBlame(
					repoRoot,
					baseBranch,
					baseSha,
					accepted,
					candidate,
					candidateOutcome,
					verifyCommand,
					timeoutSeconds,
					stepCounter,
					steps
			);
			blamedByEntryId.put(candidate.entryId(), blame);
			emitBlamedEvent(repoRoot, candidate, blame);
		}
		return accepted;
	}

	private BlamedOutcome toSingleEntryBlame(
			String baseBranch,
			MergeVerificationRunner.VerificationOutcome outcome
	) {
		if (outcome.status() == MergeVerificationRunner.OutcomeStatus.CONFLICT) {
			String files = outcome.conflictedFiles().isEmpty()
					? "unknown files"
					: String.join(", ", outcome.conflictedFiles());
			return new BlamedOutcome(
					MergeQueueStatus.CONFLICT,
					"Merge conflict against " + baseBranch + " in: " + files,
					null,
					outcome.errorTail()
			);
		}
		String reason = outcome.timedOut()
				? "Verification command timed out when tested in isolation"
				: "Verification failed in isolation (exit code " + outcome.exitCode() + ")";
		return new BlamedOutcome(
				MergeQueueStatus.FAILED_VERIFICATION,
				reason,
				null,
				outcome.errorTail()
		);
	}

	private BlamedOutcome toInteractionBlame(
			Path repoRoot,
			String baseBranch,
			String baseSha,
			List<MergeQueueEntry> accepted,
			MergeQueueEntry candidate,
			MergeVerificationRunner.VerificationOutcome outcome,
			String verifyCommand,
			int timeoutSeconds,
			AtomicInteger stepCounter,
			List<BisectStepRecord> steps
	) {
		String interactingAgentId = findInteractingAgent(
				repoRoot,
				baseSha,
				accepted,
				candidate,
				outcome.status(),
				verifyCommand,
				timeoutSeconds,
				stepCounter,
				steps
		);

		if (outcome.status() == MergeVerificationRunner.OutcomeStatus.CONFLICT) {
			String files = outcome.conflictedFiles().isEmpty()
					? "unknown files"
					: String.join(", ", outcome.conflictedFiles());
			String reason = interactingAgentId != null
					? "Merge conflict with " + interactingAgentId + " in: " + files
					: "Merge conflict against " + baseBranch + " in: " + files;
			return new BlamedOutcome(
					MergeQueueStatus.CONFLICT,
					reason,
					interactingAgentId,
					outcome.errorTail()
			);
		}

		String reason = interactingAgentId != null
				? "Build/semantic interaction failure with " + interactingAgentId
				: "Interaction failure when combined with accepted queue batch";
		return new BlamedOutcome(
				MergeQueueStatus.INTERACTION_FAILURE,
				reason,
				interactingAgentId,
				outcome.errorTail()
		);
	}

	private String findInteractingAgent(
			Path repoRoot,
			String baseSha,
			List<MergeQueueEntry> accepted,
			MergeQueueEntry candidate,
			MergeVerificationRunner.OutcomeStatus failureKind,
			String verifyCommand,
			int timeoutSeconds,
			AtomicInteger stepCounter,
			List<BisectStepRecord> steps
	) {
		if (accepted.isEmpty()) {
			return null;
		}
		if (accepted.size() == 1) {
			return accepted.getFirst().agentId();
		}

		if (failureKind == MergeVerificationRunner.OutcomeStatus.CONFLICT) {
			for (MergeQueueEntry earlier : accepted) {
				MergePreflightService.PreflightResult pairPreflight = preflightService.checkMergeability(
						repoRoot,
						earlier.branchName(),
						candidate.branchName()
				);
				if (!pairPreflight.clean()) {
					return earlier.agentId();
				}
			}
			return accepted.getLast().agentId();
		}

		for (MergeQueueEntry earlier : accepted) {
			MergeVerificationRunner.VerificationOutcome pairOutcome = runAndRecordStep(
					repoRoot,
					baseSha,
					List.of(earlier, candidate),
					verifyCommand,
					timeoutSeconds,
					stepCounter,
					steps
			);
			if (pairOutcome.status() != MergeVerificationRunner.OutcomeStatus.PASS) {
				return earlier.agentId();
			}
		}
		return accepted.getLast().agentId();
	}

	private MergeVerificationRunner.VerificationOutcome runAndRecordStep(
			Path repoRoot,
			String baseSha,
			List<MergeQueueEntry> candidates,
			String verifyCommand,
			int timeoutSeconds,
			AtomicInteger stepCounter,
			List<BisectStepRecord> steps
	) {
		List<MergeVerificationRunner.CandidateBranch> branches = candidates.stream()
				.map(e -> new MergeVerificationRunner.CandidateBranch(e.agentId(), e.branchName()))
				.toList();
		MergeVerificationRunner.VerificationOutcome outcome = verificationRunner.verifyBatch(
				repoRoot,
				baseSha,
				branches,
				verifyCommand,
				timeoutSeconds
		);

		int idx = stepCounter.incrementAndGet();
		List<String> agentIds = candidates.stream().map(MergeQueueEntry::agentId).toList();
		String detail = switch (outcome.status()) {
			case PASS -> "Batch passed verification";
			case CONFLICT -> "Merge conflict at " + outcome.conflictingAgentId()
					+ " (" + String.join(", ", outcome.conflictedFiles()) + ")";
			case BUILD_FAILED -> outcome.timedOut()
					? "Verification timed out"
					: "Verification failed with exit code " + outcome.exitCode();
		};
		BisectStepRecord step = new BisectStepRecord(
				idx,
				agentIds,
				outcome.status().name(),
				outcome.durationMs(),
				detail
		);
		steps.add(step);

		emitEvent(
				ArbiterEventType.MERGE_BISECT_STEP,
				candidates.size() == 1 ? candidates.getFirst().agentId() : null,
				repoRoot.toString(),
				"Bisect step #" + idx + " [" + String.join(", ", agentIds) + "] -> " + outcome.status(),
				Map.of(
						"stepIndex", idx,
						"candidateAgentIds", agentIds,
						"outcome", outcome.status().name(),
						"durationMs", outcome.durationMs()
				)
		);
		return outcome;
	}

	private void applyCleanMerges(
			Path repoRoot,
			String baseBranch,
			String expectedBaseSha,
			List<MergeQueueEntry> cleanCandidates
	) {
		String currentBaseSha = resolveBranchCommitSha(repoRoot, baseBranch);
		if (!expectedBaseSha.equals(currentBaseSha)) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Base branch '" + baseBranch + "' moved during verification (expected "
							+ expectedBaseSha + ", found " + currentBaseSha + ")"
			);
		}

		boolean checkedOutOnBase = isHeadOnBranch(repoRoot, baseBranch);
		if (checkedOutOnBase) {
			GitWorktreeService.GitResult statusRes = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("status", "--porcelain", "--untracked-files=no")
			);
			if (statusRes.exitCode() == 0 && statusRes.output().isBlank()) {
				applyMergesInWorkingTree(repoRoot, expectedBaseSha, cleanCandidates);
				return;
			}
		}

		applyMergesViaEphemeralWorktree(repoRoot, baseBranch, expectedBaseSha, cleanCandidates);
	}

	private void applyMergesInWorkingTree(
			Path repoRoot,
			String expectedBaseSha,
			List<MergeQueueEntry> cleanCandidates
	) {
		for (MergeQueueEntry candidate : cleanCandidates) {
			GitWorktreeService.GitResult mergeRes = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("merge", "--no-ff", "--no-edit", candidate.branchName())
			);
			if (mergeRes.exitCode() != 0) {
				gitWorktreeService.runGitCommand(repoRoot, List.of("merge", "--abort"));
				gitWorktreeService.runGitCommand(repoRoot, List.of("reset", "--hard", expectedBaseSha));
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Failed to apply verified merge for branch " + candidate.branchName() + ": " + mergeRes.output()
				);
			}
		}
	}

	private void applyMergesViaEphemeralWorktree(
			Path repoRoot,
			String baseBranch,
			String expectedBaseSha,
			List<MergeQueueEntry> cleanCandidates
	) {
		Path arbiterDir = repoRoot.resolve(".arbiter");
		Path sandboxesDir = arbiterDir.resolve("merge-sandboxes");
		Path applyDir = sandboxesDir.resolve("apply-" + UUID.randomUUID().toString().substring(0, 8));
		try {
			Files.createDirectories(sandboxesDir);
			GitWorktreeService.GitResult addRes = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("worktree", "add", "--detach", applyDir.toString(), expectedBaseSha)
			);
			if (addRes.exitCode() != 0) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Failed to prepare merge target worktree: " + addRes.output()
				);
			}

			for (MergeQueueEntry candidate : cleanCandidates) {
				GitWorktreeService.GitResult mergeRes = gitWorktreeService.runGitCommand(
						applyDir,
						List.of("merge", "--no-ff", "--no-edit", candidate.branchName())
				);
				if (mergeRes.exitCode() != 0) {
					gitWorktreeService.runGitCommand(applyDir, List.of("merge", "--abort"));
					throw new WorktreeException(
							HttpStatus.CONFLICT,
							"Failed to apply verified merge for branch " + candidate.branchName()
									+ ": " + mergeRes.output()
					);
				}
			}

			String newHeadSha = gitWorktreeService.runGitCommand(applyDir, List.of("rev-parse", "HEAD"))
					.output().trim();
			GitWorktreeService.GitResult updateRef = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("update-ref", "refs/heads/" + baseBranch, newHeadSha, expectedBaseSha)
			);
			if (updateRef.exitCode() != 0) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Failed to fast-forward branch " + baseBranch + ": " + updateRef.output()
				);
			}
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to create merge application sandbox: " + ex.getMessage(),
					ex
			);
		} finally {
			try {
				gitWorktreeService.runGitCommand(
						repoRoot,
						List.of("worktree", "remove", "--force", applyDir.toString())
				);
			} catch (RuntimeException ignored) {
			}
			deleteDirQuietly(applyDir);
			try {
				gitWorktreeService.runGitCommand(repoRoot, List.of("worktree", "prune"));
			} catch (RuntimeException ignored) {
			}
			deleteIfEmpty(sandboxesDir);
			deleteIfEmpty(arbiterDir);
		}
	}

	private void enforceCleanPolicyGate(String repoKey, String agentId) {
		for (AgentRecord agent : gitWorktreeService.listAgents()) {
			if (agent.agentId().equals(agentId)
					&& LeaseRegistry.normalizeRepoPath(agent.repoPath()).equals(repoKey)
					&& "FROZEN".equalsIgnoreCase(agent.status())) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Agent '" + agentId + "' is FROZEN and cannot be enqueued for merge"
				);
			}
		}

		List<PolicyViolationRecord> openViolations = policyViolationRegistry.listViolations("OPEN", agentId, null);
		for (PolicyViolationRecord violation : openViolations) {
			if (LeaseRegistry.normalizeRepoPath(violation.repoPath()).equals(repoKey)
					&& (violation.action() == PolicyAction.FREEZE || violation.action() == PolicyAction.BLOCK)) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Agent '" + agentId + "' has unresolved blocking policy violation ("
								+ violation.ruleType() + "): " + violation.detail()
				);
			}
		}
	}

	private Path resolveRepoRoot(String rawRepoPath) {
		if (rawRepoPath == null || rawRepoPath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath must not be blank");
		}
		Path requested;
		try {
			requested = Path.of(rawRepoPath.trim()).toAbsolutePath().normalize();
		} catch (InvalidPathException ex) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid repoPath: " + rawRepoPath, ex);
		}
		if (!Files.isDirectory(requested)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath does not exist: " + rawRepoPath);
		}
		GitWorktreeService.GitResult topLevel = gitWorktreeService.runGitCommand(
				requested,
				List.of("rev-parse", "--show-toplevel")
		);
		if (topLevel.exitCode() != 0 || topLevel.output().isBlank()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Target path is not a valid Git repository: " + topLevel.output()
			);
		}
		try {
			return Path.of(topLevel.output().trim()).toRealPath();
		} catch (IOException | InvalidPathException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to resolve repository root: " + topLevel.output(),
					ex
			);
		}
	}

	private void ensureLocalBranchExists(Path repoRoot, String branchName, String fieldName) {
		GitWorktreeService.GitResult res = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("show-ref", "--verify", "--quiet", "refs/heads/" + branchName)
		);
		if (res.exitCode() != 0) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					fieldName + " does not exist as a local branch: " + branchName
			);
		}
	}

	private String resolveBranchCommitSha(Path repoRoot, String branchName) {
		GitWorktreeService.GitResult res = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("rev-parse", "refs/heads/" + branchName)
		);
		if (res.exitCode() != 0 || res.output().isBlank()) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Failed to resolve commit SHA for branch " + branchName + ": " + res.output()
			);
		}
		return res.output().trim();
	}

	private void createSafetySnapshotRef(Path repoRoot, String safetyRef, String commitSha) {
		GitWorktreeService.GitResult res = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("update-ref", safetyRef, commitSha)
		);
		if (res.exitCode() != 0) {
			throw new WorktreeException(
					HttpStatus.CONFLICT,
					"Failed to create pre-merge safety snapshot ref " + safetyRef + ": " + res.output()
			);
		}
	}

	private boolean isHeadOnBranch(Path repoRoot, String branchName) {
		GitWorktreeService.GitResult headRef = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("symbolic-ref", "-q", "HEAD")
		);
		return headRef.exitCode() == 0 && ("refs/heads/" + branchName).equals(headRef.output().trim());
	}

	private void markBatchVerifying(List<MergeQueueEntry> batch) {
		List<MergeQueueRepository.StatusUpdate> updates = batch.stream()
				.map(e -> new MergeQueueRepository.StatusUpdate(
						e.entryId(),
						MergeQueueStatus.VERIFYING,
						null,
						null,
						null
				))
				.toList();
		mergeQueueRepository.updateStatusesBatch(updates);
	}

	private void restoreVerifyingToQueued(List<MergeQueueEntry> batch) {
		try {
			List<MergeQueueRepository.StatusUpdate> rollback = new ArrayList<>();
			for (MergeQueueEntry item : batch) {
				mergeQueueRepository.findById(item.entryId()).ifPresent(current -> {
					if (current.status() == MergeQueueStatus.VERIFYING) {
						rollback.add(new MergeQueueRepository.StatusUpdate(
								current.entryId(),
								MergeQueueStatus.QUEUED,
								null,
								null,
								null
						));
					}
				});
			}
			mergeQueueRepository.updateStatusesBatch(rollback);
		} catch (RuntimeException ignored) {
			// Best-effort status recovery when aborting unexpectedly.
		}
	}

	private void emitQueueUpdated(MergeQueueEntry entry, String message) {
		emitEvent(
				ArbiterEventType.MERGE_QUEUE_UPDATED,
				entry.agentId(),
				entry.repoPath(),
				message,
				Map.of(
						"entryId", entry.entryId(),
						"branchName", entry.branchName(),
						"baseBranch", entry.baseBranch(),
						"status", entry.status().name(),
						"position", entry.position()
				)
		);
	}

	private void emitBlamedEvent(Path repoRoot, MergeQueueEntry entry, BlamedOutcome blame) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("entryId", entry.entryId());
		metadata.put("branchName", entry.branchName());
		metadata.put("status", blame.status().name());
		metadata.put("reason", blame.reason());
		if (blame.interactingAgentId() != null) {
			metadata.put("interactingAgentId", blame.interactingAgentId());
		}
		emitEvent(
				ArbiterEventType.MERGE_CULPRIT_BLAMED,
				entry.agentId(),
				repoRoot.toString(),
				"Blamed agent " + entry.agentId() + " (" + blame.status() + "): " + blame.reason(),
				metadata
		);
		if (auditLedgerService != null) {
			auditLedgerService.record(
					repoRoot.toString(),
					entry.agentId(),
					"merge-queue",
					AuditAction.MERGE_CULPRIT_BLAMED,
					blame.status().name(),
					entry.branchName(),
					metadata
			);
		}
	}

	private void emitEvent(
			ArbiterEventType type,
			String agentId,
			String repoPath,
			String message,
			Map<String, Object> metadata
	) {
		if (eventBus != null) {
			eventBus.emit(type, agentId, null, repoPath, null, message, null, metadata);
		}
	}

	private static String validateAgentId(String agentId) {
		if (agentId == null || !AGENT_ID_PATTERN.matcher(agentId.trim()).matches()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid agentId; expected 1-40 chars matching ^[a-zA-Z0-9_-]{1,40}$"
			);
		}
		return agentId.trim();
	}

	private static void deleteDirQuietly(Path dir) {
		if (dir == null || !Files.exists(dir)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(dir)) {
			for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		} catch (IOException ignored) {
		}
	}

	private static void deleteIfEmpty(Path dir) {
		if (dir == null || !Files.isDirectory(dir)) {
			return;
		}
		try (Stream<Path> list = Files.list(dir)) {
			if (list.findAny().isEmpty()) {
				Files.deleteIfExists(dir);
			}
		} catch (IOException ignored) {
		}
	}

	private record BlamedOutcome(
			MergeQueueStatus status,
			String reason,
			String interactingAgentId,
			String errorTail
	) {
	}

}

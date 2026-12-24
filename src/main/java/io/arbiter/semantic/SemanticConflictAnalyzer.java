package io.arbiter.semantic;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Evaluates Tier-2 ({@code SAME_SYMBOL}) and Tier-3 ({@code SIGNATURE_DRIFT}) semantic collisions
 * across active agent worktrees using {@link SymbolExtractorRegistry}, {@link SignatureDiffDetector},
 * and {@link SymbolLeaseRegistry}.
 */
@Service
public class SemanticConflictAnalyzer {

	private final SymbolExtractorRegistry extractorRegistry;
	private final SignatureDiffDetector signatureDiffDetector;
	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final GitWorktreeService gitWorktreeService;

	public SemanticConflictAnalyzer(
			SymbolExtractorRegistry extractorRegistry,
			SignatureDiffDetector signatureDiffDetector,
			SymbolLeaseRegistry symbolLeaseRegistry,
			GitWorktreeService gitWorktreeService
	) {
		this.extractorRegistry = extractorRegistry;
		this.signatureDiffDetector = signatureDiffDetector;
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.gitWorktreeService = gitWorktreeService;
	}

	/**
	 * Analyzes an active agent's current worktree changes, updates its symbol leases, signature changes,
	 * and dependency edges, and returns any newly detected Tier-2 or Tier-3 collisions.
	 */
	public List<SemanticCollision> analyze(
			AgentRecord agent,
			List<ParsedFileChange> changes,
			List<LeaseRecord> allActiveLineLeases
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(agent.repoPath());
		Path worktreePath = Path.of(agent.worktreePath());

		if (changes == null || changes.isEmpty()) {
			symbolLeaseRegistry.purgeAgent(agent.agentId());
			return List.of();
		}

		List<SemanticCollision> collisions = new ArrayList<>();
		List<SignatureChange> agentSignatureChanges = new ArrayList<>();
		List<DependencyEdge> agentDependencyEdges = new ArrayList<>();
		Map<String, String> currentDiffsByFileKey = new HashMap<>();
		Set<String> touchedFileKeys = new HashSet<>();

		for (ParsedFileChange change : changes) {
			String relForward = change.filePath().replace('\\', '/');
			if (!extractorRegistry.supports(relForward)) {
				continue;
			}
			String displayFile = LeaseRegistry.normalizeFilePath(normRepo, relForward);
			String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);
			touchedFileKeys.add(fileKey);
			currentDiffsByFileKey.put(fileKey, change.diffSnippet());

			String currentContent = readWorktreeFile(worktreePath, relForward);
			String headContent = readHeadFile(worktreePath, relForward);

			Optional<FileSymbolSnapshot> currentSnapOpt = currentContent != null
					? extractorRegistry.extract(relForward, currentContent)
					: Optional.empty();
			Optional<FileSymbolSnapshot> headSnapOpt = headContent != null
					? extractorRegistry.extract(relForward, headContent)
					: Optional.empty();

			FileSymbolSnapshot currentSnap = currentSnapOpt.orElse(null);
			FileSymbolSnapshot headSnap = headSnapOpt.orElse(null);

			// Tier 2: Map modified line ranges to touched callable symbols.
			List<SymbolDefinition> touchedCallables = collectTouchedCallables(
					currentSnap != null ? currentSnap : headSnap,
					change.ranges()
			);

			List<SymbolLeaseRecord> otherSymbolLeases = symbolLeaseRegistry
					.findOtherAgentSymbolLeasesForFile(agent.agentId(), normRepo, fileKey);

			for (SymbolLeaseRecord otherLease : otherSymbolLeases) {
				if (overlapsLineLease(otherLease.agentId(), normRepo, fileKey, change.ranges(), allActiveLineLeases)) {
					// Already covered by Tier-1 LINE_HUNK conflict detection.
					continue;
				}
				for (SymbolDefinition touched : touchedCallables) {
					if (sameSymbol(otherLease, touched)) {
						String ownerRange = otherLease.startLine() + "-" + otherLease.endLine();
						String collidingRange = formatRanges(change.ranges());
						String ownerDiff = symbolLeaseRegistry.getDiffSnippet(otherLease.agentId(), normRepo, fileKey);
						collisions.add(new SemanticCollision(
								ConflictType.SAME_SYMBOL,
								"HIGH",
								normRepo,
								otherLease.filePath(),
								null,
								touched.qualifiedName(),
								otherLease.agentId(),
								agent.agentId(),
								ownerRange,
								collidingRange,
								ownerDiff,
								change.diffSnippet()
						));
						break;
					}
				}
			}

			symbolLeaseRegistry.replaceAgentFileSymbolLeases(
					agent.agentId(),
					normRepo,
					displayFile,
					touchedCallables,
					change.diffSnippet()
			);

			// Tier 3 preparation: signature changes & modified/added call sites.
			List<SignatureChange> sigChanges = signatureDiffDetector.detect(headSnap, currentSnap);
			for (SignatureChange sc : sigChanges) {
				agentSignatureChanges.add(new SignatureChange(
						displayFile,
						sc.symbolName(),
						sc.qualifiedName(),
						sc.previousSignature(),
						sc.currentSignature(),
						sc.previousParamCount(),
						sc.currentParamCount(),
						sc.changeKind(),
						sc.startLine(),
						sc.endLine(),
						sc.previousMinParamCount(),
						sc.currentMinParamCount()
				));
			}

			if (currentSnap != null) {
				List<SymbolLeaseRecord> repoSymbolLeases = symbolLeaseRegistry.listSymbolLeases(normRepo);
				Map<String, List<SignatureChange>> otherSigMap =
						symbolLeaseRegistry.findOtherAgentSignatureChangesInRepo(agent.agentId(), normRepo);
				for (CallSite callSite : currentSnap.callSites()) {
					if (isLineInRanges(callSite.line(), change.ranges())) {
						String calleeFile = resolveCalleeFile(
								callSite.calleeName(),
								repoSymbolLeases,
								otherSigMap,
								agentSignatureChanges
						);
						agentDependencyEdges.add(new DependencyEdge(
								normRepo,
								agent.agentId(),
								displayFile,
								calleeFile,
								callSite.calleeName(),
								callSite.argCount(),
								callSite.line()
						));
					}
				}
			}
		}

		// Clear symbol leases for files no longer in this agent's diff.
		for (SymbolLeaseRecord existing : symbolLeaseRegistry.listSymbolLeases(normRepo)) {
			if (existing.agentId().equals(agent.agentId())
					&& !touchedFileKeys.contains(LeaseRegistry.normalizeFileKey(normRepo, existing.filePath()))) {
				symbolLeaseRegistry.removeAgentFileState(agent.agentId(), normRepo, existing.filePath());
			}
		}

		symbolLeaseRegistry.replaceAgentSignatureChangesAndDependencies(
				agent.agentId(),
				normRepo,
				agentSignatureChanges,
				agentDependencyEdges
		);

		// Tier 3 Case A: Other active agent broke a signature, and current agent calls the removed arity.
		Map<String, List<SignatureChange>> otherSigChanges =
				symbolLeaseRegistry.findOtherAgentSignatureChangesInRepo(agent.agentId(), normRepo);
		for (Map.Entry<String, List<SignatureChange>> entry : otherSigChanges.entrySet()) {
			String ownerAgentId = entry.getKey();
			for (SignatureChange sigChange : entry.getValue()) {
				for (DependencyEdge edge : agentDependencyEdges) {
					if (matchesBreakingArity(edge, sigChange)) {
						String ownerDiff = symbolLeaseRegistry.getDiffSnippet(ownerAgentId, normRepo, sigChange.filePath());
						String collidingDiff = currentDiffsByFileKey.get(
								LeaseRegistry.normalizeFileKey(normRepo, edge.callerFilePath()));
						collisions.add(new SemanticCollision(
								ConflictType.SIGNATURE_DRIFT,
								"CRITICAL",
								normRepo,
								sigChange.filePath(),
								edge.callerFilePath(),
								sigChange.qualifiedName(),
								ownerAgentId,
								agent.agentId(),
								sigChange.startLine() + "-" + sigChange.endLine(),
								String.valueOf(edge.lineNumber()),
								ownerDiff,
								collidingDiff
						));
					}
				}
			}
		}

		// Tier 3 Case B: Other active agent modified/added a call site, and current agent broke the signature.
		Map<String, List<DependencyEdge>> otherEdges =
				symbolLeaseRegistry.findOtherAgentDependencyEdgesInRepo(agent.agentId(), normRepo);
		for (Map.Entry<String, List<DependencyEdge>> entry : otherEdges.entrySet()) {
			String earlierCallerAgent = entry.getKey();
			for (DependencyEdge edge : entry.getValue()) {
				for (SignatureChange sigChange : agentSignatureChanges) {
					if (matchesBreakingArity(edge, sigChange)) {
						String ownerDiff = symbolLeaseRegistry.getDiffSnippet(
								earlierCallerAgent, normRepo, edge.callerFilePath());
						String collidingDiff = currentDiffsByFileKey.get(
								LeaseRegistry.normalizeFileKey(normRepo, sigChange.filePath()));
						collisions.add(new SemanticCollision(
								ConflictType.SIGNATURE_DRIFT,
								"CRITICAL",
								normRepo,
								sigChange.filePath(),
								edge.callerFilePath(),
								sigChange.qualifiedName(),
								earlierCallerAgent,
								agent.agentId(),
								String.valueOf(edge.lineNumber()),
								sigChange.startLine() + "-" + sigChange.endLine(),
								ownerDiff,
								collidingDiff
						));
					}
				}
			}
		}

		return List.copyOf(collisions);
	}

	private static String resolveCalleeFile(
			String calleeName,
			List<SymbolLeaseRecord> repoSymbolLeases,
			Map<String, List<SignatureChange>> otherSigChanges,
			List<SignatureChange> currentAgentSigChanges
	) {
		for (SignatureChange sc : currentAgentSigChanges) {
			if (sc.symbolName().equals(calleeName) || sc.qualifiedName().equals(calleeName)) {
				return sc.filePath();
			}
		}
		for (List<SignatureChange> list : otherSigChanges.values()) {
			for (SignatureChange sc : list) {
				if (sc.symbolName().equals(calleeName) || sc.qualifiedName().equals(calleeName)) {
					return sc.filePath();
				}
			}
		}
		for (SymbolLeaseRecord lease : repoSymbolLeases) {
			String sym = lease.symbolName();
			if (sym.equals(calleeName) || sym.endsWith("." + calleeName) || sym.endsWith("::" + calleeName)) {
				return lease.filePath();
			}
		}
		return null;
	}

	private static boolean matchesBreakingArity(DependencyEdge edge, SignatureChange sigChange) {
		boolean nameMatches = edge.symbolName().equals(sigChange.symbolName())
				|| edge.symbolName().equals(sigChange.qualifiedName());
		return nameMatches && sigChange.breaksArity(edge.argCount());
	}

	private static List<SymbolDefinition> collectTouchedCallables(
			FileSymbolSnapshot snapshot,
			List<LineRange> modifiedRanges
	) {
		if (snapshot == null || modifiedRanges == null || modifiedRanges.isEmpty()) {
			return List.of();
		}
		List<SymbolDefinition> callables = snapshot.symbols().stream()
				.filter(SymbolDefinition::isCallable)
				.toList();
		Map<String, SymbolDefinition> matched = new LinkedHashMap<>();

		for (LineRange range : modifiedRanges) {
			List<SymbolDefinition> enclosing = new ArrayList<>();
			for (SymbolDefinition sym : callables) {
				if (sym.containsRange(range.startLine(), range.endLine())) {
					enclosing.add(sym);
				}
			}
			if (!enclosing.isEmpty()) {
				// Pick innermost enclosing callable(s) to avoid false matches on outer wrappers.
				enclosing.sort(Comparator.comparingInt(s -> (s.endLine() - s.startLine())));
				int smallestSpan = enclosing.getFirst().endLine() - enclosing.getFirst().startLine();
				for (SymbolDefinition sym : enclosing) {
					if ((sym.endLine() - sym.startLine()) <= smallestSpan || enclosing.size() == 1) {
						matched.put(sym.qualifiedName() + ":" + sym.signature(), sym);
					}
				}
			}
		}
		return List.copyOf(matched.values());
	}

	private static boolean overlapsLineLease(
			String otherAgentId,
			String normRepo,
			String targetFileKey,
			List<LineRange> currentRanges,
			List<LeaseRecord> allLineLeases
	) {
		if (allLineLeases == null) {
			return false;
		}
		for (LeaseRecord lease : allLineLeases) {
			if (!lease.agentId().equals(otherAgentId)
					|| !lease.repoPath().equals(normRepo)
					|| !LeaseRegistry.normalizeFileKey(normRepo, lease.filePath()).equals(targetFileKey)) {
				continue;
			}
			for (LineRange range : currentRanges) {
				if (LeaseRegistry.overlaps(range.startLine(), range.endLine(), lease.startLine(), lease.endLine(), 0)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean sameSymbol(SymbolLeaseRecord lease, SymbolDefinition sym) {
		return lease.symbolName().equals(sym.qualifiedName())
				&& lease.paramCount() == sym.paramCount();
	}

	private static boolean isLineInRanges(int line, List<LineRange> ranges) {
		for (LineRange range : ranges) {
			if (line >= range.startLine() && line <= range.endLine()) {
				return true;
			}
		}
		return false;
	}

	private static String formatRanges(List<LineRange> ranges) {
		if (ranges == null || ranges.isEmpty()) {
			return "1-MAX";
		}
		LineRange first = ranges.getFirst();
		return first.format();
	}

	private String readWorktreeFile(Path worktreePath, String forwardSlashRelPath) {
		Path target = worktreePath.resolve(forwardSlashRelPath);
		if (!Files.isRegularFile(target)) {
			return null;
		}
		try {
			return Files.readString(target, StandardCharsets.UTF_8);
		} catch (IOException ex) {
			return null;
		}
	}

	private String readHeadFile(Path worktreePath, String forwardSlashRelPath) {
		// Always pass forward-slash relative path to git show HEAD:<path> on Windows.
		String cleanRel = forwardSlashRelPath.replace('\\', '/');
		while (cleanRel.startsWith("./")) {
			cleanRel = cleanRel.substring(2);
		}
		GitResult result = gitWorktreeService.runGitCommand(
				worktreePath,
				List.of("show", "HEAD:" + cleanRel)
		);
		return result.exitCode() == 0 ? result.output() : null;
	}

}

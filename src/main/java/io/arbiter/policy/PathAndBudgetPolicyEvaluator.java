package io.arbiter.policy;

import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Evaluates modified/untracked files and diff line counts against {@code protectedPaths} globs
 * and diff-size budgets defined in {@link ArbiterPolicyConfig}.
 */
@Component
public class PathAndBudgetPolicyEvaluator {

	public List<PolicyFinding> evaluate(
			AgentRecord agent,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (agent == null || config == null || changes == null || changes.isEmpty()) {
			return List.of();
		}
		Path worktreePath = agent.worktreePath() != null && !agent.worktreePath().isBlank()
				? Path.of(agent.worktreePath())
				: null;
		return evaluate(agent.agentId(), agent.repoPath(), worktreePath, config, changes);
	}

	public List<PolicyFinding> evaluate(
			String agentId,
			String repoPath,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		return evaluate(agentId, repoPath, null, config, changes);
	}

	public List<PolicyFinding> evaluate(
			String agentId,
			String repoPath,
			Path worktreePath,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (config == null || changes == null || changes.isEmpty()) {
			return List.of();
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		boolean caseInsensitive = LeaseRegistry.isCaseInsensitivePath(normRepo);

		List<PolicyFinding> findings = new ArrayList<>();
		Set<String> distinctFiles = new LinkedHashSet<>();
		int totalChangedLines = 0;

		for (ParsedFileChange change : changes) {
			String displayFile = normalizeSafeDisplayPath(normRepo, change.filePath());
			String fileKey = LeaseRegistry.isCaseInsensitivePath(normRepo)
					? displayFile.toLowerCase(java.util.Locale.ROOT)
					: displayFile;
			distinctFiles.add(fileKey);

			String matchedGlob = findMatchingProtectedGlob(config.protectedPaths(), displayFile, caseInsensitive);
			if (matchedGlob != null) {
				String detail = "Protected path matched pattern '" + matchedGlob + "': " + displayFile;
				String fp = fingerprint(PolicyRuleType.PROTECTED_PATH, agentId, normRepo, fileKey, matchedGlob);
				findings.add(new PolicyFinding(
						PolicyRuleType.PROTECTED_PATH,
						severityForAction(config.protectedPathAction(), "HIGH"),
						config.protectedPathAction(),
						displayFile,
						detail,
						"pattern=" + matchedGlob,
						fp
				));
			}

			int changedLines = countChangedLines(change, worktreePath, displayFile);
			totalChangedLines += changedLines;
			if (config.maxChangedLinesPerFile() > 0 && changedLines > config.maxChangedLinesPerFile()) {
				String detail = "File diff budget exceeded on " + displayFile + ": "
						+ changedLines + " > " + config.maxChangedLinesPerFile() + " lines";
				String fp = fingerprint(PolicyRuleType.DIFF_BUDGET, agentId, normRepo, fileKey,
						"per-file:" + changedLines + ":" + config.maxChangedLinesPerFile());
				findings.add(new PolicyFinding(
						PolicyRuleType.DIFF_BUDGET,
						severityForAction(config.diffBudgetAction(), "MEDIUM"),
						config.diffBudgetAction(),
						displayFile,
						detail,
						"lines=" + changedLines + "/" + config.maxChangedLinesPerFile(),
						fp
				));
			}
		}

		if (config.maxFilesPerAgent() > 0 && distinctFiles.size() > config.maxFilesPerAgent()) {
			String detail = "Agent file count budget exceeded: "
					+ distinctFiles.size() + " > " + config.maxFilesPerAgent() + " files";
			String fp = fingerprint(PolicyRuleType.DIFF_BUDGET, agentId, normRepo, "",
					"max-files:" + distinctFiles.size() + ":" + config.maxFilesPerAgent());
			findings.add(new PolicyFinding(
					PolicyRuleType.DIFF_BUDGET,
					severityForAction(config.diffBudgetAction(), "HIGH"),
					config.diffBudgetAction(),
					null,
					detail,
					"files=" + distinctFiles.size() + "/" + config.maxFilesPerAgent(),
					fp
			));
		}

		if (config.maxChangedLinesPerAgent() > 0 && totalChangedLines > config.maxChangedLinesPerAgent()) {
			String detail = "Agent total diff line budget exceeded: "
					+ totalChangedLines + " > " + config.maxChangedLinesPerAgent() + " lines";
			String fp = fingerprint(PolicyRuleType.DIFF_BUDGET, agentId, normRepo, "",
					"max-lines:" + totalChangedLines + ":" + config.maxChangedLinesPerAgent());
			findings.add(new PolicyFinding(
					PolicyRuleType.DIFF_BUDGET,
					severityForAction(config.diffBudgetAction(), "HIGH"),
					config.diffBudgetAction(),
					null,
					detail,
					"totalLines=" + totalChangedLines + "/" + config.maxChangedLinesPerAgent(),
					fp
			));
		}

		return List.copyOf(findings);
	}

	public static int countChangedLines(ParsedFileChange change) {
		return countChangedLines(change, null, change != null ? change.filePath() : null);
	}

	public static int countChangedLines(ParsedFileChange change, Path worktreePath, String displayFile) {
		if (change == null || change.diffSnippet() == null || change.diffSnippet().isBlank()) {
			return 0;
		}
		String snippet = change.diffSnippet();
		if (snippet.startsWith("?? ")) {
			if (worktreePath != null && displayFile != null) {
				Path target = worktreePath.resolve(displayFile);
				if (Files.isRegularFile(target)) {
					try {
						byte[] raw = Files.readAllBytes(target);
						if (!looksBinary(raw)) {
							String text = new String(raw, StandardCharsets.UTF_8);
							return countNonEmptyRawLines(text);
						}
					} catch (IOException ignored) {
					}
				}
			}
			return 1;
		}

		int count = 0;
		String normalized = snippet.replace("\r\n", "\n").replace('\r', '\n');
		for (String line : normalized.split("\n", -1)) {
			if (line.startsWith("+") && !line.startsWith("+++")) {
				count++;
			} else if (line.startsWith("-") && !line.startsWith("---")) {
				count++;
			}
		}
		return count;
	}

	public static String findMatchingProtectedGlob(
			List<String> protectedGlobs,
			String relativePath,
			boolean caseInsensitive
	) {
		if (protectedGlobs == null || protectedGlobs.isEmpty() || relativePath == null || relativePath.isBlank()) {
			return null;
		}
		String cleanPath = normalizeRelativeSlashes(relativePath);
		for (String pattern : protectedGlobs) {
			if (pattern != null && !pattern.isBlank() && matchesGlob(pattern, cleanPath, caseInsensitive)) {
				return pattern;
			}
		}
		return null;
	}

	public static boolean matchesGlob(String globPattern, String relativePath, boolean caseInsensitive) {
		if (globPattern == null || relativePath == null) {
			return false;
		}
		String cleanGlob = normalizeRelativeSlashes(globPattern.trim());
		String cleanPath = normalizeRelativeSlashes(relativePath.trim());
		Pattern regex = compileGlobPattern(cleanGlob, caseInsensitive);
		return regex.matcher(cleanPath).matches();
	}

	private static Pattern compileGlobPattern(String glob, boolean caseInsensitive) {
		StringBuilder regex = new StringBuilder("^");
		int len = glob.length();
		int i = 0;
		while (i < len) {
			if (glob.startsWith("**/", i)) {
				regex.append("(?:.*/)?");
				i += 3;
				continue;
			}
			char c = glob.charAt(i);
			if (c == '*') {
				if (i + 1 < len && glob.charAt(i + 1) == '*') {
					regex.append(".*");
					i += 2;
				} else {
					regex.append("[^/]*");
					i++;
				}
			} else if (c == '?') {
				regex.append("[^/]");
				i++;
			} else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
				regex.append('\\').append(c);
				i++;
			} else {
				regex.append(c);
				i++;
			}
		}
		regex.append('$');
		int flags = caseInsensitive ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
		return Pattern.compile(regex.toString(), flags);
	}

	private static String normalizeSafeDisplayPath(String normRepo, String rawFilePath) {
		if (rawFilePath != null && !rawFilePath.isBlank()) {
			String trimmed = rawFilePath.trim().replace('\\', '/');
			if (!trimmed.startsWith("/") && !trimmed.matches("^[a-zA-Z]:.*$")) {
				String collapsed = collapseIntraRepoDotSegments(trimmed);
				if (collapsed != null && !collapsed.isEmpty()) {
					return collapsed;
				}
			}
		}
		return LeaseRegistry.normalizeFilePath(normRepo, rawFilePath);
	}

	private static String collapseIntraRepoDotSegments(String rawSlashes) {
		List<String> segments = new ArrayList<>();
		for (String part : rawSlashes.split("/")) {
			if (part.isEmpty() || ".".equals(part)) {
				continue;
			}
			if ("..".equals(part)) {
				if (segments.isEmpty()) {
					return null;
				}
				segments.removeLast();
				continue;
			}
			segments.add(part);
		}
		return String.join("/", segments);
	}

	private static String normalizeRelativeSlashes(String raw) {
		String s = raw.replace('\\', '/');
		while (s.startsWith("./")) {
			s = s.substring(2);
		}
		while (s.startsWith("/")) {
			s = s.substring(1);
		}
		String collapsed = collapseIntraRepoDotSegments(s);
		return collapsed != null ? collapsed : s;
	}

	private static int countNonEmptyRawLines(String text) {
		if (text.isEmpty()) {
			return 0;
		}
		String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
		if (normalized.endsWith("\n")) {
			normalized = normalized.substring(0, normalized.length() - 1);
		}
		return normalized.isEmpty() ? 0 : normalized.split("\n", -1).length;
	}

	private static boolean looksBinary(byte[] bytes) {
		int checkLen = Math.min(bytes.length, 4096);
		for (int i = 0; i < checkLen; i++) {
			if (bytes[i] == 0) {
				return true;
			}
		}
		return false;
	}

	private static String severityForAction(PolicyAction action, String defaultSeverity) {
		return action == PolicyAction.WARN ? "MEDIUM" : defaultSeverity;
	}

	static String fingerprint(
			PolicyRuleType ruleType,
			String agentId,
			String normRepo,
			String fileKey,
			String discriminator
	) {
		String input = ruleType.name() + "\n"
				+ (agentId == null ? "" : agentId) + "\n"
				+ (normRepo == null ? "" : normRepo) + "\n"
				+ (fileKey == null ? "" : fileKey) + "\n"
				+ (discriminator == null ? "" : discriminator);
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 unavailable", ex);
		}
	}

}

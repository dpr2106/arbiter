package io.arbiter.policy;

import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Scans added diff lines and newly created untracked text files for leaked credentials,
 * private key headers, JWT/Bearer tokens, and high-entropy secret assignments.
 * <p>
 * Raw secret values are always redacted before populating {@link PolicyFinding}.
 */
@Component
public class SecretFirewall {

	public static final int MAX_UNTRACKED_SCAN_BYTES = 2 * 1024 * 1024;
	private static final int MAX_SNIPPET_LENGTH = 160;
	private static final Pattern HUNK_LINE_PATTERN =
			Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*$");

	private static final Pattern PRIVATE_KEY_PATTERN = Pattern.compile(
			"-----BEGIN\\s+(?:RSA\\s+|EC\\s+|OPENSSH\\s+|DSA\\s+|PGP\\s+)?PRIVATE\\s+KEY-----"
	);
	private static final Pattern AWS_ACCESS_KEY_PATTERN = Pattern.compile(
			"\\b(AKIA[0-9A-Z]{16})\\b"
	);
	private static final Pattern AWS_SECRET_ASSIGN_PATTERN = Pattern.compile(
			"(?i)\\baws_secret(?:_access)?_key\\b\\s*[:=]\\s*(['\"]?)([A-Za-z0-9/+=]{40})\\1"
	);
	private static final Pattern GITHUB_TOKEN_PATTERN = Pattern.compile(
			"\\b((?:ghp|gho|ghu|ghs)_[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{16,})\\b"
	);
	private static final Pattern STRIPE_KEY_PATTERN = Pattern.compile(
			"\\b((?:sk|rk)_live_[A-Za-z0-9]{16,})\\b"
	);
	private static final Pattern SLACK_TOKEN_PATTERN = Pattern.compile(
			"\\b(xox[bpars]-[A-Za-z0-9-]{16,})\\b"
	);
	private static final Pattern URL_CREDENTIAL_PATTERN = Pattern.compile(
			"\\b[a-zA-Z][a-zA-Z0-9+.-]*://([^\\s/:@'\"`]+):([^\\s/@'\"`]{6,})@[^\\s/'\"`]+"
	);
	private static final Pattern JWT_PATTERN = Pattern.compile(
			"\\b(eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b"
	);
	private static final Pattern SECRET_ASSIGNMENT_PATTERN = Pattern.compile(
			"(?i)(?:^|[^A-Za-z0-9_])((?:[A-Za-z0-9_]*_)?(?:api_?key|api_?secret|client_?secret|private_?key|secret(?:_?key)?|access_?token|auth_?token|bearer_?token|token|password|passwd))"
					+ "\\s*(?:[:=]|->)\\s*(?:([\"'`])([^\"'`\\r\\n]+)\\2|([^\\s\"'`;,#]+))"
	);

	private static final Pattern UUID_PATTERN = Pattern.compile(
			"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
	);
	private static final Pattern HEX_SHA_PATTERN = Pattern.compile("^(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})$");
	private static final Pattern REPEATED_CHAR_PATTERN = Pattern.compile("(.)\\1{5,}");

	private static final List<String> PLACEHOLDER_MARKERS = List.of(
			"example",
			"your_api_key",
			"your-api-key",
			"your_secret",
			"your-secret",
			"your_token",
			"your-token",
			"changeme",
			"change_me",
			"change-me",
			"dummy",
			"placeholder",
			"replace_me",
			"replace-me",
			"test_token",
			"fake_token",
			"sample_key"
	);

	public List<PolicyFinding> evaluate(
			AgentRecord agent,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (agent == null) {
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
			Path worktreePath,
			ArbiterPolicyConfig config,
			List<ParsedFileChange> changes
	) {
		if (config == null || !config.secretFirewallEnabled() || changes == null || changes.isEmpty()) {
			return List.of();
		}

		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		List<Pattern> allowlist = compileAllowlist(config.secretAllowlistPatterns());
		List<PolicyFinding> findings = new ArrayList<>();

		for (ParsedFileChange change : changes) {
			if (change == null || change.filePath() == null || change.diffSnippet() == null) {
				continue;
			}
			String displayFile = LeaseRegistry.normalizeFilePath(normRepo, change.filePath());
			String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);

			String snippet = change.diffSnippet();
			if (snippet.startsWith("?? ")) {
				scanUntrackedFile(agentId, normRepo, worktreePath, displayFile, fileKey, config, allowlist, findings);
			} else {
				scanUnifiedDiff(agentId, normRepo, displayFile, fileKey, snippet, config, allowlist, findings);
			}
		}

		return List.copyOf(findings);
	}

	/**
	 * Scans an in-memory text payload (such as a pre-write AI coding tool edit) using the active
	 * Secret Firewall rules before any bytes touch disk.
	 */
	public List<PolicyFinding> scanRawContent(
			String agentId,
			String repoPath,
			String filePath,
			String content,
			ArbiterPolicyConfig config
	) {
		if (config == null || !config.secretFirewallEnabled() || content == null || content.isBlank()) {
			return List.of();
		}
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String safePath = (filePath == null || filePath.isBlank()) ? "tool-payload.txt" : filePath;
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, safePath);
		String fileKey = LeaseRegistry.normalizeFileKey(normRepo, displayFile);
		List<Pattern> allowlist = compileAllowlist(config.secretAllowlistPatterns());
		List<PolicyFinding> findings = new ArrayList<>();
		String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
		String[] lines = normalized.split("\n", -1);
		for (int i = 0; i < lines.length; i++) {
			scanLine(agentId, normRepo, displayFile, fileKey, i + 1, lines[i], config, allowlist, findings);
		}
		return List.copyOf(findings);
	}

	private void scanUntrackedFile(
			String agentId,
			String normRepo,
			Path worktreePath,
			String displayFile,
			String fileKey,
			ArbiterPolicyConfig config,
			List<Pattern> allowlist,
			List<PolicyFinding> findings
	) {
		if (worktreePath == null || displayFile == null) {
			return;
		}
		Path target = worktreePath.resolve(displayFile);
		if (!Files.isRegularFile(target)) {
			return;
		}
		byte[] raw;
		try (InputStream in = Files.newInputStream(target)) {
			raw = in.readNBytes(MAX_UNTRACKED_SCAN_BYTES);
		} catch (IOException ex) {
			return;
		}
		if (looksBinary(raw)) {
			return;
		}
		String content = new String(raw, StandardCharsets.UTF_8)
				.replace("\r\n", "\n")
				.replace('\r', '\n');
		String[] lines = content.split("\n", -1);
		for (int i = 0; i < lines.length; i++) {
			scanLine(agentId, normRepo, displayFile, fileKey, i + 1, lines[i], config, allowlist, findings);
		}
	}

	private void scanUnifiedDiff(
			String agentId,
			String normRepo,
			String displayFile,
			String fileKey,
			String diffSnippet,
			ArbiterPolicyConfig config,
			List<Pattern> allowlist,
			List<PolicyFinding> findings
	) {
		String normalized = diffSnippet.replace("\r\n", "\n").replace('\r', '\n');
		String[] lines = normalized.split("\n", -1);
		int currentNewLine = 1;
		for (String line : lines) {
			Matcher hunkMatcher = HUNK_LINE_PATTERN.matcher(line);
			if (hunkMatcher.matches()) {
				try {
					currentNewLine = Math.max(1, Integer.parseInt(hunkMatcher.group(1)));
				} catch (NumberFormatException ignored) {
					currentNewLine = 1;
				}
				continue;
			}
			if (line.startsWith("+") && !line.startsWith("+++")) {
				String addedContent = line.substring(1);
				scanLine(agentId, normRepo, displayFile, fileKey, currentNewLine, addedContent, config, allowlist, findings);
				currentNewLine++;
			} else if (line.startsWith(" ")) {
				currentNewLine++;
			}
		}
	}

	private void scanLine(
			String agentId,
			String normRepo,
			String displayFile,
			String fileKey,
			int lineNumber,
			String lineContent,
			ArbiterPolicyConfig config,
			List<Pattern> allowlist,
			List<PolicyFinding> findings
	) {
		if (lineContent == null || lineContent.isBlank()) {
			return;
		}

		List<DetectedSecret> matches = new ArrayList<>();
		Set<String> seenTokens = new LinkedHashSet<>();

		collectRegexMatches(
				PRIVATE_KEY_PATTERN, 0, "Private key header", "CRITICAL", true,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				AWS_ACCESS_KEY_PATTERN, 1, "AWS Access Key ID", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				AWS_SECRET_ASSIGN_PATTERN, 2, "AWS Secret Access Key", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				GITHUB_TOKEN_PATTERN, 1, "GitHub token", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				STRIPE_KEY_PATTERN, 1, "Stripe API key", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				SLACK_TOKEN_PATTERN, 1, "Slack token", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				URL_CREDENTIAL_PATTERN, 2, "URL embedded credential", "CRITICAL", false,
				lineContent, allowlist, seenTokens, matches
		);
		collectRegexMatches(
				JWT_PATTERN, 1, "JWT/Bearer token", "HIGH", false,
				lineContent, allowlist, seenTokens, matches
		);

		Matcher assignMatcher = SECRET_ASSIGNMENT_PATTERN.matcher(lineContent);
		while (assignMatcher.find()) {
			String keyName = assignMatcher.group(1);
			String candidate = assignMatcher.group(3) != null ? assignMatcher.group(3) : assignMatcher.group(4);
			if (candidate == null || containsKnownSecret(seenTokens, candidate)) {
				continue;
			}
			if (candidate.length() < config.minSecretTokenLength()) {
				continue;
			}
			if (isFalsePositive(candidate, true) || isAllowlisted(allowlist, lineContent, candidate)) {
				continue;
			}
			double entropy = shannonEntropy(candidate);
			if (entropy >= config.minEntropyThreshold()) {
				seenTokens.add(candidate);
				matches.add(new DetectedSecret(
						"High-entropy secret assignment (" + keyName + ")",
						"HIGH",
						candidate,
						false
				));
			}
		}

		if (matches.isEmpty()) {
			return;
		}

		String redactedLine = redactLine(lineContent, matches);
		String snippet = truncate("L" + lineNumber + ": " + redactedLine.trim(), MAX_SNIPPET_LENGTH);

		for (DetectedSecret detected : matches) {
			String preview = detected.headerOnly() ? "[REDACTED_KEY_HEADER]" : redactSecret(detected.secretValue());
			String severity = config.secretAction() == PolicyAction.WARN ? "MEDIUM" : detected.severity();
			String detail = detected.label() + " detected in " + displayFile
					+ " at line " + lineNumber + " (" + preview + ")";
			String fp = PathAndBudgetPolicyEvaluator.fingerprint(
					PolicyRuleType.SECRET_DETECTED,
					agentId,
					normRepo,
					fileKey,
					lineNumber + ":" + detected.label() + ":" + preview
			);
			findings.add(new PolicyFinding(
					PolicyRuleType.SECRET_DETECTED,
					severity,
					config.secretAction(),
					displayFile,
					detail,
					snippet,
					fp
			));
		}
	}

	private void collectRegexMatches(
			Pattern pattern,
			int groupIndex,
			String label,
			String severity,
			boolean headerOnly,
			String lineContent,
			List<Pattern> allowlist,
			Set<String> seenTokens,
			List<DetectedSecret> matches
	) {
		Matcher matcher = pattern.matcher(lineContent);
		while (matcher.find()) {
			String token = matcher.group(groupIndex);
			if (token == null || token.isBlank() || seenTokens.contains(token)) {
				continue;
			}
			if (!headerOnly && isFalsePositive(token, false)) {
				continue;
			}
			if (isAllowlisted(allowlist, lineContent, token)) {
				continue;
			}
			seenTokens.add(token);
			matches.add(new DetectedSecret(label, severity, token, headerOnly));
		}
	}

	private static String redactLine(String lineContent, List<DetectedSecret> matches) {
		List<DetectedSecret> ordered = new ArrayList<>(matches);
		ordered.sort((a, b) -> Integer.compare(b.secretValue().length(), a.secretValue().length()));
		String redacted = lineContent;
		for (DetectedSecret match : ordered) {
			String replacement = match.headerOnly()
					? "[REDACTED_KEY_HEADER]"
					: redactSecret(match.secretValue());
			redacted = redacted.replace(match.secretValue(), replacement);
		}
		return redacted;
	}

	private static boolean containsKnownSecret(Set<String> seenTokens, String candidate) {
		if (seenTokens.contains(candidate)) {
			return true;
		}
		for (String seen : seenTokens) {
			if (candidate.contains(seen)) {
				return true;
			}
		}
		return false;
	}

	public static String redactSecret(String rawSecret) {
		if (rawSecret == null || rawSecret.length() <= 12) {
			return "[REDACTED]";
		}
		return rawSecret.substring(0, 4) + "***" + rawSecret.substring(rawSecret.length() - 4);
	}

	/**
	 * Scrubs any matching credentials, tokens, private key headers, URL passwords,
	 * or high-entropy secret assignments out of arbitrary text before persistence.
	 */
	public static String redactText(String rawText) {
		if (rawText == null || rawText.isEmpty()) {
			return rawText;
		}
		List<DetectedSecret> matches = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();

		collectStaticRegexMatches(PRIVATE_KEY_PATTERN, 0, "Private key header", "CRITICAL", true, rawText, seen, matches);
		collectStaticRegexMatches(AWS_ACCESS_KEY_PATTERN, 1, "AWS access key", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(AWS_SECRET_ASSIGN_PATTERN, 2, "AWS secret key", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(GITHUB_TOKEN_PATTERN, 1, "GitHub token", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(STRIPE_KEY_PATTERN, 1, "Stripe API key", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(SLACK_TOKEN_PATTERN, 1, "Slack token", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(URL_CREDENTIAL_PATTERN, 2, "URL credential", "CRITICAL", false, rawText, seen, matches);
		collectStaticRegexMatches(JWT_PATTERN, 1, "JWT token", "HIGH", false, rawText, seen, matches);

		Matcher assignMatcher = SECRET_ASSIGNMENT_PATTERN.matcher(rawText);
		while (assignMatcher.find()) {
			String candidate = assignMatcher.group(3) != null ? assignMatcher.group(3) : assignMatcher.group(4);
			if (candidate == null || containsKnownSecret(seen, candidate) || candidate.length() < 20) {
				continue;
			}
			if (isFalsePositive(candidate, true)) {
				continue;
			}
			if (shannonEntropy(candidate) >= 4.2) {
				seen.add(candidate);
				matches.add(new DetectedSecret("Secret assignment", "HIGH", candidate, false));
			}
		}

		return matches.isEmpty() ? rawText : redactLine(rawText, matches);
	}

	private static void collectStaticRegexMatches(
			Pattern pattern,
			int groupIndex,
			String label,
			String severity,
			boolean headerOnly,
			String text,
			Set<String> seen,
			List<DetectedSecret> matches
	) {
		Matcher matcher = pattern.matcher(text);
		while (matcher.find()) {
			String token = matcher.group(groupIndex);
			if (token == null || token.isBlank() || seen.contains(token)) {
				continue;
			}
			if (!headerOnly && isFalsePositive(token, false)) {
				continue;
			}
			seen.add(token);
			matches.add(new DetectedSecret(label, severity, token, headerOnly));
		}
	}

	public static double shannonEntropy(String value) {
		if (value == null || value.isEmpty()) {
			return 0.0;
		}
		Map<Character, Integer> counts = new HashMap<>();
		for (int i = 0; i < value.length(); i++) {
			counts.merge(value.charAt(i), 1, Integer::sum);
		}
		double entropy = 0.0;
		double len = value.length();
		for (int count : counts.values()) {
			double p = count / len;
			entropy -= p * (Math.log(p) / Math.log(2));
		}
		return entropy;
	}

	private static boolean isFalsePositive(String candidate, boolean inSecretContext) {
		if (candidate == null || candidate.isBlank()) {
			return true;
		}
		if (UUID_PATTERN.matcher(candidate).matches()) {
			return true;
		}
		if (!inSecretContext && HEX_SHA_PATTERN.matcher(candidate).matches()) {
			return true;
		}
		if (REPEATED_CHAR_PATTERN.matcher(candidate).find() && distinctCharCount(candidate) <= 4) {
			return true;
		}
		if (distinctCharCount(candidate) <= 3) {
			return true;
		}
		String lower = candidate.toLowerCase(Locale.ROOT);
		for (String marker : PLACEHOLDER_MARKERS) {
			if (lower.contains(marker)) {
				return true;
			}
		}
		return false;
	}

	private static int distinctCharCount(String s) {
		return (int) s.chars().distinct().count();
	}

	private static List<Pattern> compileAllowlist(List<String> patterns) {
		if (patterns == null || patterns.isEmpty()) {
			return List.of();
		}
		List<Pattern> compiled = new ArrayList<>(patterns.size());
		for (String raw : patterns) {
			if (raw != null && !raw.isBlank()) {
				compiled.add(Pattern.compile(raw));
			}
		}
		return compiled;
	}

	private static boolean isAllowlisted(List<Pattern> allowlist, String lineContent, String token) {
		for (Pattern p : allowlist) {
			if (p.matcher(token).find() || p.matcher(lineContent).find()) {
				return true;
			}
		}
		return false;
	}

	private static boolean looksBinary(byte[] bytes) {
		int checkLen = Math.min(bytes.length, 8192);
		if (checkLen == 0) {
			return false;
		}
		int suspiciousControl = 0;
		for (int i = 0; i < checkLen; i++) {
			int b = bytes[i] & 0xFF;
			if (b == 0) {
				return true;
			}
			if (b < 0x20 && b != '\n' && b != '\r' && b != '\t') {
				suspiciousControl++;
			}
		}
		return suspiciousControl > Math.max(4, checkLen / 10);
	}

	private static String truncate(String text, int maxLen) {
		if (text == null || text.length() <= maxLen) {
			return text;
		}
		return text.substring(0, maxLen - 3) + "...";
	}

	private record DetectedSecret(
			String label,
			String severity,
			String secretValue,
			boolean headerOnly
	) {
	}

}

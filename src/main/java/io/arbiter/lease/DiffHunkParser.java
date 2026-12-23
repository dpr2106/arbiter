package io.arbiter.lease;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses {@code git diff -U0 HEAD} output and {@code git status --porcelain} untracked entries
 * into file-level modified line ranges and unified diff snippets.
 */
public final class DiffHunkParser {

	private static final Pattern HUNK_HEADER_PATTERN =
			Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$");
	private static final Pattern DIFF_GIT_HEADER_PATTERN =
			Pattern.compile("^diff --git a/(.+?) b/(.+)$");

	private DiffHunkParser() {
	}

	/**
	 * Inclusive 1-based line range within a file.
	 */
	public record LineRange(int startLine, int endLine) {
		public LineRange {
			if (startLine < 1 || endLine < startLine) {
				throw new IllegalArgumentException(
						"Invalid line range: startLine=" + startLine + ", endLine=" + endLine
				);
			}
		}

		public static LineRange fullFile() {
			return new LineRange(1, Integer.MAX_VALUE);
		}

		public String format() {
			if (startLine == 1 && endLine == Integer.MAX_VALUE) {
				return "1-MAX";
			}
			if (startLine == endLine) {
				return String.valueOf(startLine);
			}
			return startLine + "-" + endLine;
		}
	}

	/**
	 * Structured representation of all modified hunks (or untracked whole-file change) for one file.
	 */
	public record ParsedFileChange(
			String filePath,
			List<LineRange> ranges,
			String diffSnippet
	) {
	}

	public static List<ParsedFileChange> parse(String diffOutput, String statusOutput) {
		Map<String, ParsedFileChange> byPath = new LinkedHashMap<>();

		if (diffOutput != null && !diffOutput.isBlank()) {
			parseDiffOutput(normalizeNewlines(diffOutput), byPath);
		}
		if (statusOutput != null && !statusOutput.isBlank()) {
			parseUntrackedStatus(normalizeNewlines(statusOutput), byPath);
		}

		return List.copyOf(byPath.values());
	}

	private static void parseDiffOutput(String normalizedDiff, Map<String, ParsedFileChange> byPath) {
		String[] lines = normalizedDiff.split("\n", -1);
		List<String> currentBlock = new ArrayList<>();

		for (String line : lines) {
			if (line.startsWith("diff --git ") && !currentBlock.isEmpty()) {
				flushDiffBlock(currentBlock, byPath);
				currentBlock.clear();
			}
			if (!currentBlock.isEmpty() || line.startsWith("diff --git ")) {
				currentBlock.add(line);
			}
		}
		if (!currentBlock.isEmpty()) {
			flushDiffBlock(currentBlock, byPath);
		}
	}

	private static void flushDiffBlock(List<String> block, Map<String, ParsedFileChange> byPath) {
		String headerPath = null;
		String plusPath = null;
		String minusPath = null;
		List<LineRange> ranges = new ArrayList<>();

		for (String line : block) {
			if (line.startsWith("diff --git ")) {
				Matcher headerMatcher = DIFF_GIT_HEADER_PATTERN.matcher(line);
				if (headerMatcher.matches()) {
					headerPath = cleanGitPath(headerMatcher.group(2));
				}
			} else if (line.startsWith("+++ ")) {
				String raw = line.substring(4).trim();
				if (!"/dev/null".equals(raw)) {
					plusPath = stripPrefix(cleanGitPath(raw), "b/");
				}
			} else if (line.startsWith("--- ")) {
				String raw = line.substring(4).trim();
				if (!"/dev/null".equals(raw)) {
					minusPath = stripPrefix(cleanGitPath(raw), "a/");
				}
			} else if (line.startsWith("@@ ")) {
				LineRange range = parseHunkHeader(line);
				if (range != null) {
					ranges.add(range);
				}
			}
		}

		String filePath = plusPath != null ? plusPath : (minusPath != null ? minusPath : headerPath);
		if (filePath == null || filePath.isBlank()) {
			return;
		}
		if (ranges.isEmpty()) {
			ranges.add(LineRange.fullFile());
		}

		String snippet = String.join("\n", block).trim();
		byPath.put(filePath, new ParsedFileChange(filePath, List.copyOf(ranges), snippet));
	}

	private static LineRange parseHunkHeader(String line) {
		Matcher m = HUNK_HEADER_PATTERN.matcher(line);
		if (!m.matches()) {
			return null;
		}

		int oldStart = Integer.parseInt(m.group(1));
		int oldCount = m.group(2) != null ? Integer.parseInt(m.group(2)) : 1;
		int newStart = Integer.parseInt(m.group(3));
		int newCount = m.group(4) != null ? Integer.parseInt(m.group(4)) : 1;

		if (newCount > 0) {
			int start = Math.max(1, newStart);
			int end = start + newCount - 1;
			return new LineRange(start, end);
		}

		// Pure deletion (newCount == 0): anchor on the deleted lines in HEAD coordinates
		// so collisions with another agent modifying those same HEAD lines are detected.
		int start = Math.max(1, oldStart);
		int end = start + Math.max(1, oldCount) - 1;
		return new LineRange(start, end);
	}

	private static void parseUntrackedStatus(String normalizedStatus, Map<String, ParsedFileChange> byPath) {
		String[] lines = normalizedStatus.split("\n", -1);
		for (String line : lines) {
			if (!line.startsWith("?? ")) {
				continue;
			}
			String rawPath = line.substring(3).trim();
			if (rawPath.isEmpty()) {
				continue;
			}
			String filePath = cleanGitPath(rawPath).replace('\\', '/');
			if (filePath.endsWith("/")) {
				continue;
			}
			byPath.putIfAbsent(
					filePath,
					new ParsedFileChange(filePath, List.of(LineRange.fullFile()), "?? " + filePath)
			);
		}
	}

	private static String normalizeNewlines(String input) {
		return input.replace("\r\n", "\n").replace('\r', '\n');
	}

	private static String stripPrefix(String value, String prefix) {
		return value.startsWith(prefix) ? value.substring(prefix.length()) : value;
	}

	private static String cleanGitPath(String rawPath) {
		String trimmed = rawPath.trim();
		if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
			String inner = trimmed.substring(1, trimmed.length() - 1);
			return inner
					.replace("\\\"", "\"")
					.replace("\\\\", "\\")
					.replace("\\t", "\t");
		}
		return trimmed;
	}

}

package io.arbiter.lease;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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
		String renameToPath = null;
		String plusPath = null;
		String minusPath = null;
		List<LineRange> ranges = new ArrayList<>();

		for (String line : block) {
			if (line.startsWith("diff --git ")) {
				headerPath = parseDiffGitDestination(line);
			} else if (line.startsWith("rename to ")) {
				renameToPath = cleanGitPath(line.substring("rename to ".length()));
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

		String filePath = plusPath != null ? plusPath
				: (renameToPath != null ? renameToPath : (minusPath != null ? minusPath : headerPath));
		if (filePath == null || filePath.isBlank()) {
			return;
		}
		filePath = filePath.replace('\\', '/');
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

	/**
	 * Decodes a Git path token from diff or porcelain output, unquoting C-style escapes and
	 * UTF-8 octal byte sequences (e.g. {@code "src/Caf\303\251Service.java"}).
	 */
	public static String cleanGitPath(String rawPath) {
		if (rawPath == null) {
			return "";
		}
		String trimmed = rawPath.trim();
		if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
			String inner = trimmed.substring(1, trimmed.length() - 1);
			return decodeGitEscapes(inner);
		}
		return trimmed;
	}

	private static String parseDiffGitDestination(String diffGitLine) {
		String rest = diffGitLine.substring("diff --git ".length()).trim();
		List<String> tokens = splitGitHeaderTokens(rest);
		if (tokens.size() >= 2) {
			return stripPrefix(cleanGitPath(tokens.get(1)), "b/");
		}
		Matcher headerMatcher = DIFF_GIT_HEADER_PATTERN.matcher(diffGitLine);
		if (headerMatcher.matches()) {
			return cleanGitPath(headerMatcher.group(2));
		}
		return null;
	}

	private static List<String> splitGitHeaderTokens(String rest) {
		List<String> tokens = new ArrayList<>(2);
		int i = 0;
		int len = rest.length();
		while (i < len) {
			while (i < len && rest.charAt(i) == ' ') {
				i++;
			}
			if (i >= len) {
				break;
			}
			if (rest.charAt(i) == '"') {
				int start = i;
				i++;
				while (i < len) {
					char c = rest.charAt(i);
					if (c == '\\' && i + 1 < len) {
						i += 2;
						continue;
					}
					if (c == '"') {
						i++;
						break;
					}
					i++;
				}
				tokens.add(rest.substring(start, i));
			} else {
				// For unquoted paths with spaces, split at the " b/" boundary if present.
				if (tokens.isEmpty()) {
					int splitIdx = rest.indexOf(" b/", i);
					if (splitIdx > i) {
						tokens.add(rest.substring(i, splitIdx));
						tokens.add(rest.substring(splitIdx + 1));
						break;
					}
				}
				int end = rest.indexOf(' ', i);
				if (end < 0) {
					tokens.add(rest.substring(i));
					break;
				}
				tokens.add(rest.substring(i, end));
				i = end + 1;
			}
		}
		return tokens;
	}

	private static String decodeGitEscapes(String escaped) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(escaped.length());
		int len = escaped.length();
		for (int i = 0; i < len; i++) {
			char c = escaped.charAt(i);
			if (c == '\\' && i + 1 < len) {
				char next = escaped.charAt(i + 1);
				if (isOctalDigit(next) && i + 3 < len
						&& isOctalDigit(escaped.charAt(i + 2))
						&& isOctalDigit(escaped.charAt(i + 3))) {
					int octal = Integer.parseInt(escaped.substring(i + 1, i + 4), 8);
					bytes.write(octal & 0xFF);
					i += 3;
					continue;
				}
				switch (next) {
					case '"' -> { bytes.write('"'); i++; continue; }
					case '\\' -> { bytes.write('\\'); i++; continue; }
					case 't' -> { bytes.write('\t'); i++; continue; }
					case 'n' -> { bytes.write('\n'); i++; continue; }
					case 'r' -> { bytes.write('\r'); i++; continue; }
					case 'b' -> { bytes.write('\b'); i++; continue; }
					case 'f' -> { bytes.write('\f'); i++; continue; }
					case 'a' -> { bytes.write(0x07); i++; continue; }
					case 'v' -> { bytes.write(0x0B); i++; continue; }
					default -> {
						bytes.write(next);
						i++;
						continue;
					}
				}
			}
			byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
			bytes.writeBytes(utf8);
		}
		return bytes.toString(StandardCharsets.UTF_8);
	}

	private static boolean isOctalDigit(char c) {
		return c >= '0' && c <= '7';
	}

}

package io.arbiter.semantic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Comment- and literal-aware source scanner that masks comments and string/char/template literals
 * while preserving exact character offsets and 1-based line numbers.
 */
public final class SourceScanner {

	private SourceScanner() {
	}

	/**
	 * Immutable scanned representation of a normalized source file.
	 */
	public static final class ScannedSource {

		private final String normalized;
		private final String sanitized;
		private final int[] lineStarts;

		private ScannedSource(String normalized, String sanitized, int[] lineStarts) {
			this.normalized = normalized;
			this.sanitized = sanitized;
			this.lineStarts = lineStarts;
		}

		public String normalized() {
			return normalized;
		}

		public String sanitized() {
			return sanitized;
		}

		public int lineCount() {
			return lineStarts.length;
		}

		/**
		 * Returns the 1-based line number for a 0-based character offset in {@link #sanitized()}.
		 */
		public int lineAt(int offset) {
			if (offset <= 0) {
				return 1;
			}
			int clamped = Math.min(offset, sanitized.length());
			int idx = Arrays.binarySearch(lineStarts, clamped);
			return idx >= 0 ? idx + 1 : -idx - 1;
		}

		public int findMatchingParen(int openParenIndex) {
			return findMatchingDelimiter(sanitized, openParenIndex, '(', ')');
		}

		public int findMatchingBrace(int openBraceIndex) {
			return findMatchingDelimiter(sanitized, openBraceIndex, '{', '}');
		}

		/**
		 * Counts comma-separated arguments inside balanced parentheses starting at {@code openParenIndex}.
		 * Returns {@code -1} if {@code openParenIndex} is not {@code '('} or parentheses are unclosed.
		 */
		public int countArguments(int openParenIndex) {
			if (openParenIndex < 0 || openParenIndex >= sanitized.length()
					|| sanitized.charAt(openParenIndex) != '(') {
				return -1;
			}
			int closeParen = findMatchingParen(openParenIndex);
			if (closeParen < 0) {
				return -1;
			}
			String inside = sanitized.substring(openParenIndex + 1, closeParen);
			return countTopLevelArguments(inside);
		}
	}

	public static ScannedSource scan(String rawContent) {
		return scan(rawContent, true, true, false, false, false);
	}

	public static ScannedSource scan(String rawContent, Language language) {
		if (language == Language.PYTHON) {
			return scan(rawContent, false, true, false, true, false);
		}
		if (language == Language.TYPESCRIPT || language == Language.JAVASCRIPT) {
			return scan(rawContent, true, false, true, false, false);
		}
		if (language == Language.CPP) {
			return scan(rawContent, true, false, false, false, true);
		}
		if (language == null) {
			return scan(rawContent, true, true, false, false, false);
		}
		return scan(rawContent, true, false, false, false, false);
	}

	public static ScannedSource scan(String rawContent, boolean slashComments, boolean hashComments) {
		return scan(rawContent, slashComments, hashComments, false, false, false);
	}

	public static ScannedSource scan(
			String rawContent,
			boolean slashComments,
			boolean hashComments,
			boolean regexLiterals
	) {
		return scan(rawContent, slashComments, hashComments, regexLiterals, false, false);
	}

	private static ScannedSource scan(
			String rawContent,
			boolean slashComments,
			boolean hashComments,
			boolean regexLiterals,
			boolean pythonFStrings,
			boolean cppRawStrings
	) {
		String normalized = normalizeNewlines(rawContent == null ? "" : rawContent);
		int len = normalized.length();
		char[] out = new char[len];

		List<Integer> lineStartList = new ArrayList<>();
		lineStartList.add(0);

		int i = 0;
		while (i < len) {
			char c = normalized.charAt(i);
			char next = (i + 1 < len) ? normalized.charAt(i + 1) : '\0';

			if (c == '\n') {
				out[i] = '\n';
				lineStartList.add(i + 1);
				i++;
				continue;
			}

			if (slashComments && c == '/' && next == '/') {
				i = consumeLineComment(normalized, out, i);
				continue;
			}

			if (slashComments && c == '/' && next == '*') {
				i = consumeBlockComment(normalized, out, i, lineStartList);
				continue;
			}

			if (hashComments && c == '#') {
				i = consumeLineComment(normalized, out, i);
				continue;
			}

			if (regexLiterals && c == '/' && isRegexLiteralStart(out, i)) {
				i = consumeRegexLiteral(normalized, out, i, lineStartList);
				continue;
			}

			if (cppRawStrings && c == '"' && isCppRawStringPrefix(normalized, i)) {
				int nextIndex = consumeCppRawString(normalized, out, i, lineStartList);
				if (nextIndex > i) {
					i = nextIndex;
					continue;
				}
			}

			if ((c == '"' || c == '\'') && i + 2 < len
					&& normalized.charAt(i + 1) == c && normalized.charAt(i + 2) == c) {
				boolean fString = pythonFStrings && isPythonFStringPrefix(normalized, i);
				i = consumeTripleQuoted(normalized, out, i, c, lineStartList, fString);
				continue;
			}

			if (c == '"' || c == '\'' || c == '`') {
				boolean fString = pythonFStrings && (c == '"' || c == '\'') && isPythonFStringPrefix(normalized, i);
				i = consumeQuotedLiteral(normalized, out, i, c, lineStartList, fString);
				continue;
			}

			out[i] = c;
			i++;
		}

		int[] lineStarts = new int[lineStartList.size()];
		for (int k = 0; k < lineStartList.size(); k++) {
			lineStarts[k] = lineStartList.get(k);
		}
		return new ScannedSource(normalized, new String(out), lineStarts);
	}

	public static int countTopLevelArguments(String insideParens) {
		if (insideParens == null || insideParens.isBlank()) {
			return 0;
		}
		return splitTopLevel(insideParens, false).size();
	}

	public static List<String> splitTopLevelParameters(String insideParens) {
		if (insideParens == null || insideParens.isBlank()) {
			return List.of();
		}
		return splitTopLevel(insideParens, true);
	}

	private static List<String> splitTopLevel(String text, boolean alwaysTrackGenerics) {
		List<String> parts = new ArrayList<>();
		int parenDepth = 0;
		int braceDepth = 0;
		int bracketDepth = 0;
		int angleDepth = 0;
		int start = 0;
		int len = text.length();

		for (int i = 0; i < len; i++) {
			char c = text.charAt(i);
			switch (c) {
				case '(' -> parenDepth++;
				case ')' -> {
					if (parenDepth > 0) {
						parenDepth--;
					}
				}
				case '{' -> braceDepth++;
				case '}' -> {
					if (braceDepth > 0) {
						braceDepth--;
					}
				}
				case '[' -> bracketDepth++;
				case ']' -> {
					if (bracketDepth > 0) {
						bracketDepth--;
					}
				}
				case '<' -> {
					if (alwaysTrackGenerics || looksLikeGenericOpen(text, i)) {
						angleDepth++;
					}
				}
				case '>' -> {
					if (angleDepth > 0) {
						angleDepth--;
					}
				}
				case ',' -> {
					if (parenDepth == 0 && braceDepth == 0 && bracketDepth == 0 && angleDepth == 0) {
						String token = text.substring(start, i).trim();
						if (!token.isEmpty()) {
							parts.add(token);
						}
						start = i + 1;
					}
				}
				default -> {
				}
			}
		}

		String tail = text.substring(start).trim();
		if (!tail.isEmpty()) {
			parts.add(tail);
		}
		return List.copyOf(parts);
	}

	private static boolean looksLikeGenericOpen(String text, int openIndex) {
		// Check whether a '<' inside an expression looks like a balanced generic type argument
		// list (e.g., Pair<String, Integer>) rather than a less-than comparison (a < b, c > d).
		int prevIdx = openIndex - 1;
		while (prevIdx >= 0 && Character.isWhitespace(text.charAt(prevIdx))) {
			prevIdx--;
		}
		if (prevIdx < 0) {
			return false;
		}
		char prev = text.charAt(prevIdx);
		if (!Character.isJavaIdentifierPart(prev) && prev != '.' && prev != '>') {
			return false;
		}

		int depth = 1;
		int len = text.length();
		for (int j = openIndex + 1; j < len; j++) {
			char ch = text.charAt(j);
			if (ch == '<') {
				depth++;
			} else if (ch == '>') {
				depth--;
				if (depth == 0) {
					int after = j + 1;
					while (after < len && Character.isWhitespace(text.charAt(after))) {
						after++;
					}
					if (after >= len) {
						return true;
					}
					char next = text.charAt(after);
					return next == '(' || next == '.' || next == ',' || next == ')' || next == '['
							|| next == ':';
				}
			} else if (ch == ';' || ch == '{' || ch == '}' || ch == '=' || ch == '!'
					|| ch == '+' || ch == '-' || ch == '*' || ch == '/') {
				return false;
			}
		}
		return false;
	}

	private static int findMatchingDelimiter(String text, int openIndex, char openChar, char closeChar) {
		if (openIndex < 0 || openIndex >= text.length() || text.charAt(openIndex) != openChar) {
			return -1;
		}
		int depth = 0;
		for (int i = openIndex; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == openChar) {
				depth++;
			} else if (c == closeChar) {
				depth--;
				if (depth == 0) {
					return i;
				}
			}
		}
		return -1;
	}

	private static int consumeLineComment(String src, char[] out, int start) {
		int i = start;
		while (i < src.length() && src.charAt(i) != '\n') {
			out[i] = ' ';
			i++;
		}
		return i;
	}

	private static int consumeBlockComment(String src, char[] out, int start, List<Integer> lineStarts) {
		out[start] = ' ';
		out[start + 1] = ' ';
		int i = start + 2;
		int len = src.length();
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				i++;
				continue;
			}
			if (c == '*' && i + 1 < len && src.charAt(i + 1) == '/') {
				out[i] = ' ';
				out[i + 1] = ' ';
				return i + 2;
			}
			out[i] = ' ';
			i++;
		}
		return len;
	}

	private static int consumeTripleQuoted(
			String src,
			char[] out,
			int start,
			char quote,
			List<Integer> lineStarts,
			boolean fString
	) {
		out[start] = quote;
		out[start + 1] = ' ';
		out[start + 2] = ' ';
		int i = start + 3;
		int len = src.length();
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				i++;
				continue;
			}
			if (c == '\\' && i + 1 < len) {
				out[i] = ' ';
				i++;
				if (src.charAt(i) == '\n') {
					out[i] = '\n';
					lineStarts.add(i + 1);
				} else {
					out[i] = ' ';
				}
				i++;
				continue;
			}
			if (fString && c == '{') {
				if (i + 1 < len && src.charAt(i + 1) == '{') {
					out[i] = ' ';
					out[i + 1] = ' ';
					i += 2;
					continue;
				}
				i = consumeFStringInterpolation(src, out, i, lineStarts);
				continue;
			}
			if (fString && c == '}' && i + 1 < len && src.charAt(i + 1) == '}') {
				out[i] = ' ';
				out[i + 1] = ' ';
				i += 2;
				continue;
			}
			if (c == quote && i + 2 < len && src.charAt(i + 1) == quote && src.charAt(i + 2) == quote) {
				out[i] = ' ';
				out[i + 1] = ' ';
				out[i + 2] = quote;
				return i + 3;
			}
			out[i] = ' ';
			i++;
		}
		return len;
	}

	private static int consumeQuotedLiteral(
			String src,
			char[] out,
			int start,
			char quote,
			List<Integer> lineStarts,
			boolean fString
	) {
		out[start] = quote;
		int i = start + 1;
		int len = src.length();
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				// Standard single/double quoted strings end on unescaped newline unless template literal.
				if (quote != '`') {
					return i + 1;
				}
				i++;
				continue;
			}
			if (c == '\\' && i + 1 < len) {
				out[i] = ' ';
				i++;
				if (src.charAt(i) == '\n') {
					out[i] = '\n';
					lineStarts.add(i + 1);
				} else {
					out[i] = ' ';
				}
				i++;
				continue;
			}
			if (fString && c == '{') {
				if (i + 1 < len && src.charAt(i + 1) == '{') {
					out[i] = ' ';
					out[i + 1] = ' ';
					i += 2;
					continue;
				}
				i = consumeFStringInterpolation(src, out, i, lineStarts);
				continue;
			}
			if (fString && c == '}' && i + 1 < len && src.charAt(i + 1) == '}') {
				out[i] = ' ';
				out[i + 1] = ' ';
				i += 2;
				continue;
			}
			if (c == quote) {
				out[i] = quote;
				return i + 1;
			}
			out[i] = ' ';
			i++;
		}
		return len;
	}

	private static boolean isPythonFStringPrefix(String src, int quoteIndex) {
		if (quoteIndex <= 0) {
			return false;
		}
		boolean hasF = false;
		int idx = quoteIndex - 1;
		int count = 0;
		while (idx >= 0 && count < 2) {
			char ch = Character.toLowerCase(src.charAt(idx));
			if (ch == 'f') {
				hasF = true;
				idx--;
				count++;
			} else if (ch == 'r' || ch == 'u' || ch == 'b') {
				idx--;
				count++;
			} else {
				break;
			}
		}
		if (!hasF) {
			return false;
		}
		return idx < 0 || !Character.isJavaIdentifierPart(src.charAt(idx));
	}

	private static int consumeFStringInterpolation(
			String src,
			char[] out,
			int openBraceIndex,
			List<Integer> lineStarts
	) {
		out[openBraceIndex] = ' ';
		int i = openBraceIndex + 1;
		int len = src.length();
		int braceDepth = 1;
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				i++;
				continue;
			}
			if ((c == '"' || c == '\'') && i + 2 < len
					&& src.charAt(i + 1) == c && src.charAt(i + 2) == c) {
				boolean nestedF = isPythonFStringPrefix(src, i);
				i = consumeTripleQuoted(src, out, i, c, lineStarts, nestedF);
				continue;
			}
			if (c == '"' || c == '\'') {
				boolean nestedF = isPythonFStringPrefix(src, i);
				i = consumeQuotedLiteral(src, out, i, c, lineStarts, nestedF);
				continue;
			}
			if (c == '#') {
				i = consumeLineComment(src, out, i);
				continue;
			}
			if (c == '{') {
				braceDepth++;
				out[i] = '{';
				i++;
				continue;
			}
			if (c == '}') {
				braceDepth--;
				if (braceDepth == 0) {
					out[i] = ' ';
					return i + 1;
				}
				out[i] = '}';
				i++;
				continue;
			}
			out[i] = c;
			i++;
		}
		return len;
	}

	private static boolean isRegexLiteralStart(char[] out, int slashIndex) {
		int j = slashIndex - 1;
		while (j >= 0 && Character.isWhitespace(out[j])) {
			j--;
		}
		if (j < 0) {
			return true;
		}
		char prev = out[j];
		if ((prev == '+' || prev == '-') && j > 0 && out[j - 1] == prev) {
			return false;
		}
		if ("=([{:;,!&|?+-*%^~<>".indexOf(prev) >= 0) {
			return true;
		}
		if (Character.isJavaIdentifierPart(prev)) {
			int end = j + 1;
			while (j >= 0 && Character.isJavaIdentifierPart(out[j])) {
				j--;
			}
			String word = new String(out, j + 1, end - (j + 1));
			return "return".equals(word) || "throw".equals(word) || "case".equals(word)
					|| "default".equals(word) || "yield".equals(word) || "await".equals(word)
					|| "typeof".equals(word) || "void".equals(word) || "delete".equals(word)
					|| "in".equals(word) || "instanceof".equals(word) || "of".equals(word)
					|| "new".equals(word) || "else".equals(word) || "do".equals(word);
		}
		return false;
	}

	private static int consumeRegexLiteral(
			String src,
			char[] out,
			int start,
			List<Integer> lineStarts
	) {
		out[start] = '/';
		int i = start + 1;
		int len = src.length();
		boolean inCharClass = false;
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				return i + 1;
			}
			if (c == '\\' && i + 1 < len) {
				out[i] = ' ';
				i++;
				if (src.charAt(i) == '\n') {
					out[i] = '\n';
					lineStarts.add(i + 1);
					return i + 1;
				}
				out[i] = ' ';
				i++;
				continue;
			}
			if (c == '[') {
				inCharClass = true;
				out[i] = ' ';
				i++;
				continue;
			}
			if (c == ']' && inCharClass) {
				inCharClass = false;
				out[i] = ' ';
				i++;
				continue;
			}
			if (c == '/' && !inCharClass) {
				out[i] = '/';
				i++;
				while (i < len && Character.isLetter(src.charAt(i))) {
					out[i] = src.charAt(i);
					i++;
				}
				return i;
			}
			out[i] = ' ';
			i++;
		}
		return len;
	}

	private static boolean isCppRawStringPrefix(String src, int quoteIndex) {
		if (quoteIndex <= 0 || src.charAt(quoteIndex - 1) != 'R') {
			return false;
		}
		int idx = quoteIndex - 2;
		if (idx >= 0) {
			char ch = src.charAt(idx);
			if (ch == '8' && idx > 0 && src.charAt(idx - 1) == 'u') {
				idx -= 2;
			} else if (ch == 'u' || ch == 'U' || ch == 'L') {
				idx--;
			}
		}
		return idx < 0 || !Character.isJavaIdentifierPart(src.charAt(idx));
	}

	private static int consumeCppRawString(
			String src,
			char[] out,
			int openQuoteIndex,
			List<Integer> lineStarts
	) {
		int len = src.length();
		int delimStart = openQuoteIndex + 1;
		int parenIdx = delimStart;
		while (parenIdx < len && parenIdx - delimStart <= 16) {
			char ch = src.charAt(parenIdx);
			if (ch == '(') {
				break;
			}
			if (Character.isWhitespace(ch) || ch == '\\' || ch == ')') {
				return -1;
			}
			parenIdx++;
		}
		if (parenIdx >= len || src.charAt(parenIdx) != '(') {
			return -1;
		}
		String delimiter = src.substring(delimStart, parenIdx);
		String closing = ")" + delimiter + "\"";

		for (int k = openQuoteIndex; k <= parenIdx; k++) {
			out[k] = k == openQuoteIndex ? '"' : ' ';
		}

		int i = parenIdx + 1;
		while (i < len) {
			char c = src.charAt(i);
			if (c == '\n') {
				out[i] = '\n';
				lineStarts.add(i + 1);
				i++;
				continue;
			}
			if (c == ')' && src.startsWith(closing, i)) {
				int end = i + closing.length();
				for (int k = i; k < end; k++) {
					out[k] = k == end - 1 ? '"' : ' ';
				}
				return end;
			}
			out[i] = ' ';
			i++;
		}
		return len;
	}

	private static String normalizeNewlines(String raw) {
		return raw.replace("\r\n", "\n").replace('\r', '\n');
	}

}

package io.arbiter.semantic;

import io.arbiter.semantic.SourceScanner.ScannedSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency indentation-aware Python symbol and call-site extractor backed by {@link SourceScanner}.
 */
public class PythonSymbolExtractor implements LanguageSymbolExtractor {

	private static final Set<String> PYTHON_KEYWORDS = Set.of(
			"if", "elif", "else", "while", "for", "return", "yield", "assert",
			"del", "raise", "with", "except", "try", "finally", "lambda",
			"def", "class", "async", "await", "import", "from", "as",
			"pass", "break", "continue", "global", "nonlocal", "not", "and", "or",
			"in", "is", "match", "case"
	);

	private static final Pattern CLASS_PATTERN =
			Pattern.compile("^\\s*class\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
	private static final Pattern DEF_PATTERN =
			Pattern.compile("^\\s*(?:async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");
	private static final Pattern DECORATOR_PATTERN =
			Pattern.compile("^\\s*@([A-Za-z_][A-Za-z0-9_.]*)");

	private static final class ScopeFrame {
		final SymbolKind kind;
		final String name;
		final String qualifiedName;
		final String enclosingType;
		final int indent;
		final int startLine;
		final String signature;
		final List<String> paramTypes;
		final int minRequiredParams;
		int lastContentLine;

		ScopeFrame(
				SymbolKind kind,
				String name,
				String qualifiedName,
				String enclosingType,
				int indent,
				int startLine,
				String signature,
				List<String> paramTypes,
				int minRequiredParams
		) {
			this.kind = kind;
			this.name = name;
			this.qualifiedName = qualifiedName;
			this.enclosingType = enclosingType;
			this.indent = indent;
			this.startLine = startLine;
			this.signature = signature;
			this.paramTypes = paramTypes;
			this.minRequiredParams = minRequiredParams;
			this.lastContentLine = startLine;
		}
	}

	@Override
	public boolean supports(String filePath) {
		return Language.fromFilePath(filePath)
				.map(lang -> lang == Language.PYTHON)
				.orElse(false);
	}

	@Override
	public Language language() {
		return Language.PYTHON;
	}

	@Override
	public FileSymbolSnapshot extract(String filePath, String content) {
		ScannedSource scanned = SourceScanner.scan(content, Language.PYTHON);
		String s = scanned.sanitized();
		String[] lines = s.split("\n", -1);

		List<SymbolDefinition> symbols = new ArrayList<>();
		Set<Integer> excludedParenOffsets = new HashSet<>();
		Deque<ScopeFrame> scopeStack = new ArrayDeque<>();
		List<String> pendingDecorators = new ArrayList<>();

		int[] lineStartOffsets = computeLineStarts(lines);
		int parenBalance = 0;

		for (int idx = 0; idx < lines.length; idx++) {
			String line = lines[idx];
			int lineNum = idx + 1;
			int lineOffset = lineStartOffsets[idx];

			boolean inContinuation = parenBalance > 0;
			parenBalance = updateDelimiterBalance(line, parenBalance);

			if (line.isBlank()) {
				continue;
			}

			int indent = leadingIndent(line);
			if (!inContinuation) {
				while (!scopeStack.isEmpty() && indent <= scopeStack.peek().indent) {
					closeFrame(scopeStack.pop(), symbols);
				}
				for (ScopeFrame frame : scopeStack) {
					frame.lastContentLine = lineNum;
				}
			} else {
				for (ScopeFrame frame : scopeStack) {
					frame.lastContentLine = lineNum;
				}
				continue;
			}

			Matcher decMatcher = DECORATOR_PATTERN.matcher(line);
			if (decMatcher.find()) {
				pendingDecorators.add(decMatcher.group(1));
				int parenInLine = line.indexOf('(');
				if (parenInLine >= 0) {
					excludedParenOffsets.add(lineOffset + parenInLine);
				}
				continue;
			}

			Matcher classMatcher = CLASS_PATTERN.matcher(line);
			if (classMatcher.find()) {
				String name = classMatcher.group(1);
				String enclosing = currentClassQualifiedName(scopeStack);
				String qualified = enclosing == null ? name : enclosing + "." + name;
				int parenInLine = line.indexOf('(', classMatcher.end());
				if (parenInLine >= 0) {
					excludedParenOffsets.add(lineOffset + parenInLine);
				}
				scopeStack.push(new ScopeFrame(
						SymbolKind.CLASS,
						name,
						qualified,
						enclosing,
						indent,
						lineNum,
						name,
						List.of(),
						0
				));
				pendingDecorators.clear();
				continue;
			}

			Matcher defMatcher = DEF_PATTERN.matcher(line);
			if (defMatcher.find()) {
				String name = defMatcher.group(1);
				int openParenAbs = lineOffset + defMatcher.end() - 1;
				excludedParenOffsets.add(openParenAbs);
				int closeParenAbs = scanned.findMatchingParen(openParenAbs);

				String enclosingClass = currentClassQualifiedName(scopeStack);
				boolean insideClass = enclosingClass != null && !scopeStack.isEmpty()
						&& scopeStack.peek().kind == SymbolKind.CLASS;

				List<String> paramTypes = List.of();
				int minRequiredParams = 0;
				if (closeParenAbs > openParenAbs) {
					String insideParens = s.substring(openParenAbs + 1, closeParenAbs);
					ParsedPythonParams parsed = parsePythonParametersDetailed(insideParens, insideClass, pendingDecorators);
					paramTypes = parsed.types();
					minRequiredParams = parsed.minRequired();
				}

				String signature = name + "(" + String.join(", ", paramTypes) + ")";
				String qualified = enclosingClass == null ? name : enclosingClass + "." + name;
				SymbolKind kind = insideClass ? SymbolKind.METHOD : SymbolKind.FUNCTION;

				scopeStack.push(new ScopeFrame(
						kind,
						name,
						qualified,
						enclosingClass,
						indent,
						lineNum,
						signature,
						paramTypes,
						minRequiredParams
				));
				pendingDecorators.clear();
				continue;
			}

			pendingDecorators.clear();
		}

		while (!scopeStack.isEmpty()) {
			closeFrame(scopeStack.pop(), symbols);
		}

		// Keep source declaration order (by startLine ascending).
		symbols.sort((a, b) -> Integer.compare(a.startLine(), b.startLine()));

		List<CallSite> callSites = extractCallSites(s, scanned, excludedParenOffsets);
		return new FileSymbolSnapshot(filePath, Language.PYTHON, symbols, callSites);
	}

	private static void closeFrame(ScopeFrame frame, List<SymbolDefinition> symbols) {
		symbols.add(new SymbolDefinition(
				frame.qualifiedName,
				frame.name,
				frame.enclosingType,
				frame.kind,
				frame.signature,
				frame.paramTypes,
				frame.paramTypes.size(),
				frame.startLine,
				Math.max(frame.startLine, frame.lastContentLine),
				frame.minRequiredParams
		));
	}

	private record ParsedPythonParams(List<String> types, int minRequired) {
	}

	private static ParsedPythonParams parsePythonParametersDetailed(
			String insideParens,
			boolean insideClass,
			List<String> decorators
	) {
		List<String> rawParams = SourceScanner.splitTopLevelParameters(insideParens);
		if (rawParams.isEmpty()) {
			return new ParsedPythonParams(List.of(), 0);
		}

		boolean isStaticMethod = decorators.stream()
				.anyMatch(d -> "staticmethod".equals(d) || d.endsWith(".staticmethod"));

		List<String> types = new ArrayList<>();
		int requiredCount = 0;
		for (int i = 0; i < rawParams.size(); i++) {
			String raw = rawParams.get(i).trim();
			if (raw.isEmpty() || "/".equals(raw) || "*".equals(raw)) {
				continue;
			}

			String paramName = extractPythonParamName(raw);
			if (i == 0 && insideClass && !isStaticMethod
					&& ("self".equals(paramName) || "cls".equals(paramName))) {
				continue;
			}

			if (!raw.startsWith("*") && findTopLevelChar(raw, '=') < 0) {
				requiredCount++;
			}
			types.add(normalizePythonParamType(raw));
		}
		return new ParsedPythonParams(List.copyOf(types), requiredCount);
	}

	private static String extractPythonParamName(String raw) {
		String s = raw.trim();
		while (s.startsWith("*")) {
			s = s.substring(1).trim();
		}
		int colon = findTopLevelChar(s, ':');
		if (colon >= 0) {
			s = s.substring(0, colon).trim();
		}
		int eq = findTopLevelChar(s, '=');
		if (eq >= 0) {
			s = s.substring(0, eq).trim();
		}
		return s;
	}

	private static String normalizePythonParamType(String raw) {
		String s = raw.trim();
		String prefix = "";
		if (s.startsWith("**")) {
			prefix = "**";
			s = s.substring(2).trim();
		} else if (s.startsWith("*")) {
			prefix = "*";
			s = s.substring(1).trim();
		}

		int eq = findTopLevelChar(s, '=');
		if (eq >= 0) {
			s = s.substring(0, eq).trim();
		}
		int colon = findTopLevelChar(s, ':');
		if (colon >= 0) {
			String typePart = s.substring(colon + 1).replaceAll("\\s+", " ").trim();
			if (!typePart.isEmpty()) {
				return prefix + typePart;
			}
		}
		return prefix + "any";
	}

	private static List<CallSite> extractCallSites(
			String s,
			ScannedSource scanned,
			Set<Integer> excludedParens
	) {
		List<CallSite> calls = new ArrayList<>();
		int len = s.length();
		for (int i = 0; i < len; i++) {
			if (s.charAt(i) != '(' || excludedParens.contains(i)) {
				continue;
			}
			String callee = extractPrecedingIdentifier(s, i);
			if (callee == null || PYTHON_KEYWORDS.contains(callee)) {
				continue;
			}
			int closeParen = scanned.findMatchingParen(i);
			if (closeParen > i) {
				int argCount = scanned.countArguments(i);
				if (argCount >= 0) {
					String receiver = extractReceiver(s, i, callee);
					calls.add(new CallSite(callee, receiver, argCount, scanned.lineAt(i)));
				}
			}
		}
		return calls;
	}

	private static String currentClassQualifiedName(Deque<ScopeFrame> stack) {
		for (ScopeFrame frame : stack) {
			if (frame.kind == SymbolKind.CLASS) {
				return frame.qualifiedName;
			}
		}
		return null;
	}

	private static int[] computeLineStarts(String[] lines) {
		int[] starts = new int[lines.length];
		int offset = 0;
		for (int i = 0; i < lines.length; i++) {
			starts[i] = offset;
			offset += lines[i].length() + 1;
		}
		return starts;
	}

	private static int leadingIndent(String line) {
		int indent = 0;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == ' ') {
				indent++;
			} else if (c == '\t') {
				indent += 4;
			} else {
				break;
			}
		}
		return indent;
	}

	private static int updateDelimiterBalance(String line, int current) {
		int balance = current;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '(' || c == '[' || c == '{') {
				balance++;
			} else if (c == ')' || c == ']' || c == '}') {
				if (balance > 0) {
					balance--;
				}
			}
		}
		return balance;
	}

	private static int findTopLevelChar(String text, char target) {
		int p = 0, b = 0, k = 0;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			switch (c) {
				case '(' -> p++;
				case ')' -> { if (p > 0) p--; }
				case '{' -> b++;
				case '}' -> { if (b > 0) b--; }
				case '[' -> k++;
				case ']' -> { if (k > 0) k--; }
				default -> {
					if (c == target && p == 0 && b == 0 && k == 0) {
						return i;
					}
				}
			}
		}
		return -1;
	}

	private static String extractPrecedingIdentifier(String s, int openParenIndex) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(s.charAt(start))) return null;
		return s.substring(start, end);
	}

	private static String extractReceiver(String s, int openParenIndex, String callee) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		int calleeStart = i - callee.length() + 1;
		int dotIdx = calleeStart - 1;
		while (dotIdx >= 0 && Character.isWhitespace(s.charAt(dotIdx))) dotIdx--;
		if (dotIdx < 0 || s.charAt(dotIdx) != '.') return null;
		int recEnd = dotIdx;
		int j = dotIdx - 1;
		while (j >= 0 && Character.isWhitespace(s.charAt(j))) j--;
		if (j < 0) return null;
		while (j >= 0 && (Character.isJavaIdentifierPart(s.charAt(j)) || s.charAt(j) == '.')) j--;
		String receiver = s.substring(j + 1, recEnd).trim();
		return receiver.isEmpty() ? null : receiver;
	}

}

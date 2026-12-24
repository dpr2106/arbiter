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
 * Zero-dependency C++ symbol and call-site extractor backed by {@link SourceScanner}.
 */
public class CppSymbolExtractor implements LanguageSymbolExtractor {

	private static final Set<String> EXCLUDED_KEYWORDS = Set.of(
			"if", "else", "for", "while", "do", "switch", "case", "default",
			"catch", "try", "return", "sizeof", "decltype", "alignof",
			"static_cast", "dynamic_cast", "reinterpret_cast", "const_cast",
			"noexcept", "new", "delete", "throw", "typeid",
			"co_await", "co_yield", "co_return"
	);

	private static final Set<String> MODIFIER_KEYWORDS = Set.of(
			"inline", "virtual", "static", "explicit", "constexpr", "consteval",
			"constinit", "friend", "extern", "mutable", "public", "private", "protected"
	);

	private static final Pattern NAMESPACE_PATTERN =
			Pattern.compile("\\bnamespace\\s+([A-Za-z_][A-Za-z0-9_:]*)\\b");

	private static final Pattern TYPE_PATTERN =
			Pattern.compile("\\b(class|struct)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");

	private record ScopeFrame(String name, String qualifiedName, boolean isNamespace, int bodyBraceDepth) {
	}

	@Override
	public boolean supports(String filePath) {
		return Language.fromFilePath(filePath)
				.map(lang -> lang == Language.CPP)
				.orElse(false);
	}

	@Override
	public Language language() {
		return Language.CPP;
	}

	@Override
	public FileSymbolSnapshot extract(String filePath, String content) {
		ScannedSource scanned = SourceScanner.scan(content, Language.CPP);
		String s = maskPreprocessorDirectives(scanned.sanitized());
		int len = s.length();

		List<SymbolDefinition> symbols = new ArrayList<>();
		List<CallSite> callSites = new ArrayList<>();
		Set<Integer> declarationParens = new HashSet<>();
		Deque<ScopeFrame> scopeStack = new ArrayDeque<>();

		int braceDepth = 0;
		int statementStart = 0;
		int i = 0;

		while (i < len) {
			char c = s.charAt(i);

			if (c == '{') {
				String header = s.substring(statementStart, i);

				Matcher nsMatcher = NAMESPACE_PATTERN.matcher(header);
				if (!header.contains("=") && !header.contains(";") && nsMatcher.find()) {
					String nsName = nsMatcher.group(1);
					String qualified = currentScopePrefix(scopeStack) == null
							? nsName
							: currentScopePrefix(scopeStack) + "::" + nsName;
					scopeStack.push(new ScopeFrame(nsName, qualified, true, braceDepth + 1));
					braceDepth++;
					i++;
					statementStart = i;
					continue;
				}

				Matcher typeMatcher = TYPE_PATTERN.matcher(header);
				if (!header.contains("=") && !header.contains(";") && typeMatcher.find()) {
					String typeName = typeMatcher.group(2);
					String enclosing = currentScopePrefix(scopeStack);
					String qualified = enclosing == null ? typeName : enclosing + "::" + typeName;
					int closeBrace = scanned.findMatchingBrace(i);
					int endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
					int startOffset = firstNonWhitespace(s, statementStart, i);
					symbols.add(new SymbolDefinition(
							qualified,
							typeName,
							enclosing,
							SymbolKind.CLASS,
							typeName,
							List.of(),
							0,
							scanned.lineAt(startOffset),
							endLine
					));
					scopeStack.push(new ScopeFrame(typeName, qualified, false, braceDepth + 1));
					braceDepth++;
					i++;
					statementStart = i;
					continue;
				}

				boolean atDeclarableDepth = scopeStack.isEmpty() || braceDepth == scopeStack.peek().bodyBraceDepth();
				if (atDeclarableDepth) {
					SymbolDefinition callable = tryParseCallable(
							s, scanned, statementStart, i, scopeStack, true, declarationParens
					);
					if (callable != null) {
						symbols.add(callable);
						int closeBrace = scanned.findMatchingBrace(i);
						int bodyEnd = closeBrace >= 0 ? closeBrace : len;
						extractCallSites(s, scanned, i + 1, bodyEnd, callSites, declarationParens);
						if (closeBrace >= 0) {
							i = closeBrace + 1;
							statementStart = i;
							continue;
						}
					}
				}

				braceDepth++;
				i++;
				statementStart = i;
				continue;
			}

			if (c == '}') {
				if (!scopeStack.isEmpty() && braceDepth == scopeStack.peek().bodyBraceDepth()) {
					scopeStack.pop();
				}
				if (braceDepth > 0) {
					braceDepth--;
				}
				i++;
				statementStart = i;
				continue;
			}

			if (c == ':' && !scopeStack.isEmpty() && !scopeStack.peek().isNamespace()
					&& braceDepth == scopeStack.peek().bodyBraceDepth()) {
				boolean isScopeOp = (i + 1 < len && s.charAt(i + 1) == ':')
						|| (i > 0 && s.charAt(i - 1) == ':');
				if (!isScopeOp) {
					String label = s.substring(statementStart, i).trim();
					if ("public".equals(label) || "private".equals(label) || "protected".equals(label)) {
						i++;
						statementStart = i;
						continue;
					}
				}
			}

			if (c == ';') {
				boolean atClassLevel = !scopeStack.isEmpty()
						&& !scopeStack.peek().isNamespace()
						&& braceDepth == scopeStack.peek().bodyBraceDepth();
				boolean atNamespaceOrFileLevel = scopeStack.isEmpty()
						|| (scopeStack.peek().isNamespace() && braceDepth == scopeStack.peek().bodyBraceDepth());

				if (atClassLevel || atNamespaceOrFileLevel) {
					SymbolDefinition decl = tryParseCallable(
							s, scanned, statementStart, i, scopeStack, false, declarationParens
					);
					if (decl != null && atClassLevel) {
						symbols.add(decl);
					} else if (decl == null) {
						extractCallSites(s, scanned, statementStart, i, callSites, declarationParens);
					}
				}
				i++;
				statementStart = i;
				continue;
			}

			i++;
		}

		return new FileSymbolSnapshot(filePath, Language.CPP, symbols, callSites);
	}

	private static SymbolDefinition tryParseCallable(
			String s,
			ScannedSource scanned,
			int statementStart,
			int terminatorIndex,
			Deque<ScopeFrame> scopeStack,
			boolean hasBody,
			Set<Integer> declarationParens
	) {
		String segment = s.substring(statementStart, terminatorIndex);
		int openParenRel = segment.indexOf('(');
		if (openParenRel < 0) {
			return null;
		}
		String beforeParen = segment.substring(0, openParenRel);
		// Skip variable initializations or member accesses, but allow 'operator=' or out-of-line '::'.
		if (beforeParen.contains("=") || beforeParen.contains(".") || beforeParen.contains("->")) {
			return null;
		}

		int openParenAbs = statementStart + openParenRel;
		int closeParenAbs = scanned.findMatchingParen(openParenAbs);
		if (closeParenAbs < 0 || closeParenAbs >= terminatorIndex) {
			return null;
		}

		String afterParen = s.substring(closeParenAbs + 1, terminatorIndex).trim();
		if (!isValidCppPostParenQualifiers(afterParen)) {
			return null;
		}

		String rawCallableName = extractQualifiedIdentifier(beforeParen);
		if (rawCallableName == null || EXCLUDED_KEYWORDS.contains(rawCallableName)) {
			return null;
		}

		String simpleName;
		String explicitQualifier = null;
		int doubleColon = rawCallableName.lastIndexOf("::");
		if (doubleColon >= 0) {
			explicitQualifier = rawCallableName.substring(0, doubleColon);
			simpleName = rawCallableName.substring(doubleColon + 2);
		} else {
			simpleName = rawCallableName;
		}
		if (EXCLUDED_KEYWORDS.contains(simpleName)) {
			return null;
		}

		String prefixBeforeName = beforeParen.substring(0, beforeParen.lastIndexOf(rawCallableName)).trim();
		boolean insideClass = !scopeStack.isEmpty() && !scopeStack.peek().isNamespace();
		String currentPrefix = currentScopePrefix(scopeStack);

		boolean isConstructorOrDestructor = insideClass
				&& (simpleName.equals(scopeStack.peek().name()) || simpleName.equals("~" + scopeStack.peek().name()))
				&& isOnlyModifiers(prefixBeforeName);
		boolean isOutOfLineCtorOrDtor = explicitQualifier != null
				&& (simpleName.equals(lastSegment(explicitQualifier))
						|| simpleName.equals("~" + lastSegment(explicitQualifier)))
				&& isOnlyModifiers(prefixBeforeName);

		if (!isConstructorOrDestructor && !isOutOfLineCtorOrDtor) {
			if (prefixBeforeName.isEmpty() || isOnlyModifiers(prefixBeforeName)) {
				return null;
			}
		}

		declarationParens.add(openParenAbs);
		String insideParens = s.substring(openParenAbs + 1, closeParenAbs);
		List<String> paramTypes = parseCppParams(insideParens);
		int minRequired = computeMinRequiredCppParams(insideParens);
		String signature = simpleName + "(" + String.join(", ", paramTypes) + ")";

		String enclosingType;
		if (explicitQualifier != null) {
			enclosingType = currentPrefix != null ? currentPrefix + "::" + explicitQualifier : explicitQualifier;
		} else {
			enclosingType = currentPrefix;
		}

		String qualifiedName = enclosingType == null ? simpleName : enclosingType + "::" + simpleName;
		SymbolKind kind = (insideClass || explicitQualifier != null) ? SymbolKind.METHOD : SymbolKind.FUNCTION;

		int startOffset = firstNonWhitespace(s, statementStart, openParenAbs);
		int endLine;
		if (hasBody) {
			int closeBrace = scanned.findMatchingBrace(terminatorIndex);
			endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
		} else {
			endLine = scanned.lineAt(terminatorIndex);
		}

		return new SymbolDefinition(
				qualifiedName,
				simpleName,
				enclosingType,
				kind,
				signature,
				paramTypes,
				paramTypes.size(),
				scanned.lineAt(startOffset),
				endLine,
				minRequired
		);
	}

	private static void extractCallSites(
			String s,
			ScannedSource scanned,
			int start,
			int end,
			List<CallSite> out,
			Set<Integer> declarationParens
	) {
		int i = Math.max(0, start);
		int limit = Math.min(end, s.length());

		while (i < limit) {
			if (s.charAt(i) == '(' && !declarationParens.contains(i)) {
				String callee = extractPrecedingSimpleIdentifier(s, i);
				if (callee != null && !EXCLUDED_KEYWORDS.contains(callee) && !isPrecededByNew(s, i, callee)) {
					int closeParen = scanned.findMatchingParen(i);
					if (closeParen > i && closeParen <= limit) {
						int argCount = scanned.countArguments(i);
						if (argCount >= 0) {
							String receiver = extractCppReceiver(s, i, callee);
							out.add(new CallSite(callee, receiver, argCount, scanned.lineAt(i)));
						}
					}
				}
			}
			i++;
		}
	}

	private static List<String> parseCppParams(String insideParens) {
		String trimmed = insideParens.trim();
		if (trimmed.isEmpty() || "void".equals(trimmed)) {
			return List.of();
		}
		List<String> rawParams = SourceScanner.splitTopLevelParameters(trimmed);
		List<String> types = new ArrayList<>(rawParams.size());
		for (int i = 0; i < rawParams.size(); i++) {
			String raw = rawParams.get(i).trim();
			// C++23 explicit object parameter ("deducing this"): e.g. `this Self&& self`
			if (i == 0 && (raw.startsWith("this ") || raw.startsWith("this\t") || raw.startsWith("this\n"))) {
				continue;
			}
			types.add(normalizeCppParamType(raw));
		}
		return List.copyOf(types);
	}

	private static int computeMinRequiredCppParams(String insideParens) {
		String trimmed = insideParens.trim();
		if (trimmed.isEmpty() || "void".equals(trimmed)) {
			return 0;
		}
		List<String> rawParams = SourceScanner.splitTopLevelParameters(trimmed);
		int requiredCount = 0;
		for (int i = 0; i < rawParams.size(); i++) {
			String raw = rawParams.get(i).trim();
			if (i == 0 && (raw.startsWith("this ") || raw.startsWith("this\t") || raw.startsWith("this\n"))) {
				continue;
			}
			if (findTopLevelChar(raw, '=') < 0) {
				requiredCount++;
			}
		}
		return requiredCount;
	}

	private static String normalizeCppParamType(String rawParam) {
		String cleaned = rawParam.trim();
		int eq = findTopLevelChar(cleaned, '=');
		if (eq >= 0) {
			cleaned = cleaned.substring(0, eq).trim();
		}
		if (cleaned.isEmpty()) {
			return "auto";
		}

		// Strip trailing parameter name identifier unless the token is a pure type keyword/template/pointer/ref.
		int idx = cleaned.length() - 1;
		while (idx >= 0 && Character.isWhitespace(cleaned.charAt(idx))) idx--;
		int end = idx + 1;
		while (idx >= 0 && Character.isJavaIdentifierPart(cleaned.charAt(idx))) idx--;
		int wordStart = idx + 1;
		if (wordStart < end && wordStart > 0) {
			String lastWord = cleaned.substring(wordStart, end);
			String beforeWord = cleaned.substring(0, wordStart).trim();
			if (!beforeWord.isEmpty()
					&& !beforeWord.endsWith("::")
					&& !Set.of("int", "long", "short", "char", "double", "float", "bool", "void",
							"signed", "unsigned", "const", "volatile").contains(lastWord)) {
				cleaned = beforeWord;
			}
		}

		String collapsed = cleaned.replaceAll("\\s+", " ").trim();
		collapsed = collapsed.replaceAll("\\s*<\\s*", "<");
		collapsed = collapsed.replaceAll("\\s*>\\s*", ">");
		collapsed = collapsed.replaceAll("\\s*,\\s*", ", ");
		collapsed = collapsed.replaceAll("\\s*&", "&");
		collapsed = collapsed.replaceAll("\\s*\\*", "*");
		return collapsed;
	}

	private static boolean isValidCppPostParenQualifiers(String afterParen) {
		if (afterParen.isEmpty() || afterParen.startsWith(":") || afterParen.startsWith("->")) {
			return true;
		}
		String beforeArrow = afterParen;
		int arrowIdx = afterParen.indexOf("->");
		if (arrowIdx >= 0) {
			String returnType = afterParen.substring(arrowIdx + 2).trim();
			if (returnType.isEmpty()) {
				return false;
			}
			beforeArrow = afterParen.substring(0, arrowIdx).trim();
			if (beforeArrow.isEmpty()) {
				return true;
			}
		}
		String stripped = beforeArrow.replaceAll("\\bnoexcept\\s*\\([^)]*\\)", "");
		for (String token : stripped.trim().split("\\s+")) {
			if (token.isEmpty()) continue;
			if (!Set.of("const", "volatile", "override", "final", "noexcept", "&&", "&").contains(token)) {
				return false;
			}
		}
		return true;
	}

	private static String maskPreprocessorDirectives(String sanitized) {
		String[] lines = sanitized.split("\n", -1);
		StringBuilder out = new StringBuilder(sanitized.length());
		boolean inMacroContinuation = false;
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String trimmed = line.trim();
			if (inMacroContinuation || trimmed.startsWith("#")) {
				out.append(" ".repeat(line.length()));
				inMacroContinuation = trimmed.endsWith("\\");
			} else {
				out.append(line);
			}
			if (i + 1 < lines.length) {
				out.append('\n');
			}
		}
		return out.toString();
	}

	private static String currentScopePrefix(Deque<ScopeFrame> stack) {
		if (stack.isEmpty()) {
			return null;
		}
		return stack.peek().qualifiedName();
	}

	private static String extractQualifiedIdentifier(String text) {
		int i = text.length() - 1;
		while (i >= 0 && Character.isWhitespace(text.charAt(i))) i--;
		int end = i + 1;
		while (i >= 0 && (Character.isJavaIdentifierPart(text.charAt(i)) || text.charAt(i) == ':' || text.charAt(i) == '~')) {
			i--;
		}
		int start = i + 1;
		if (start >= end) return null;
		String candidate = text.substring(start, end);
		if (candidate.startsWith("::") || candidate.endsWith("::")) return null;
		return candidate;
	}

	private static String extractPrecedingSimpleIdentifier(String s, int openParenIndex) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		// Skip optional template argument list on call site: fn<int>(...)
		if (i >= 0 && s.charAt(i) == '>') {
			int depth = 0;
			while (i >= 0) {
				if (s.charAt(i) == '>') depth++;
				else if (s.charAt(i) == '<') {
					depth--;
					if (depth == 0) {
						i--;
						break;
					}
				}
				i--;
			}
			while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		}
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(s.charAt(start))) return null;
		return s.substring(start, end);
	}

	private static boolean isPrecededByNew(String s, int openParenIndex, String callee) {
		int calleeStart = s.lastIndexOf(callee, openParenIndex);
		if (calleeStart < 0) return false;
		int i = calleeStart - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
		return "new".equals(s.substring(i + 1, end));
	}

	private static String extractCppReceiver(String s, int openParenIndex, String callee) {
		int calleeEnd = s.lastIndexOf(callee, openParenIndex);
		if (calleeEnd < 0) return null;
		int i = calleeEnd - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;

		int recEnd = -1;
		if (i >= 1 && s.charAt(i) == '>' && s.charAt(i - 1) == '-') {
			recEnd = i - 1;
			i -= 2;
		} else if (i >= 1 && s.charAt(i) == ':' && s.charAt(i - 1) == ':') {
			recEnd = i - 1;
			i -= 2;
		} else if (i >= 0 && s.charAt(i) == '.') {
			recEnd = i;
			i -= 1;
		} else {
			return null;
		}

		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		if (i < 0) return null;
		while (i >= 0 && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == ':' || s.charAt(i) == '.')) {
			i--;
		}
		String receiver = s.substring(i + 1, recEnd).trim();
		return receiver.isEmpty() ? null : receiver;
	}

	private static int findTopLevelChar(String text, char target) {
		int p = 0, b = 0, k = 0, a = 0;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			switch (c) {
				case '(' -> p++;
				case ')' -> { if (p > 0) p--; }
				case '{' -> b++;
				case '}' -> { if (b > 0) b--; }
				case '[' -> k++;
				case ']' -> { if (k > 0) k--; }
				case '<' -> a++;
				case '>' -> { if (a > 0) a--; }
				default -> {
					if (c == target && p == 0 && b == 0 && k == 0 && a == 0) return i;
				}
			}
		}
		return -1;
	}

	private static boolean isOnlyModifiers(String text) {
		if (text.isBlank()) return true;
		for (String token : text.trim().split("\\s+")) {
			if (!MODIFIER_KEYWORDS.contains(token)) return false;
		}
		return true;
	}

	private static String lastSegment(String qualified) {
		int idx = qualified.lastIndexOf("::");
		return idx >= 0 ? qualified.substring(idx + 2) : qualified;
	}

	private static int firstNonWhitespace(String s, int start, int end) {
		int i = Math.max(0, start);
		int limit = Math.min(end, s.length());
		while (i < limit && Character.isWhitespace(s.charAt(i))) i++;
		return i;
	}

}

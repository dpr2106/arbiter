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
 * Zero-dependency TypeScript and JavaScript symbol and call-site extractor backed by {@link SourceScanner}.
 */
public class TypeScriptSymbolExtractor implements LanguageSymbolExtractor {

	private static final Set<String> EXCLUDED_KEYWORDS = Set.of(
			"if", "else", "for", "while", "do", "switch", "case", "default",
			"catch", "finally", "try", "return", "typeof", "import", "export",
			"await", "new", "super", "yield", "delete", "throw", "void",
			"function", "class", "interface", "with"
	);

	private static final Set<String> METHOD_MODIFIERS = Set.of(
			"public", "private", "protected", "static", "readonly", "async",
			"abstract", "override", "get", "set"
	);

	private static final Pattern TYPE_DECL_PATTERN =
			Pattern.compile("\\b(class|interface)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b");

	private static final Pattern FUNCTION_DECL_PATTERN =
			Pattern.compile("(?:^|\\s)(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?function\\s*\\*?\\s*([A-Za-z_$][A-Za-z0-9_$]*)\\s*(?:<[^>]*>)?\\s*\\(");

	private static final Pattern ARROW_ASSIGN_PATTERN =
			Pattern.compile("\\b(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*:[^=]+)?\\s*=\\s*(?:async\\s+)?(?:<[^>]*>\\s*)?(?:\\(|([A-Za-z_$][A-Za-z0-9_$]*)\\s*=>)");

	private record TypeFrame(String name, String qualifiedName, SymbolKind kind, int bodyBraceDepth) {
	}

	@Override
	public boolean supports(String filePath) {
		return Language.fromFilePath(filePath)
				.map(lang -> lang == Language.TYPESCRIPT || lang == Language.JAVASCRIPT)
				.orElse(false);
	}

	@Override
	public Language language() {
		return Language.TYPESCRIPT;
	}

	@Override
	public FileSymbolSnapshot extract(String filePath, String content) {
		Language lang = Language.fromFilePath(filePath).orElse(Language.TYPESCRIPT);
		ScannedSource scanned = SourceScanner.scan(content, lang);
		String s = scanned.sanitized();
		int len = s.length();

		List<SymbolDefinition> symbols = new ArrayList<>();
		List<CallSite> callSites = new ArrayList<>();
		Set<Integer> declarationParenOffsets = new HashSet<>();
		Deque<TypeFrame> typeStack = new ArrayDeque<>();

		int braceDepth = 0;
		int parenDepth = 0;
		int bracketDepth = 0;
		int statementStart = 0;
		int i = 0;

		while (i < len) {
			char c = s.charAt(i);

			if (c == '(') {
				parenDepth++;
				i++;
				continue;
			}
			if (c == ')') {
				if (parenDepth > 0) parenDepth--;
				i++;
				continue;
			}
			if (c == '[') {
				bracketDepth++;
				i++;
				continue;
			}
			if (c == ']') {
				if (bracketDepth > 0) bracketDepth--;
				i++;
				continue;
			}

			if (parenDepth > 0 || bracketDepth > 0) {
				i++;
				continue;
			}

			if (c == '@') {
				i = skipDecorator(s, i);
				if (statementStart < i && s.substring(statementStart, i).isBlank()) {
					statementStart = i;
				}
				continue;
			}

			if (c == '{') {
				String header = s.substring(statementStart, i);
				TypeFrame matchedType = tryParseType(header, scanned, statementStart, braceDepth + 1);
				if (matchedType != null) {
					int closeBrace = scanned.findMatchingBrace(i);
					int endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
					String enclosing = typeStack.isEmpty() ? null : typeStack.peek().qualifiedName();
					String qualified = enclosing == null ? matchedType.name() : enclosing + "." + matchedType.name();
					int startOffset = firstNonWhitespace(s, statementStart, i);
					symbols.add(new SymbolDefinition(
							qualified,
							matchedType.name(),
							enclosing,
							matchedType.kind(),
							matchedType.name(),
							List.of(),
							0,
							scanned.lineAt(startOffset),
							endLine
					));
					typeStack.push(new TypeFrame(matchedType.name(), qualified, matchedType.kind(), braceDepth + 1));
					braceDepth++;
					i++;
					statementStart = i;
					continue;
				}

				String enclosing = typeStack.isEmpty() ? null : typeStack.peek().qualifiedName();
				boolean atClassMemberLevel = !typeStack.isEmpty()
						&& typeStack.peek().kind() == SymbolKind.CLASS
						&& braceDepth == typeStack.peek().bodyBraceDepth();

				SymbolDefinition callable = tryParseArrowFunction(s, scanned, statementStart, i, enclosing, true, declarationParenOffsets);
				if (callable == null) {
					callable = tryParseNamedFunction(s, scanned, statementStart, i, enclosing, declarationParenOffsets);
				}
				if (callable == null && atClassMemberLevel) {
					callable = tryParseClassMethod(s, scanned, statementStart, i, enclosing, declarationParenOffsets);
				}

				if (callable != null) {
					symbols.add(callable);
					int closeBrace = scanned.findMatchingBrace(i);
					int bodyEnd = closeBrace >= 0 ? closeBrace : len;
					extractCallSites(s, scanned, i + 1, bodyEnd, callSites, declarationParenOffsets);
					if (closeBrace >= 0) {
						i = closeBrace + 1;
						statementStart = i;
						continue;
					}
				}

				braceDepth++;
				i++;
				statementStart = i;
				continue;
			}

			if (c == '}') {
				if (!typeStack.isEmpty() && braceDepth == typeStack.peek().bodyBraceDepth()) {
					typeStack.pop();
				}
				if (braceDepth > 0) {
					braceDepth--;
				}
				i++;
				statementStart = i;
				continue;
			}

			if (c == ';') {
				String enclosing = typeStack.isEmpty() ? null : typeStack.peek().qualifiedName();
				SymbolDefinition exprArrow = tryParseArrowFunction(s, scanned, statementStart, i, enclosing, false, declarationParenOffsets);
				if (exprArrow != null) {
					symbols.add(exprArrow);
					int arrowPos = s.indexOf("=>", statementStart);
					if (arrowPos >= 0 && arrowPos < i) {
						extractCallSites(s, scanned, arrowPos + 2, i, callSites, declarationParenOffsets);
					}
				} else if (typeStack.isEmpty() || braceDepth == typeStack.peek().bodyBraceDepth()) {
					extractCallSites(s, scanned, statementStart, i, callSites, declarationParenOffsets);
				}
				i++;
				statementStart = i;
				continue;
			}

			i++;
		}

		// Capture trailing top-level statements without a trailing semicolon.
		if (statementStart < len) {
			String enclosing = typeStack.isEmpty() ? null : typeStack.peek().qualifiedName();
			SymbolDefinition trailingArrow = tryParseArrowFunction(s, scanned, statementStart, len, enclosing, false, declarationParenOffsets);
			if (trailingArrow != null) {
				symbols.add(trailingArrow);
				int arrowPos = s.indexOf("=>", statementStart);
				if (arrowPos >= 0 && arrowPos < len) {
					extractCallSites(s, scanned, arrowPos + 2, len, callSites, declarationParenOffsets);
				}
			} else {
				extractCallSites(s, scanned, statementStart, len, callSites, declarationParenOffsets);
			}
		}

		return new FileSymbolSnapshot(filePath, lang, symbols, callSites);
	}

	private static TypeFrame tryParseType(String header, ScannedSource scanned, int start, int nextDepth) {
		if (header.contains("=") || header.contains(";")) {
			return null;
		}
		Matcher m = TYPE_DECL_PATTERN.matcher(header);
		if (!m.find()) {
			return null;
		}
		String kw = m.group(1);
		String name = m.group(2);
		SymbolKind kind = "interface".equals(kw) ? SymbolKind.INTERFACE : SymbolKind.CLASS;
		return new TypeFrame(name, name, kind, nextDepth);
	}

	private static SymbolDefinition tryParseNamedFunction(
			String s,
			ScannedSource scanned,
			int statementStart,
			int openBraceIndex,
			String enclosing,
			Set<Integer> declarationParens
	) {
		String segment = s.substring(statementStart, openBraceIndex);
		Matcher m = FUNCTION_DECL_PATTERN.matcher(segment);
		if (!m.find()) {
			return null;
		}
		String name = m.group(1);
		int openParenAbs = statementStart + m.end() - 1;
		int closeParenAbs = scanned.findMatchingParen(openParenAbs);
		if (closeParenAbs < 0 || closeParenAbs >= openBraceIndex) {
			return null;
		}
		declarationParens.add(openParenAbs);

		String inside = s.substring(openParenAbs + 1, closeParenAbs);
		List<String> params = parseNormalizedParams(inside);
		int minRequired = computeMinRequiredParams(inside);
		String sig = name + "(" + String.join(", ", params) + ")";
		int startOffset = firstNonWhitespace(s, statementStart, openBraceIndex);
		int closeBrace = scanned.findMatchingBrace(openBraceIndex);
		int endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
		String qualified = enclosing == null ? name : enclosing + "." + name;

		return new SymbolDefinition(
				qualified,
				name,
				enclosing,
				SymbolKind.FUNCTION,
				sig,
				params,
				params.size(),
				scanned.lineAt(startOffset),
				endLine,
				minRequired
		);
	}

	private static SymbolDefinition tryParseClassMethod(
			String s,
			ScannedSource scanned,
			int statementStart,
			int openBraceIndex,
			String enclosing,
			Set<Integer> declarationParens
	) {
		String segment = s.substring(statementStart, openBraceIndex);
		int openParenRel = segment.indexOf('(');
		if (openParenRel < 0) {
			return null;
		}
		String beforeParen = segment.substring(0, openParenRel);
		if (beforeParen.contains("=") || beforeParen.contains("=>") || beforeParen.contains(".")) {
			return null;
		}

		// Strip optional generic type parameter list on method name: foo<T>(...)
		String beforeGeneric = stripTrailingGenerics(beforeParen);
		String name = extractLastIdentifier(beforeGeneric);
		if (name == null || EXCLUDED_KEYWORDS.contains(name)) {
			return null;
		}
		String prefix = beforeGeneric.substring(0, beforeGeneric.lastIndexOf(name)).trim();
		if (!isOnlyModifiers(prefix)) {
			return null;
		}

		int openParenAbs = statementStart + openParenRel;
		int closeParenAbs = scanned.findMatchingParen(openParenAbs);
		if (closeParenAbs < 0 || closeParenAbs >= openBraceIndex) {
			return null;
		}
		declarationParens.add(openParenAbs);

		String inside = s.substring(openParenAbs + 1, closeParenAbs);
		List<String> params = parseNormalizedParams(inside);
		int minRequired = computeMinRequiredParams(inside);
		String sig = name + "(" + String.join(", ", params) + ")";
		int startOffset = firstNonWhitespace(s, statementStart, openBraceIndex);
		int closeBrace = scanned.findMatchingBrace(openBraceIndex);
		int endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();

		return new SymbolDefinition(
				enclosing + "." + name,
				name,
				enclosing,
				SymbolKind.METHOD,
				sig,
				params,
				params.size(),
				scanned.lineAt(startOffset),
				endLine,
				minRequired
		);
	}

	private static SymbolDefinition tryParseArrowFunction(
			String s,
			ScannedSource scanned,
			int statementStart,
			int terminatorIndex,
			String enclosing,
			boolean hasBraceBody,
			Set<Integer> declarationParens
	) {
		String segment = s.substring(statementStart, terminatorIndex);
		if (!segment.contains("=>")) {
			return null;
		}
		Matcher m = ARROW_ASSIGN_PATTERN.matcher(segment);
		if (!m.find()) {
			return null;
		}

		String name = m.group(1);
		String singleParam = m.group(2);
		List<String> params;
		int arrowIdx = segment.indexOf("=>", m.start());
		if (arrowIdx < 0) {
			return null;
		}

		int minRequired;
		if (singleParam != null) {
			params = List.of("any");
			minRequired = 1;
		} else {
			int openParenAbs = statementStart + m.end() - 1;
			if (openParenAbs < 0 || openParenAbs >= terminatorIndex || s.charAt(openParenAbs) != '(') {
				return null;
			}
			int closeParenAbs = scanned.findMatchingParen(openParenAbs);
			if (closeParenAbs < 0 || closeParenAbs >= statementStart + arrowIdx) {
				return null;
			}
			declarationParens.add(openParenAbs);
			String inside = s.substring(openParenAbs + 1, closeParenAbs);
			params = parseNormalizedParams(inside);
			minRequired = computeMinRequiredParams(inside);
		}

		String sig = name + "(" + String.join(", ", params) + ")";
		int startOffset = firstNonWhitespace(s, statementStart, terminatorIndex);
		int endLine;
		if (hasBraceBody) {
			int closeBrace = scanned.findMatchingBrace(terminatorIndex);
			endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
		} else {
			endLine = scanned.lineAt(Math.max(startOffset, terminatorIndex - 1));
		}
		String qualified = enclosing == null ? name : enclosing + "." + name;

		return new SymbolDefinition(
				qualified,
				name,
				enclosing,
				enclosing == null ? SymbolKind.FUNCTION : SymbolKind.METHOD,
				sig,
				params,
				params.size(),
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
			char c = s.charAt(i);
			if (c == '@') {
				i = skipDecorator(s, i);
				continue;
			}
			if (c == '(' && !declarationParens.contains(i)) {
				int calleeNameEnd = skipPrecedingGenericArgsEnd(s, i);
				String callee = extractPrecedingIdentifierBeforeOffset(s, calleeNameEnd);
				if (callee != null && !EXCLUDED_KEYWORDS.contains(callee)
						&& !isPrecededByNewAtOffset(s, calleeNameEnd, callee)) {
					int closeParen = scanned.findMatchingParen(i);
					if (closeParen > i && closeParen <= limit) {
						int argCount = scanned.countArguments(i);
						if (argCount >= 0) {
							String receiver = extractReceiverBeforeOffset(s, calleeNameEnd, callee);
							out.add(new CallSite(callee, receiver, argCount, scanned.lineAt(i)));
						}
					}
				}
			}
			i++;
		}
	}

	private static int computeMinRequiredParams(String insideParens) {
		List<String> rawParams = SourceScanner.splitTopLevelParameters(insideParens);
		int lastRequired = -1;
		for (int i = 0; i < rawParams.size(); i++) {
			if (!isOptionalTsParam(rawParams.get(i))) {
				lastRequired = i;
			}
		}
		return lastRequired + 1;
	}

	private static boolean isOptionalTsParam(String rawParam) {
		String cleaned = rawParam.trim();
		if (cleaned.startsWith("...")) {
			return true;
		}
		if (findTopLevelChar(cleaned, '=') >= 0) {
			return true;
		}
		int colon = findTopLevelChar(cleaned, ':');
		String beforeColon = colon >= 0 ? cleaned.substring(0, colon).trim() : cleaned;
		return beforeColon.endsWith("?");
	}

	private static List<String> parseNormalizedParams(String insideParens) {
		List<String> rawParams = SourceScanner.splitTopLevelParameters(insideParens);
		if (rawParams.isEmpty()) {
			return List.of();
		}
		List<String> normalized = new ArrayList<>(rawParams.size());
		for (String raw : rawParams) {
			normalized.add(normalizeParamType(raw));
		}
		return List.copyOf(normalized);
	}

	private static String normalizeParamType(String rawParam) {
		String cleaned = rawParam.trim();
		if (cleaned.isEmpty()) {
			return "any";
		}
		for (String mod : List.of("public ", "private ", "protected ", "readonly ")) {
			if (cleaned.startsWith(mod)) {
				cleaned = cleaned.substring(mod.length()).trim();
			}
		}

		boolean isRest = cleaned.startsWith("...");
		if (isRest) {
			cleaned = cleaned.substring(3).trim();
		}

		// Strip default value (= ...) at top level.
		int eqIdx = findTopLevelChar(cleaned, '=');
		if (eqIdx >= 0) {
			cleaned = cleaned.substring(0, eqIdx).trim();
		}

		int colonIdx = findTopLevelChar(cleaned, ':');
		if (colonIdx >= 0) {
			String typePart = cleaned.substring(colonIdx + 1).replaceAll("\\s+", " ").trim();
			if (typePart.isEmpty()) {
				return isRest ? "...any" : "any";
			}
			return isRest ? "..." + typePart : typePart;
		}
		return isRest ? "...any" : "any";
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
					if (c == target && p == 0 && b == 0 && k == 0 && a == 0) {
						return i;
					}
				}
			}
		}
		return -1;
	}

	private static String stripTrailingGenerics(String text) {
		String trimmed = text.trim();
		if (!trimmed.endsWith(">")) {
			return trimmed;
		}
		int depth = 0;
		for (int i = trimmed.length() - 1; i >= 0; i--) {
			char c = trimmed.charAt(i);
			if (c == '>') {
				depth++;
			} else if (c == '<') {
				depth--;
				if (depth == 0) {
					return trimmed.substring(0, i).trim();
				}
			}
		}
		return trimmed;
	}

	private static boolean isOnlyModifiers(String text) {
		if (text.isBlank()) {
			return true;
		}
		for (String token : text.trim().split("\\s+")) {
			if (!METHOD_MODIFIERS.contains(token)) {
				return false;
			}
		}
		return true;
	}

	private static int skipDecorator(String s, int atIndex) {
		int i = atIndex + 1;
		while (i < s.length() && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '.')) {
			i++;
		}
		int j = i;
		while (j < s.length() && Character.isWhitespace(s.charAt(j))) {
			j++;
		}
		if (j < s.length() && s.charAt(j) == '(') {
			int depth = 0;
			while (j < s.length()) {
				char ch = s.charAt(j);
				if (ch == '(') depth++;
				else if (ch == ')') {
					depth--;
					if (depth == 0) return j + 1;
				}
				j++;
			}
			return s.length();
		}
		return i;
	}

	private static String extractLastIdentifier(String text) {
		int i = text.length() - 1;
		while (i >= 0 && Character.isWhitespace(text.charAt(i))) i--;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(text.charAt(i))) i--;
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(text.charAt(start))) return null;
		return text.substring(start, end);
	}

	private static int skipPrecedingGenericArgsEnd(String s, int openParenIndex) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		if (i >= 0 && s.charAt(i) == '>') {
			int depth = 0;
			for (int k = i; k >= 0; k--) {
				char c = s.charAt(k);
				if (c == '>') depth++;
				else if (c == '<') {
					depth--;
					if (depth == 0) {
						return k;
					}
				} else if (c == ';' || c == '{' || c == '}' || c == '\n') {
					return openParenIndex;
				}
			}
		}
		return openParenIndex;
	}

	private static String extractPrecedingIdentifierBeforeOffset(String s, int endExclusive) {
		int i = endExclusive - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(s.charAt(start))) return null;
		return s.substring(start, end);
	}

	private static boolean isPrecededByNewAtOffset(String s, int endExclusive, String callee) {
		int calleeStart = s.lastIndexOf(callee, endExclusive);
		if (calleeStart < 0) return false;
		int i = calleeStart - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		if (i >= 0 && s.charAt(i) == '.') return false;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
		return "new".equals(s.substring(i + 1, end));
	}

	private static String extractReceiverBeforeOffset(String s, int endExclusive, String callee) {
		int i = endExclusive - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
		int calleeStart = i - callee.length() + 1;
		int dotIdx = calleeStart - 1;
		while (dotIdx >= 0 && Character.isWhitespace(s.charAt(dotIdx))) dotIdx--;
		if (dotIdx < 0 || s.charAt(dotIdx) != '.') return null;
		if (dotIdx > 0 && s.charAt(dotIdx - 1) == '?') {
			dotIdx--;
		}
		int recEnd = dotIdx;
		int j = dotIdx - 1;
		while (j >= 0 && Character.isWhitespace(s.charAt(j))) j--;
		if (j < 0) return null;
		while (j >= 0 && (Character.isJavaIdentifierPart(s.charAt(j)) || s.charAt(j) == '.' || s.charAt(j) == '?')) {
			j--;
		}
		String receiver = s.substring(j + 1, recEnd).trim();
		return receiver.isEmpty() ? null : receiver;
	}

	private static int firstNonWhitespace(String s, int start, int end) {
		int i = Math.max(0, start);
		int limit = Math.min(end, s.length());
		while (i < limit && Character.isWhitespace(s.charAt(i))) i++;
		return i;
	}

}

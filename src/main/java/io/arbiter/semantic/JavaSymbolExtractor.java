package io.arbiter.semantic;

import io.arbiter.semantic.SourceScanner.ScannedSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency Java symbol and call-site extractor backed by {@link SourceScanner}.
 */
public class JavaSymbolExtractor implements LanguageSymbolExtractor {

	private static final Set<String> CONTROL_KEYWORDS = Set.of(
			"if", "else", "for", "while", "do", "switch", "case", "default",
			"catch", "finally", "try", "synchronized", "return", "throw",
			"assert", "new", "yield"
	);

	private static final Set<String> MODIFIER_KEYWORDS = Set.of(
			"public", "protected", "private", "static", "final", "abstract",
			"synchronized", "native", "strictfp", "default", "transient", "volatile",
			"sealed", "non-sealed"
	);

	private static final Pattern TYPE_DECL_PATTERN =
			Pattern.compile("\\b(class|interface|record|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b");

	private record TypeFrame(String name, String qualifiedName, SymbolKind kind, int startLine, int bodyBraceDepth,
	                         List<SymbolDefinition> collected) {
	}

	@Override
	public boolean supports(String filePath) {
		return Language.fromFilePath(filePath)
				.map(lang -> lang == Language.JAVA)
				.orElse(false);
	}

	@Override
	public Language language() {
		return Language.JAVA;
	}

	@Override
	public FileSymbolSnapshot extract(String filePath, String content) {
		ScannedSource scanned = SourceScanner.scan(content, Language.JAVA);
		String s = scanned.sanitized();
		int len = s.length();

		List<SymbolDefinition> symbols = new ArrayList<>();
		List<CallSite> callSites = new ArrayList<>();
		Deque<TypeFrame> typeStack = new ArrayDeque<>();

		int braceDepth = 0;
		int statementStart = 0;
		int memberStartOffset = -1;
		int i = 0;

		while (i < len) {
			char c = s.charAt(i);

			if (c == '@') {
				boolean leadingAnnotation = statementStart <= i && s.substring(statementStart, i).isBlank();
				if (leadingAnnotation && memberStartOffset < 0) {
					memberStartOffset = firstNonWhitespaceOffset(s, statementStart, i + 1);
				}
				i = skipAnnotation(s, i);
				if (leadingAnnotation || (statementStart < i && s.substring(statementStart, i).isBlank())) {
					statementStart = i;
				}
				continue;
			}

			if (c == '{') {
				String header = s.substring(statementStart, i);
				int effectiveHeaderStart = memberStartOffset >= 0 ? memberStartOffset : statementStart;
				TypeFrame matchedType = tryParseTypeDeclaration(header, scanned, statementStart, effectiveHeaderStart, braceDepth + 1);
				if (matchedType != null) {
					int closeBrace = scanned.findMatchingBrace(i);
					int endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
					String enclosing = typeStack.isEmpty() ? null : typeStack.peek().qualifiedName();
					String qualified = enclosing == null ? matchedType.name() : enclosing + "." + matchedType.name();
					SymbolDefinition typeSymbol = new SymbolDefinition(
							qualified,
							matchedType.name(),
							enclosing,
							matchedType.kind(),
							matchedType.name(),
							List.of(),
							0,
							matchedType.startLine(),
							endLine
					);
					symbols.add(typeSymbol);
					typeStack.push(new TypeFrame(
							matchedType.name(),
							qualified,
							matchedType.kind(),
							matchedType.startLine(),
							braceDepth + 1,
							symbols
					));
					braceDepth++;
					i++;
					statementStart = i;
					memberStartOffset = -1;
					continue;
				}

				if (!typeStack.isEmpty() && braceDepth == typeStack.peek().bodyBraceDepth()) {
					SymbolDefinition method = tryParseMethodDeclaration(
							s, scanned, statementStart, effectiveHeaderStart, i, typeStack.peek(), true
					);
					if (method != null) {
						symbols.add(method);
						extractCallSitesInRange(s, scanned, i + 1,
								findBodyEnd(scanned, i), callSites);
						int closeBrace = scanned.findMatchingBrace(i);
						if (closeBrace >= 0) {
							i = closeBrace + 1;
							statementStart = i;
							memberStartOffset = -1;
							continue;
						}
					}
				}

				braceDepth++;
				i++;
				statementStart = i;
				memberStartOffset = -1;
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
				memberStartOffset = -1;
				continue;
			}

			if (c == ';') {
				if (!typeStack.isEmpty() && braceDepth == typeStack.peek().bodyBraceDepth()) {
					int effectiveHeaderStart = memberStartOffset >= 0 ? memberStartOffset : statementStart;
					SymbolDefinition abstractMethod = tryParseMethodDeclaration(
							s, scanned, statementStart, effectiveHeaderStart, i, typeStack.peek(), false
					);
					if (abstractMethod != null) {
						symbols.add(abstractMethod);
					} else {
						// Field initializer or top-level member statement may contain call sites.
						extractCallSitesInRange(s, scanned, statementStart, i, callSites);
					}
				}
				i++;
				statementStart = i;
				memberStartOffset = -1;
				continue;
			}

			i++;
		}

		return new FileSymbolSnapshot(filePath, Language.JAVA, symbols, callSites);
	}

	private static int findBodyEnd(ScannedSource scanned, int openBrace) {
		int closeBrace = scanned.findMatchingBrace(openBrace);
		return closeBrace >= 0 ? closeBrace : scanned.sanitized().length();
	}

	private static TypeFrame tryParseTypeDeclaration(
			String header,
			ScannedSource scanned,
			int statementStart,
			int effectiveHeaderStart,
			int nextBraceDepth
	) {
		if (header.contains("=") || header.contains(";")) {
			return null;
		}
		Matcher m = TYPE_DECL_PATTERN.matcher(header);
		if (!m.find()) {
			return null;
		}
		String keyword = m.group(1);
		String name = m.group(2);
		SymbolKind kind = switch (keyword) {
			case "interface" -> SymbolKind.INTERFACE;
			case "record" -> SymbolKind.RECORD;
			default -> SymbolKind.CLASS;
		};
		int startOffset = firstNonWhitespaceOffset(scanned.sanitized(), effectiveHeaderStart, statementStart + header.length());
		int startLine = scanned.lineAt(startOffset);
		return new TypeFrame(name, name, kind, startLine, nextBraceDepth, List.of());
	}

	private static SymbolDefinition tryParseMethodDeclaration(
			String s,
			ScannedSource scanned,
			int statementStart,
			int effectiveHeaderStart,
			int terminatorIndex,
			TypeFrame enclosingType,
			boolean hasBody
	) {
		String segment = s.substring(statementStart, terminatorIndex);
		int openParenRel = segment.indexOf('(');
		if (openParenRel < 0) {
			return null;
		}

		// Member fields with '=' before '(' (e.g. private Foo x = new Foo();) are not methods.
		String beforeParen = segment.substring(0, openParenRel);
		if (beforeParen.contains("=") || beforeParen.contains("->") || beforeParen.contains(".")) {
			return null;
		}

		int openParenAbs = statementStart + openParenRel;
		int closeParenAbs = scanned.findMatchingParen(openParenAbs);
		if (closeParenAbs < 0 || closeParenAbs >= terminatorIndex) {
			return null;
		}

		String afterParen = s.substring(closeParenAbs + 1, terminatorIndex).trim();
		if (!afterParen.isEmpty() && !afterParen.startsWith("throws ") && !afterParen.startsWith("throws\n")
				&& !afterParen.startsWith("throws\t")) {
			return null;
		}

		String methodName = extractLastIdentifier(beforeParen);
		if (methodName == null || CONTROL_KEYWORDS.contains(methodName)) {
			return null;
		}

		// Validate prefix tokens look like a method or constructor declaration (and not e.g. static initializer).
		String prefixWithoutName = beforeParen.substring(0, beforeParen.lastIndexOf(methodName)).trim();
		boolean isConstructor = methodName.equals(enclosingType.name()) && isOnlyModifiers(prefixWithoutName);
		if (!isConstructor && prefixWithoutName.isEmpty()) {
			return null;
		}
		if (!isConstructor && isOnlyModifiers(prefixWithoutName)) {
			// A method (unlike a constructor) must have a return type before its name.
			return null;
		}

		String insideParens = s.substring(openParenAbs + 1, closeParenAbs);
		List<String> paramTypes = parseNormalizedParamTypes(insideParens);
		String signature = methodName + "(" + String.join(", ", paramTypes) + ")";

		int headerOffset = firstNonWhitespaceOffset(s, effectiveHeaderStart, openParenAbs);
		int startLine = scanned.lineAt(headerOffset);
		int endLine;
		if (hasBody) {
			int closeBrace = scanned.findMatchingBrace(terminatorIndex);
			endLine = closeBrace >= 0 ? scanned.lineAt(closeBrace) : scanned.lineCount();
		} else {
			endLine = scanned.lineAt(terminatorIndex);
		}

		return new SymbolDefinition(
				enclosingType.qualifiedName() + "." + methodName,
				methodName,
				enclosingType.qualifiedName(),
				SymbolKind.METHOD,
				signature,
				paramTypes,
				paramTypes.size(),
				startLine,
				endLine
		);
	}

	private static void extractCallSitesInRange(
			String s,
			ScannedSource scanned,
			int start,
			int end,
			List<CallSite> out
	) {
		int i = Math.max(0, start);
		int limit = Math.min(end, s.length());

		while (i < limit) {
			char c = s.charAt(i);
			if (c == '@') {
				i = skipAnnotation(s, i);
				continue;
			}
			if (c == '(') {
				String callee = extractPrecedingIdentifier(s, i);
				if (callee != null && !CONTROL_KEYWORDS.contains(callee)
						&& !isPrecededByNonCallKeyword(s, i, callee)) {
					int closeParen = scanned.findMatchingParen(i);
					if (closeParen > i && closeParen <= limit) {
						int argCount = scanned.countArguments(i);
						if (argCount >= 0) {
							String receiver = extractReceiverBeforeCallee(s, i, callee);
							out.add(new CallSite(callee, receiver, argCount, scanned.lineAt(i)));
						}
					}
				}
			}
			i++;
		}
	}

	private static int skipAnnotation(String s, int atIndex) {
		int i = atIndex + 1;
		int len = s.length();
		while (i < len && Character.isWhitespace(s.charAt(i))) {
			i++;
		}
		while (i < len && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '.')) {
			i++;
		}
		int j = i;
		while (j < len && Character.isWhitespace(s.charAt(j))) {
			j++;
		}
		if (j < len && s.charAt(j) == '(') {
			int depth = 0;
			while (j < len) {
				char ch = s.charAt(j);
				if (ch == '(') {
					depth++;
				} else if (ch == ')') {
					depth--;
					if (depth == 0) {
						return j + 1;
					}
				}
				j++;
			}
			return len;
		}
		return i;
	}

	private static List<String> parseNormalizedParamTypes(String insideParens) {
		List<String> rawParams = SourceScanner.splitTopLevelParameters(insideParens);
		if (rawParams.isEmpty()) {
			return List.of();
		}
		List<String> types = new ArrayList<>(rawParams.size());
		for (String raw : rawParams) {
			types.add(extractParamType(raw));
		}
		return List.copyOf(types);
	}

	private static String extractParamType(String rawParam) {
		String cleaned = stripAnnotationsAndFinal(rawParam).trim();
		if (cleaned.isEmpty()) {
			return "Object";
		}

		// Strip trailing C-style array brackets attached to param name, e.g., String args[]
		boolean trailingBrackets = false;
		if (cleaned.endsWith("[]")) {
			trailingBrackets = true;
		}

		// Remove trailing parameter name identifier (keeping varargs '...' if present).
		int end = cleaned.length();
		if (!trailingBrackets) {
			int idx = end - 1;
			while (idx >= 0 && Character.isWhitespace(cleaned.charAt(idx))) {
				idx--;
			}
			int nameEnd = idx + 1;
			while (idx >= 0 && Character.isJavaIdentifierPart(cleaned.charAt(idx))) {
				idx--;
			}
			if (idx >= 0 && nameEnd > idx + 1) {
				String candidatePrefix = cleaned.substring(0, idx + 1).trim();
				if (!candidatePrefix.isEmpty()) {
					cleaned = candidatePrefix;
				}
			}
		} else {
			int firstBracket = cleaned.indexOf('[');
			int spaceBefore = cleaned.lastIndexOf(' ', firstBracket);
			if (spaceBefore > 0) {
				String beforeName = cleaned.substring(0, spaceBefore).trim();
				String brackets = cleaned.substring(firstBracket).trim();
				cleaned = beforeName + brackets;
			}
		}

		return normalizeTypeText(cleaned);
	}

	private static String stripAnnotationsAndFinal(String raw) {
		StringBuilder sb = new StringBuilder();
		int len = raw.length();
		int i = 0;
		while (i < len) {
			char c = raw.charAt(i);
			if (c == '@') {
				i = skipAnnotation(raw, i);
				continue;
			}
			sb.append(c);
			i++;
		}
		String result = sb.toString().trim();
		while (result.startsWith("final ") || result.startsWith("final\t") || result.startsWith("final\n")) {
			result = result.substring(5).trim();
		}
		return result;
	}

	private static String normalizeTypeText(String type) {
		String collapsed = type.replaceAll("\\s+", " ").trim();
		collapsed = collapsed.replaceAll("\\s*<\\s*", "<");
		collapsed = collapsed.replaceAll("\\s*>\\s*", ">");
		collapsed = collapsed.replaceAll("\\s*,\\s*", ", ");
		collapsed = collapsed.replaceAll("\\s*\\[\\s*\\]", "[]");
		collapsed = collapsed.replaceAll("\\s*\\.\\.\\.", "...");
		return collapsed;
	}

	private static boolean isOnlyModifiers(String text) {
		if (text.isBlank()) {
			return true;
		}
		for (String token : text.trim().split("\\s+")) {
			if (!MODIFIER_KEYWORDS.contains(token)) {
				return false;
			}
		}
		return true;
	}

	private static String extractLastIdentifier(String text) {
		int i = text.length() - 1;
		while (i >= 0 && Character.isWhitespace(text.charAt(i))) {
			i--;
		}
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(text.charAt(i))) {
			i--;
		}
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(text.charAt(start))) {
			return null;
		}
		return text.substring(start, end);
	}

	private static String extractPrecedingIdentifier(String s, int openParenIndex) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
			i--;
		}
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) {
			i--;
		}
		int start = i + 1;
		if (start >= end || !Character.isJavaIdentifierStart(s.charAt(start))) {
			return null;
		}
		return s.substring(start, end);
	}

	private static boolean isPrecededByNonCallKeyword(String s, int openParenIndex, String callee) {
		int calleeStart = s.lastIndexOf(callee, openParenIndex);
		if (calleeStart < 0) {
			return false;
		}
		int i = calleeStart - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
			i--;
		}
		if (i >= 0 && s.charAt(i) == '.') {
			return false;
		}
		if (isPrecededWord(s, i, "new") || isPrecededWord(s, i, "case") || isPrecededWord(s, i, "instanceof")) {
			return true;
		}
		// Handle nested record patterns inside case/instanceof (e.g. case Wrapper(Point(int x, int y)))
		int j = i;
		while (j >= 0) {
			char ch = s.charAt(j);
			if (ch == ';' || ch == '{' || ch == '}' || ch == '=' || ch == '>') {
				return false;
			}
			if (Character.isJavaIdentifierPart(ch)) {
				int end = j + 1;
				while (j >= 0 && Character.isJavaIdentifierPart(s.charAt(j))) {
					j--;
				}
				String word = s.substring(j + 1, end);
				if ("when".equals(word) || "return".equals(word)) {
					return false;
				}
				if ("case".equals(word) || "instanceof".equals(word)) {
					return true;
				}
				continue;
			}
			j--;
		}
		return false;
	}

	private static boolean isPrecededWord(String s, int wordEndInclusive, String expected) {
		int i = wordEndInclusive;
		int end = i + 1;
		while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) {
			i--;
		}
		return expected.equals(s.substring(i + 1, end));
	}

	private static String extractReceiverBeforeCallee(String s, int openParenIndex, String callee) {
		int i = openParenIndex - 1;
		while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
			i--;
		}
		int calleeStart = i - callee.length() + 1;
		int dotIdx = calleeStart - 1;
		while (dotIdx >= 0 && Character.isWhitespace(s.charAt(dotIdx))) {
			dotIdx--;
		}
		if (dotIdx < 0 || s.charAt(dotIdx) != '.') {
			return null;
		}

		int recEnd = dotIdx;
		int j = dotIdx - 1;
		while (j >= 0 && Character.isWhitespace(s.charAt(j))) {
			j--;
		}
		if (j < 0) {
			return null;
		}
		if (s.charAt(j) == ')') {
			int parenDepth = 0;
			while (j >= 0) {
				if (s.charAt(j) == ')') {
					parenDepth++;
				} else if (s.charAt(j) == '(') {
					parenDepth--;
					if (parenDepth == 0) {
						j--;
						break;
					}
				}
				j--;
			}
			while (j >= 0 && Character.isJavaIdentifierPart(s.charAt(j))) {
				j--;
			}
			return s.substring(j + 1, recEnd).trim();
		}
		while (j >= 0 && (Character.isJavaIdentifierPart(s.charAt(j)) || s.charAt(j) == '.')) {
			j--;
		}
		String receiver = s.substring(j + 1, recEnd).trim();
		return receiver.isEmpty() ? null : receiver;
	}

	private static int firstNonWhitespaceOffset(String s, int start, int end) {
		int i = Math.max(0, start);
		int limit = Math.min(end, s.length());
		while (i < limit && Character.isWhitespace(s.charAt(i))) {
			i++;
		}
		return i;
	}

}

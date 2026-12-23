package io.arbiter.semantic;

import java.util.List;

/**
 * Immutable declaration span and signature metadata for a symbol inside a source file.
 */
public record SymbolDefinition(
		String qualifiedName,
		String name,
		String enclosingType,
		SymbolKind kind,
		String signature,
		List<String> paramTypes,
		int paramCount,
		int startLine,
		int endLine
) {

	public SymbolDefinition {
		paramTypes = paramTypes == null ? List.of() : List.copyOf(paramTypes);
	}

	public boolean isCallable() {
		return kind == SymbolKind.METHOD || kind == SymbolKind.FUNCTION;
	}

	public boolean containsRange(int rangeStart, int rangeEnd) {
		return rangeStart <= endLine && startLine <= rangeEnd;
	}

}

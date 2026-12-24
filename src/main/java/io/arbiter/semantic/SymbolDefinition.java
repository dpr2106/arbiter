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
		int endLine,
		int minRequiredParams
) {

	public SymbolDefinition(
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
		this(qualifiedName, name, enclosingType, kind, signature, paramTypes, paramCount, startLine, endLine, paramCount);
	}

	public SymbolDefinition {
		paramTypes = paramTypes == null ? List.of() : List.copyOf(paramTypes);
		if (minRequiredParams < 0 || minRequiredParams > paramCount) {
			minRequiredParams = Math.max(0, Math.min(minRequiredParams, paramCount));
		}
	}

	public boolean acceptsArity(int arity) {
		return arity >= minRequiredParams && arity <= paramCount;
	}

	/**
	 * Returns {@code true} when every arity accepted by {@code baseline} remains valid under {@code this}.
	 */
	public boolean coversArityRangeOf(SymbolDefinition baseline) {
		if (baseline == null) {
			return false;
		}
		return this.minRequiredParams <= baseline.minRequiredParams()
				&& this.paramCount >= baseline.paramCount();
	}

	public boolean isCallable() {
		return kind == SymbolKind.METHOD || kind == SymbolKind.FUNCTION;
	}

	public boolean containsRange(int rangeStart, int rangeEnd) {
		return rangeStart <= endLine && startLine <= rangeEnd;
	}

}

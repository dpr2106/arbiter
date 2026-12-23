package io.arbiter.semantic;

/**
 * Persisted symbol-level lease held by an active agent on a declaration span.
 */
public record SymbolLeaseRecord(
		String symbolLeaseId,
		String agentId,
		String repoPath,
		String filePath,
		String symbolName,
		String symbolKind,
		String signature,
		int paramCount,
		int startLine,
		int endLine,
		String updatedAt
) {
}

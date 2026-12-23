package io.arbiter.semantic;

import java.util.List;

/**
 * Point-in-time snapshot of the active symbol graph, breaking signature changes,
 * call-site dependency edges, and incremental parse cache metrics.
 */
public record SymbolGraphSnapshot(
		List<SymbolLeaseRecord> symbolLeases,
		List<SignatureChange> signatureChanges,
		List<DependencyEdge> dependencyEdges,
		long cacheHits,
		long cacheMisses
) {

	public SymbolGraphSnapshot {
		symbolLeases = symbolLeases == null ? List.of() : List.copyOf(symbolLeases);
		signatureChanges = signatureChanges == null ? List.of() : List.copyOf(signatureChanges);
		dependencyEdges = dependencyEdges == null ? List.of() : List.copyOf(dependencyEdges);
	}

}

package io.arbiter.semantic;

import java.util.List;

/**
 * Immutable extracted symbol table and call-site index for a single source file revision.
 */
public record FileSymbolSnapshot(
		String filePath,
		Language language,
		List<SymbolDefinition> symbols,
		List<CallSite> callSites
) {

	public FileSymbolSnapshot {
		symbols = symbols == null ? List.of() : List.copyOf(symbols);
		callSites = callSites == null ? List.of() : List.copyOf(callSites);
	}

}

package io.arbiter.semantic;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint exposing active symbol leases, signature changes, cross-file dependency edges,
 * and incremental parse cache statistics.
 */
@RestController
@RequestMapping("/api/symbols")
public class SymbolController {

	private final SymbolLeaseRegistry symbolLeaseRegistry;
	private final SymbolExtractorRegistry extractorRegistry;

	public SymbolController(
			SymbolLeaseRegistry symbolLeaseRegistry,
			SymbolExtractorRegistry extractorRegistry
	) {
		this.symbolLeaseRegistry = symbolLeaseRegistry;
		this.extractorRegistry = extractorRegistry;
	}

	@GetMapping
	public SymbolGraphSnapshot getSymbolGraph(@RequestParam(required = false) String repoPath) {
		return symbolLeaseRegistry.snapshotGraph(repoPath, extractorRegistry);
	}

}

package io.arbiter.semantic;

import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Routes source files by extension to the matching {@link LanguageSymbolExtractor}
 * and caches parsed snapshots via {@link SymbolParseCache}.
 */
@Component
public class SymbolExtractorRegistry {

	private final List<LanguageSymbolExtractor> extractors;
	private final SymbolParseCache cache;

	@Autowired
	public SymbolExtractorRegistry() {
		this(new SymbolParseCache());
	}

	public SymbolExtractorRegistry(SymbolParseCache cache) {
		this.extractors = List.of(
				new JavaSymbolExtractor(),
				new TypeScriptSymbolExtractor(),
				new PythonSymbolExtractor(),
				new CppSymbolExtractor()
		);
		this.cache = cache;
	}

	public boolean supports(String filePath) {
		return findExtractor(filePath).isPresent();
	}

	public Optional<FileSymbolSnapshot> extract(String filePath, String content) {
		Optional<LanguageSymbolExtractor> extractor = findExtractor(filePath);
		if (extractor.isEmpty()) {
			return Optional.empty();
		}
		FileSymbolSnapshot snapshot = cache.getOrParse(
				filePath,
				content,
				() -> extractor.get().extract(filePath, content)
		);
		return Optional.of(snapshot);
	}

	public long cacheHits() {
		return cache.hits();
	}

	public long cacheMisses() {
		return cache.misses();
	}

	public int cacheSize() {
		return cache.size();
	}

	public SymbolParseCache cache() {
		return cache;
	}

	private Optional<LanguageSymbolExtractor> findExtractor(String filePath) {
		if (filePath == null || filePath.isBlank()) {
			return Optional.empty();
		}
		for (LanguageSymbolExtractor extractor : extractors) {
			if (extractor.supports(filePath)) {
				return Optional.of(extractor);
			}
		}
		return Optional.empty();
	}

}

package io.arbiter.semantic;

/**
 * Contract for zero-dependency language-specific symbol and call-site extractors.
 */
public interface LanguageSymbolExtractor {

	boolean supports(String filePath);

	Language language();

	FileSymbolSnapshot extract(String filePath, String content);

}

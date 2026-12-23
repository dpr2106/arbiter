package io.arbiter.semantic;

import java.util.Locale;
import java.util.Optional;

/**
 * Source languages supported by Arbiter's zero-dependency symbol extractors.
 */
public enum Language {
	JAVA,
	TYPESCRIPT,
	JAVASCRIPT,
	PYTHON,
	CPP;

	public static Optional<Language> fromFilePath(String filePath) {
		if (filePath == null || filePath.isBlank()) {
			return Optional.empty();
		}
		String lower = filePath.trim().toLowerCase(Locale.ROOT);
		if (lower.endsWith(".java")) {
			return Optional.of(JAVA);
		}
		if (lower.endsWith(".ts") || lower.endsWith(".tsx")) {
			return Optional.of(TYPESCRIPT);
		}
		if (lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
			return Optional.of(JAVASCRIPT);
		}
		if (lower.endsWith(".py")) {
			return Optional.of(PYTHON);
		}
		if (lower.endsWith(".cpp") || lower.endsWith(".cc") || lower.endsWith(".cxx")
				|| lower.endsWith(".hpp") || lower.endsWith(".h") || lower.endsWith(".hh")) {
			return Optional.of(CPP);
		}
		return Optional.empty();
	}
}

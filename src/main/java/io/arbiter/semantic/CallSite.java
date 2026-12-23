package io.arbiter.semantic;

/**
 * Immutable call-site invocation extracted from a source file.
 */
public record CallSite(
		String calleeName,
		String receiver,
		int argCount,
		int line
) {
}

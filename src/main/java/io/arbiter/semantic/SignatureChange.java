package io.arbiter.semantic;

/**
 * Immutable record describing a callable signature modification or removal between revisions.
 */
public record SignatureChange(
		String filePath,
		String symbolName,
		String qualifiedName,
		String previousSignature,
		String currentSignature,
		int previousParamCount,
		int currentParamCount,
		ChangeKind changeKind,
		int startLine,
		int endLine
) {

	public enum ChangeKind {
		MODIFIED,
		REMOVED
	}

}

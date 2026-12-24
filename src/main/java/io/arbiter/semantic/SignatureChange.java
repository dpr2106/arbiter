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
		int endLine,
		int previousMinParamCount,
		int currentMinParamCount
) {

	public SignatureChange(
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
		this(
				filePath, symbolName, qualifiedName, previousSignature, currentSignature,
				previousParamCount, currentParamCount, changeKind, startLine, endLine,
				previousParamCount, currentParamCount
		);
	}

	public boolean breaksArity(int argCount) {
		boolean wasAccepted = argCount >= previousMinParamCount && argCount <= previousParamCount;
		if (!wasAccepted) {
			return false;
		}
		if (changeKind == ChangeKind.REMOVED || currentParamCount < 0) {
			return true;
		}
		return argCount < currentMinParamCount || argCount > currentParamCount;
	}

	public enum ChangeKind {
		MODIFIED,
		REMOVED
	}

}

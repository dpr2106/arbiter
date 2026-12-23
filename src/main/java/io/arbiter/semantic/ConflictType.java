package io.arbiter.semantic;

/**
 * Three-tier conflict classification produced by Arbiter's semantic collision analyzer.
 */
public enum ConflictType {
	LINE_HUNK,
	SAME_SYMBOL,
	SIGNATURE_DRIFT
}

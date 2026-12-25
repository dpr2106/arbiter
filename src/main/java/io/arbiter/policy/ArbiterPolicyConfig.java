package io.arbiter.policy;

import java.util.List;
import java.util.Objects;

/**
 * Immutable repository-level policy configuration loaded from {@code arbiter.yml} / {@code .arbiter.yml}
 * or {@link #defaults()}.
 */
public record ArbiterPolicyConfig(
		List<String> protectedPaths,
		PolicyAction protectedPathAction,
		int maxFilesPerAgent,
		int maxChangedLinesPerAgent,
		int maxChangedLinesPerFile,
		PolicyAction diffBudgetAction,
		boolean secretFirewallEnabled,
		double minEntropyThreshold,
		int minSecretTokenLength,
		List<String> secretAllowlistPatterns,
		PolicyAction secretAction,
		boolean loopBreakerEnabled,
		int loopWindowSeconds,
		int maxOscillations,
		int maxRapidEditsSameFile,
		PolicyAction loopAction,
		MergeQueuePolicyConfig mergeQueue
) {

	public static final List<String> DEFAULT_PROTECTED_PATHS = List.of(
			".env",
			".env.*",
			"arbiter.yml",
			".arbiter.yml",
			"**/*.pem",
			"**/*.key",
			"**/id_rsa*",
			"pom.xml",
			"**/migrations/**"
	);

	public ArbiterPolicyConfig {
		protectedPaths = protectedPaths == null ? List.of() : List.copyOf(protectedPaths);
		protectedPathAction = Objects.requireNonNullElse(protectedPathAction, PolicyAction.FREEZE);
		diffBudgetAction = Objects.requireNonNullElse(diffBudgetAction, PolicyAction.FREEZE);
		secretAllowlistPatterns = secretAllowlistPatterns == null ? List.of() : List.copyOf(secretAllowlistPatterns);
		secretAction = Objects.requireNonNullElse(secretAction, PolicyAction.FREEZE);
		loopAction = Objects.requireNonNullElse(loopAction, PolicyAction.FREEZE);
		mergeQueue = mergeQueue == null ? MergeQueuePolicyConfig.defaults() : mergeQueue;
	}

	/**
	 * Backward-compatible 16-argument constructor for existing callers and tests.
	 */
	public ArbiterPolicyConfig(
			List<String> protectedPaths,
			PolicyAction protectedPathAction,
			int maxFilesPerAgent,
			int maxChangedLinesPerAgent,
			int maxChangedLinesPerFile,
			PolicyAction diffBudgetAction,
			boolean secretFirewallEnabled,
			double minEntropyThreshold,
			int minSecretTokenLength,
			List<String> secretAllowlistPatterns,
			PolicyAction secretAction,
			boolean loopBreakerEnabled,
			int loopWindowSeconds,
			int maxOscillations,
			int maxRapidEditsSameFile,
			PolicyAction loopAction
	) {
		this(
				protectedPaths,
				protectedPathAction,
				maxFilesPerAgent,
				maxChangedLinesPerAgent,
				maxChangedLinesPerFile,
				diffBudgetAction,
				secretFirewallEnabled,
				minEntropyThreshold,
				minSecretTokenLength,
				secretAllowlistPatterns,
				secretAction,
				loopBreakerEnabled,
				loopWindowSeconds,
				maxOscillations,
				maxRapidEditsSameFile,
				loopAction,
				MergeQueuePolicyConfig.defaults()
		);
	}

	public static ArbiterPolicyConfig defaults() {
		return new ArbiterPolicyConfig(
				DEFAULT_PROTECTED_PATHS,
				PolicyAction.FREEZE,
				25,
				800,
				400,
				PolicyAction.FREEZE,
				true,
				4.2,
				20,
				List.of(),
				PolicyAction.FREEZE,
				true,
				120,
				2,
				8,
				PolicyAction.FREEZE,
				MergeQueuePolicyConfig.defaults()
		);
	}

}

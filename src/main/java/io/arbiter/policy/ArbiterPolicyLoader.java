package io.arbiter.policy;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Loads and validates repository-level {@code arbiter.yml} / {@code .arbiter.yml} policies using
 * SnakeYAML {@link SafeConstructor} and caches parsed configs by modification timestamp for hot-reload.
 */
@Component
public class ArbiterPolicyLoader {

	private static final int MAX_YAML_BYTES = 256 * 1024;

	private final ConcurrentHashMap<String, CachedPolicy> cache = new ConcurrentHashMap<>();

	public ArbiterPolicyConfig load(String repoPath) {
		if (repoPath == null || repoPath.isBlank()) {
			return ArbiterPolicyConfig.defaults();
		}
		Path repoRoot = Path.of(repoPath.trim()).toAbsolutePath().normalize();
		return load(repoRoot);
	}

	public ArbiterPolicyConfig load(Path repoRoot) {
		return loadWithMetadata(repoRoot).config();
	}

	public LoadedPolicy loadWithMetadata(String repoPath) {
		if (repoPath == null || repoPath.isBlank()) {
			return new LoadedPolicy(ArbiterPolicyConfig.defaults(), "DEFAULTS", null);
		}
		Path repoRoot = Path.of(repoPath.trim()).toAbsolutePath().normalize();
		return loadWithMetadata(repoRoot);
	}

	public LoadedPolicy loadWithMetadata(Path repoRoot) {
		if (repoRoot == null) {
			return new LoadedPolicy(ArbiterPolicyConfig.defaults(), "DEFAULTS", null);
		}
		Path normalizedRoot = repoRoot.toAbsolutePath().normalize();
		String cacheKey = LeaseRegistry.normalizeRepoPath(normalizedRoot.toString());

		Path configFile = resolveConfigFile(normalizedRoot);
		if (configFile == null) {
			cache.remove(cacheKey);
			return new LoadedPolicy(ArbiterPolicyConfig.defaults(), "DEFAULTS", null);
		}

		long mtimeMillis;
		long sizeBytes;
		try {
			mtimeMillis = Files.getLastModifiedTime(configFile).toMillis();
			sizeBytes = Files.size(configFile);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to inspect policy file " + configFile + ": " + ex.getMessage(),
					ex
			);
		}

		CachedPolicy cached = cache.get(cacheKey);
		if (cached != null
				&& cached.configFile().equals(configFile)
				&& cached.lastModifiedMillis() == mtimeMillis
				&& cached.sizeBytes() == sizeBytes) {
			return new LoadedPolicy(cached.config(), "FILE", configFile.toString().replace('\\', '/'));
		}

		String rawYaml;
		try {
			rawYaml = Files.readString(configFile, StandardCharsets.UTF_8);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to read policy file " + configFile + ": " + ex.getMessage(),
					ex
			);
		}

		ArbiterPolicyConfig parsed = parseYaml(rawYaml, configFile.toString());
		cache.put(cacheKey, new CachedPolicy(configFile, mtimeMillis, sizeBytes, parsed));
		return new LoadedPolicy(parsed, "FILE", configFile.toString().replace('\\', '/'));
	}

	public void clearCache() {
		cache.clear();
	}

	public ArbiterPolicyConfig parseYaml(String rawYaml, String sourceLabel) {
		if (rawYaml == null || rawYaml.isBlank()) {
			return ArbiterPolicyConfig.defaults();
		}

		LoaderOptions options = new LoaderOptions();
		options.setAllowDuplicateKeys(false);
		options.setAllowRecursiveKeys(false);
		options.setMaxAliasesForCollections(10);
		options.setNestingDepthLimit(25);
		options.setCodePointLimit(MAX_YAML_BYTES);

		Object loaded;
		try {
			Yaml yaml = new Yaml(new SafeConstructor(options));
			loaded = yaml.load(rawYaml);
		} catch (RuntimeException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid YAML in policy file " + sourceLabel + ": " + ex.getMessage(),
					ex
			);
		}

		if (loaded == null) {
			return ArbiterPolicyConfig.defaults();
		}
		if (!(loaded instanceof Map<?, ?> rawMap)) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Policy file " + sourceLabel + " must have a YAML mapping at the root"
			);
		}

		Map<String, Object> root = canonicalizeMap(rawMap);
		Map<String, Object> diffBudgetMap = extractSubMap(root, "diffbudget");
		Map<String, Object> secretMap = extractSubMap(root, "secretfirewall");
		Map<String, Object> loopMap = extractSubMap(root, "loopbreaker");
		Map<String, Object> protectedMap = extractSubMap(root, "protected");
		Map<String, Object> mergeQueueMap = extractSubMap(root, "mergequeue");

		ArbiterPolicyConfig defaults = ArbiterPolicyConfig.defaults();

		List<String> protectedPaths = firstPresent(
				root, "protectedpaths",
				protectedMap, "paths",
				defaults.protectedPaths(),
				val -> toStringList(val, "protectedPaths")
		);
		PolicyAction protectedPathAction = firstPresent(
				root, "protectedpathaction",
				protectedMap, "action",
				defaults.protectedPathAction(),
				val -> toPolicyAction(val, "protectedPathAction")
		);

		int maxFilesPerAgent = firstPresent(
				root, "maxfilesperagent",
				diffBudgetMap, "maxfilesperagent",
				defaults.maxFilesPerAgent(),
				val -> toNonNegativeInt(val, "maxFilesPerAgent")
		);
		int maxChangedLinesPerAgent = firstPresent(
				root, "maxchangedlinesperagent",
				diffBudgetMap, "maxchangedlinesperagent",
				defaults.maxChangedLinesPerAgent(),
				val -> toNonNegativeInt(val, "maxChangedLinesPerAgent")
		);
		int maxChangedLinesPerFile = firstPresent(
				root, "maxchangedlinesperfile",
				diffBudgetMap, "maxchangedlinesperfile",
				defaults.maxChangedLinesPerFile(),
				val -> toNonNegativeInt(val, "maxChangedLinesPerFile")
		);
		PolicyAction diffBudgetAction = firstPresent(
				root, "diffbudgetaction",
				diffBudgetMap, "action",
				defaults.diffBudgetAction(),
				val -> toPolicyAction(val, "diffBudgetAction")
		);

		boolean secretFirewallEnabled = firstPresent(
				root, "secretfirewallenabled",
				secretMap, "enabled",
				defaults.secretFirewallEnabled(),
				val -> toBoolean(val, "secretFirewallEnabled")
		);
		double minEntropyThreshold = firstPresent(
				root, "minentropythreshold",
				secretMap, "minentropythreshold",
				defaults.minEntropyThreshold(),
				val -> toEntropyThreshold(val, "minEntropyThreshold")
		);
		int minSecretTokenLength = firstPresent(
				root, "minsecrettokenlength",
				secretMap, "minsecrettokenlength",
				defaults.minSecretTokenLength(),
				val -> toPositiveInt(val, "minSecretTokenLength")
		);
		List<String> secretAllowlistPatterns = firstPresent(
				root, "secretallowlistpatterns",
				secretMap, "allowlistpatterns",
				defaults.secretAllowlistPatterns(),
				val -> toRegexList(val, "secretAllowlistPatterns")
		);
		PolicyAction secretAction = firstPresent(
				root, "secretaction",
				secretMap, "action",
				defaults.secretAction(),
				val -> toPolicyAction(val, "secretAction")
		);

		boolean loopBreakerEnabled = firstPresent(
				root, "loopbreakerenabled",
				loopMap, "enabled",
				defaults.loopBreakerEnabled(),
				val -> toBoolean(val, "loopBreakerEnabled")
		);
		int loopWindowSeconds = firstPresent(
				root, "loopwindowseconds",
				loopMap, "windowseconds",
				defaults.loopWindowSeconds(),
				val -> toPositiveInt(val, "loopWindowSeconds")
		);
		int maxOscillations = firstPresent(
				root, "maxoscillations",
				loopMap, "maxoscillations",
				defaults.maxOscillations(),
				val -> toPositiveInt(val, "maxOscillations")
		);
		int maxRapidEditsSameFile = firstPresent(
				root, "maxrapideditssamefile",
				loopMap, "maxrapideditssamefile",
				defaults.maxRapidEditsSameFile(),
				val -> toNonNegativeInt(val, "maxRapidEditsSameFile")
		);
		PolicyAction loopAction = firstPresent(
				root, "loopaction",
				loopMap, "action",
				defaults.loopAction(),
				val -> toPolicyAction(val, "loopAction")
		);

		String verifyCommand = firstPresent(
				root, "verifycommand",
				mergeQueueMap, "verifycommand",
				defaults.mergeQueue().verifyCommand(),
				val -> toOptionalString(val, "mergeQueue.verifyCommand")
		);
		int verifyTimeoutSeconds = firstPresent(
				root, "verifytimeoutseconds",
				mergeQueueMap, "verifytimeoutseconds",
				defaults.mergeQueue().verifyTimeoutSeconds(),
				val -> toPositiveInt(val, "mergeQueue.verifyTimeoutSeconds")
		);
		int maxBatchSize = firstPresent(
				root, "maxbatchsize",
				mergeQueueMap, "maxbatchsize",
				defaults.mergeQueue().maxBatchSize(),
				val -> toPositiveInt(val, "mergeQueue.maxBatchSize")
		);
		boolean requireCleanPolicies = firstPresent(
				root, "requirecleanpolicies",
				mergeQueueMap, "requirecleanpolicies",
				defaults.mergeQueue().requireCleanPolicies(),
				val -> toBoolean(val, "mergeQueue.requireCleanPolicies")
		);

		return new ArbiterPolicyConfig(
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
				new MergeQueuePolicyConfig(
						verifyCommand,
						verifyTimeoutSeconds,
						maxBatchSize,
						requireCleanPolicies
				)
		);
	}

	private static Path resolveConfigFile(Path repoRoot) {
		Path primary = repoRoot.resolve("arbiter.yml");
		if (Files.isRegularFile(primary)) {
			return primary;
		}
		Path hidden = repoRoot.resolve(".arbiter.yml");
		if (Files.isRegularFile(hidden)) {
			return hidden;
		}
		return null;
	}

	private static Map<String, Object> canonicalizeMap(Map<?, ?> rawMap) {
		Map<String, Object> result = new LinkedHashMap<>();
		for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
			if (entry.getKey() == null) {
				continue;
			}
			String normalizedKey = canonicalKey(String.valueOf(entry.getKey()));
			result.put(normalizedKey, entry.getValue());
		}
		return result;
	}

	private static Map<String, Object> extractSubMap(Map<String, Object> root, String key) {
		Object val = root.get(key);
		if (val instanceof Map<?, ?> sub) {
			return canonicalizeMap(sub);
		}
		return Map.of();
	}

	private static String canonicalKey(String rawKey) {
		return rawKey.trim().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
	}

	private static <T> T firstPresent(
			Map<String, Object> root,
			String rootKey,
			Map<String, Object> sub,
			String subKey,
			T defaultValue,
			ValueParser<T> parser
	) {
		if (root.containsKey(rootKey)) {
			return parser.parse(root.get(rootKey));
		}
		if (sub.containsKey(subKey)) {
			return parser.parse(sub.get(subKey));
		}
		return defaultValue;
	}

	private static List<String> toStringList(Object value, String fieldName) {
		if (value == null) {
			return List.of();
		}
		if (!(value instanceof List<?> list)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be a list of strings");
		}
		List<String> out = new ArrayList<>(list.size());
		for (Object item : list) {
			if (item == null || item instanceof Map<?, ?> || item instanceof List<?>
					|| String.valueOf(item).isBlank()) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must contain non-blank scalar strings");
			}
			out.add(String.valueOf(item).trim());
		}
		return List.copyOf(out);
	}

	private static List<String> toRegexList(Object value, String fieldName) {
		List<String> patterns = toStringList(value, fieldName);
		for (String regex : patterns) {
			try {
				Pattern.compile(regex);
			} catch (PatternSyntaxException ex) {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						"Invalid regex in " + fieldName + ": " + regex + " (" + ex.getDescription() + ")",
						ex
				);
			}
		}
		return patterns;
	}

	private static PolicyAction toPolicyAction(Object value, String fieldName) {
		if (value == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must not be null");
		}
		String raw = String.valueOf(value).trim().toUpperCase(Locale.ROOT);
		try {
			return PolicyAction.valueOf(raw);
		} catch (IllegalArgumentException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid PolicyAction for " + fieldName + ": " + value
			);
		}
	}

	private static int toNonNegativeInt(Object value, String fieldName) {
		if (!(value instanceof Number num)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be an integer");
		}
		int parsed = num.intValue();
		if (num instanceof Double || num instanceof Float) {
			double d = num.doubleValue();
			if (d != Math.rint(d)) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be an integer");
			}
		}
		if (parsed < 0) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must not be negative: " + parsed);
		}
		return parsed;
	}

	private static int toPositiveInt(Object value, String fieldName) {
		int parsed = toNonNegativeInt(value, fieldName);
		if (parsed <= 0) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be > 0: " + parsed);
		}
		return parsed;
	}

	private static double toEntropyThreshold(Object value, String fieldName) {
		if (!(value instanceof Number num)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be a number");
		}
		double parsed = num.doubleValue();
		if (Double.isNaN(parsed) || Double.isInfinite(parsed) || parsed <= 0.0 || parsed > 8.0) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					fieldName + " must be > 0.0 and <= 8.0: " + parsed
			);
		}
		return parsed;
	}

	private static boolean toBoolean(Object value, String fieldName) {
		if (value instanceof Boolean b) {
			return b;
		}
		throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be a boolean");
	}

	private static String toOptionalString(Object value, String fieldName) {
		if (value == null) {
			return null;
		}
		if (!(value instanceof String str)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must be a string");
		}
		String trimmed = str.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	@FunctionalInterface
	private interface ValueParser<T> {
		T parse(Object raw);
	}

	public record LoadedPolicy(ArbiterPolicyConfig config, String source, String configPath) {
	}

	private record CachedPolicy(Path configFile, long lastModifiedMillis, long sizeBytes, ArbiterPolicyConfig config) {
	}

}

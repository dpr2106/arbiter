package io.arbiter.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Clean positional + option parser supporting {@code --flag}, {@code --key value},
 * {@code --key=value}, and {@code -h/--help}, with global option extraction.
 */
public final class CliArgs {

	private static final Set<String> VALUE_OPTIONS_IN_PREPASS = Set.of("--url");

	private final List<String> positionals;
	private final Map<String, String> options;
	private final Set<String> flags;

	private CliArgs(List<String> positionals, Map<String, String> options, Set<String> flags) {
		this.positionals = List.copyOf(positionals);
		this.options = Map.copyOf(options);
		this.flags = Set.copyOf(flags);
	}

	public record GlobalParseResult(
			String urlOverride,
			boolean jsonOutput,
			boolean noColor,
			boolean helpRequested,
			boolean versionRequested,
			List<String> remainingArgs
	) {
	}

	public static GlobalParseResult extractGlobalOptions(String[] rawArgs) {
		String urlOverride = null;
		boolean jsonOutput = false;
		boolean noColor = false;
		boolean helpRequested = false;
		boolean versionRequested = false;
		List<String> remaining = new ArrayList<>();

		if (rawArgs == null) {
			return new GlobalParseResult(null, false, false, false, false, List.of());
		}

		for (int i = 0; i < rawArgs.length; i++) {
			String arg = rawArgs[i];
			if (arg == null) {
				continue;
			}
			if ("--json".equals(arg)) {
				jsonOutput = true;
			} else if ("--no-color".equals(arg)) {
				noColor = true;
			} else if ("--version".equals(arg)) {
				versionRequested = true;
			} else if ("--url".equals(arg)) {
				if (i + 1 >= rawArgs.length || rawArgs[i + 1].startsWith("--")) {
					throw new CliException(CliExitCodes.USAGE, "Option --url requires a value");
				}
				urlOverride = rawArgs[++i];
			} else if (arg.startsWith("--url=")) {
				String val = arg.substring("--url=".length());
				if (val.isBlank()) {
					throw new CliException(CliExitCodes.USAGE, "Option --url requires a non-blank value");
				}
				urlOverride = val;
			} else {
				if ("-h".equals(arg) || "--help".equals(arg)) {
					helpRequested = true;
				}
				remaining.add(arg);
			}
		}

		return new GlobalParseResult(urlOverride, jsonOutput, noColor, helpRequested, versionRequested, remaining);
	}

	public static CliArgs parse(List<String> tokens, Set<String> booleanFlags) {
		Set<String> knownBoolFlags = booleanFlags == null ? Set.of() : booleanFlags;
		List<String> positionals = new ArrayList<>();
		Map<String, String> options = new LinkedHashMap<>();
		java.util.LinkedHashSet<String> flags = new java.util.LinkedHashSet<>();

		for (int i = 0; i < tokens.size(); i++) {
			String token = tokens.get(i);
			if (token == null) {
				continue;
			}
			if ("-h".equals(token) || "--help".equals(token)) {
				flags.add("help");
				continue;
			}
			if (token.startsWith("--")) {
				String raw = token.substring(2);
				if (raw.isEmpty()) {
					throw new CliException(CliExitCodes.USAGE, "Empty option '--'");
				}
				int eq = raw.indexOf('=');
				if (eq >= 0) {
					String key = raw.substring(0, eq);
					String value = raw.substring(eq + 1);
					if (key.isBlank()) {
						throw new CliException(CliExitCodes.USAGE, "Malformed option: " + token);
					}
					if (knownBoolFlags.contains(key)) {
						if ("true".equalsIgnoreCase(value)) {
							flags.add(key);
						} else if (!"false".equalsIgnoreCase(value)) {
							throw new CliException(
									CliExitCodes.USAGE,
									"Flag --" + key + " expects true or false, got: " + value
							);
						}
					} else {
						options.put(key, value);
					}
					continue;
				}

				if (knownBoolFlags.contains(raw)) {
					flags.add(raw);
					continue;
				}
				if (i + 1 >= tokens.size()) {
					throw new CliException(CliExitCodes.USAGE, "Option --" + raw + " requires a value");
				}
				String next = tokens.get(++i);
				if (next.startsWith("--") && VALUE_OPTIONS_IN_PREPASS.contains(next)) {
					throw new CliException(CliExitCodes.USAGE, "Option --" + raw + " requires a value");
				}
				options.put(raw, next);
			} else {
				positionals.add(token);
			}
		}

		return new CliArgs(positionals, options, flags);
	}

	public boolean isHelpRequested() {
		return flags.contains("help");
	}

	public boolean hasFlag(String name) {
		return flags.contains(name);
	}

	public Optional<String> optional(String name) {
		String val = options.get(name);
		if (val == null || val.isBlank()) {
			return Optional.empty();
		}
		return Optional.of(val.trim());
	}

	public String required(String name) {
		return optional(name).orElseThrow(() ->
				new CliException(CliExitCodes.USAGE, "Missing required option: --" + name));
	}

	public Optional<Integer> optionalInt(String name) {
		Optional<String> raw = optional(name);
		if (raw.isEmpty()) {
			return Optional.empty();
		}
		try {
			return Optional.of(Integer.parseInt(raw.get()));
		} catch (NumberFormatException ex) {
			throw new CliException(CliExitCodes.USAGE, "Option --" + name + " must be an integer: " + raw.get());
		}
	}

	public List<String> positionals() {
		return positionals;
	}

	public Optional<String> positional(int index) {
		if (index < 0 || index >= positionals.size()) {
			return Optional.empty();
		}
		String val = positionals.get(index);
		return val == null || val.isBlank() ? Optional.empty() : Optional.of(val.trim());
	}

	public String requiredPositional(int index, String label) {
		return positional(index).orElseThrow(() ->
				new CliException(CliExitCodes.USAGE, "Missing required argument: <" + label + ">"));
	}

	public Set<String> optionKeys() {
		return options.keySet();
	}

}

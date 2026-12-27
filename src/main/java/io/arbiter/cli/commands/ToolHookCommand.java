package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterCli;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Fast-path AI coding tool hook shim ({@code arbiter tool-hook claude|codex}).
 * Reads hook event JSON from stdin, skips safe read-only tool calls without network overhead,
 * evaluates writes/commands against the running Arbiter daemon, and emits tool-native JSON responses.
 */
public final class ToolHookCommand implements ArbiterCli.FlagAwareCommand {

	private static final Set<String> FAST_READ_TOOLS = Set.of("read", "glob", "grep", "ls", "view", "view_file");
	private static final Pattern SENSITIVE_PATH = Pattern.compile(
			"(?i)(?:\\.env(?:\\.|$)|\\.pem$|\\.key$|\\.p12$|\\.pfx$|id_rsa|id_ed25519|\\.npmrc|\\.netrc|credentials|secrets|\\.aws|\\.ssh)"
	);

	private final InputStream stdinStream;

	public ToolHookCommand() {
		this(System.in);
	}

	public ToolHookCommand(InputStream stdinStream) {
		this.stdinStream = stdinStream;
	}

	@Override
	public String name() {
		return "tool-hook";
	}

	@Override
	public String description() {
		return "Evaluate Claude Code or Codex tool-hook payloads via stdin JSON";
	}

	@Override
	public String usage() {
		return "arbiter tool-hook <claude|codex> [--strict]";
	}

	@Override
	public Set<String> booleanFlags() {
		return Set.of("strict");
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) throws IOException {
		String vendor = args.requiredPositional(0, "vendor").toLowerCase(Locale.ROOT);
		if (!"claude".equals(vendor) && !"codex".equals(vendor)) {
			throw new CliException(
					CliExitCodes.USAGE,
					"Unknown tool-hook vendor '" + vendor + "'. Expected: claude or codex"
			);
		}

		boolean strict = args.hasFlag("strict")
				|| "1".equals(System.getenv("ARBITER_STRICT"))
				|| "true".equalsIgnoreCase(System.getenv("ARBITER_STRICT"));

		String rawInput = new String(stdinStream.readNBytes(4 * 1024 * 1024), StandardCharsets.UTF_8).trim();
		if (rawInput.isEmpty()) {
			return CliExitCodes.OK;
		}

		JsonNode payload;
		try {
			payload = ctx.objectMapper().readTree(rawInput);
		} catch (Exception ex) {
			return CliExitCodes.OK;
		}

		String event = payload.path("hook_event_name").asText("");
		String sessionId = payload.path("session_id").asText("default");
		String cwd = payload.path("cwd").asText("");
		String toolName = payload.path("tool_name").asText("");
		JsonNode toolInput = payload.path("tool_input");

		String filePath = firstNonBlank(
				toolInput.path("file_path").asText(""),
				toolInput.path("path").asText(""),
				toolInput.path("target_file").asText("")
		);
		String command = firstNonBlank(
				toolInput.path("command").asText(""),
				toolInput.path("cmd").asText("")
		);
		String proposedContent = extractProposedContent(toolInput);

		// Instant zero-HTTP fast-path for ordinary non-sensitive Read/Glob/Grep calls
		String normEvent = event.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
		String normTool = toolName.toLowerCase(Locale.ROOT);
		if (("pretooluse".equals(normEvent) || "posttooluse".equals(normEvent))
				&& FAST_READ_TOOLS.contains(normTool)
				&& !SENSITIVE_PATH.matcher(filePath).find()) {
			return CliExitCodes.OK;
		}

		Map<String, Object> req = new LinkedHashMap<>();
		req.put("vendor", vendor);
		req.put("event", event);
		req.put("sessionId", sessionId);
		req.put("cwd", cwd);
		req.put("toolName", toolName);
		req.put("filePath", filePath);
		req.put("proposedContent", proposedContent);
		req.put("command", command);

		JsonNode result;
		try {
			result = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/tool-hooks/evaluate", req));
		} catch (RuntimeException ex) {
			if (strict) {
				String reason = "Arbiter strict mode blocked tool call because daemon is unreachable: " + ex.getMessage();
				ctx.output().printJson(formatBlockedOutput(vendor, event, reason));
				return CliExitCodes.OK;
			}
			if ("sessionstart".equals(normEvent)) {
				ctx.output().printJson(Map.of(
						"systemMessage",
						"Arbiter daemon unreachable; running fail-open without cross-agent guards."
				));
			}
			return CliExitCodes.OK;
		}

		boolean allowed = result.path("allowed").asBoolean(true);
		String reason = result.path("reason").asText("");
		String systemMessage = result.path("systemMessage").asText("");

		if (!allowed) {
			String blockReason = reason.isBlank() ? "Blocked by Arbiter policy." : reason;
			ctx.output().printJson(formatBlockedOutput(vendor, event, blockReason));
			return CliExitCodes.OK;
		}

		if (!systemMessage.isBlank()) {
			ctx.output().printJson(Map.of("systemMessage", systemMessage));
		}
		return CliExitCodes.OK;
	}

	private static Map<String, Object> formatBlockedOutput(String vendor, String event, String reason) {
		if ("claude".equals(vendor) && "PreToolUse".equalsIgnoreCase(event)) {
			Map<String, Object> specific = new LinkedHashMap<>();
			specific.put("hookEventName", "PreToolUse");
			specific.put("permissionDecision", "deny");
			specific.put("permissionDecisionReason", reason);
			return Map.of("hookSpecificOutput", specific);
		}
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("decision", "block");
		block.put("reason", reason);
		return block;
	}

	private static String extractProposedContent(JsonNode toolInput) {
		if (toolInput == null || toolInput.isMissingNode() || toolInput.isNull()) {
			return "";
		}
		String direct = firstNonBlank(
				toolInput.path("new_string").asText(""),
				toolInput.path("content").asText(""),
				toolInput.path("new_source").asText(""),
				toolInput.path("patch").asText(""),
				toolInput.path("input").asText(""),
				toolInput.path("ReplacementContent").asText("")
		);
		if (!direct.isBlank()) {
			return direct;
		}
		JsonNode edits = toolInput.path("edits");
		if (edits.isArray()) {
			StringBuilder sb = new StringBuilder();
			for (JsonNode e : edits) {
				String s = e.path("new_string").asText("");
				if (!s.isBlank()) {
					if (sb.length() > 0) {
						sb.append('\n');
					}
					sb.append(s);
				}
			}
			return sb.toString();
		}
		return "";
	}

	private static String firstNonBlank(String... candidates) {
		for (String c : candidates) {
			if (c != null && !c.isBlank()) {
				return c;
			}
		}
		return "";
	}

}

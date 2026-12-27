package io.arbiter.cli.commands;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Safely installs, detects, and removes Arbiter AI coding-tool hook and MCP configurations
 * ({@code Claude Code}, {@code Codex}, {@code Cursor}, {@code Gemini CLI}) while preserving any
 * user-defined hooks or servers already present in those files.
 */
public final class ToolConfigManager {

	public static final String CLAUDE_SETTINGS_REL = ".claude/settings.local.json";
	public static final String CODEX_HOOKS_REL = ".codex/hooks.json";
	public static final String MCP_JSON_REL = ".mcp.json";
	public static final String CURSOR_MCP_REL = ".cursor/mcp.json";

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final List<String> HOOK_EVENTS = List.of("PreToolUse", "PostToolUse", "SessionStart", "Stop");

	private ToolConfigManager() {
	}

	public static List<String> install(
			Path repoDir,
			String daemonUrl,
			Set<String> targets
	) throws IOException {
		String base = stripTrailingSlash(daemonUrl);
		String mcpEndpoint = base + "/mcp";
		List<String> updatedFiles = new ArrayList<>();

		if (targets.contains("claude")) {
			Path claudeSettings = repoDir.resolve(CLAUDE_SETTINGS_REL);
			upsertToolHooksFile(claudeSettings, "arbiter tool-hook claude");
			updatedFiles.add(CLAUDE_SETTINGS_REL);
		}
		if (targets.contains("codex")) {
			Path codexHooks = repoDir.resolve(CODEX_HOOKS_REL);
			upsertToolHooksFile(codexHooks, "arbiter tool-hook codex");
			updatedFiles.add(CODEX_HOOKS_REL);
		}
		if (targets.contains("mcp")) {
			upsertMcpServer(repoDir.resolve(MCP_JSON_REL), mcpEndpoint, true);
			updatedFiles.add(MCP_JSON_REL);
		}
		if (targets.contains("cursor")) {
			upsertMcpServer(repoDir.resolve(CURSOR_MCP_REL), mcpEndpoint, false);
			updatedFiles.add(CURSOR_MCP_REL);
		}
		return updatedFiles;
	}

	public static List<String> uninstall(Path repoDir, Set<String> targets) throws IOException {
		List<String> updatedFiles = new ArrayList<>();
		if (targets.contains("claude")) {
			Path claudeSettings = repoDir.resolve(CLAUDE_SETTINGS_REL);
			if (removeArbiterHooksFromFile(claudeSettings)) {
				updatedFiles.add(CLAUDE_SETTINGS_REL);
			}
		}
		if (targets.contains("codex")) {
			Path codexHooks = repoDir.resolve(CODEX_HOOKS_REL);
			if (removeArbiterHooksFromFile(codexHooks)) {
				updatedFiles.add(CODEX_HOOKS_REL);
			}
		}
		if (targets.contains("mcp")) {
			Path mcpFile = repoDir.resolve(MCP_JSON_REL);
			if (removeArbiterMcpServer(mcpFile)) {
				updatedFiles.add(MCP_JSON_REL);
			}
		}
		if (targets.contains("cursor")) {
			Path cursorFile = repoDir.resolve(CURSOR_MCP_REL);
			if (removeArbiterMcpServer(cursorFile)) {
				updatedFiles.add(CURSOR_MCP_REL);
			}
		}
		return updatedFiles;
	}

	public static List<String> detectConfiguredTools(Path repoDir) {
		List<String> found = new ArrayList<>();
		if (hasArbiterHook(repoDir.resolve(CLAUDE_SETTINGS_REL), "arbiter tool-hook claude")) {
			found.add("Claude Code");
		}
		if (hasArbiterHook(repoDir.resolve(CODEX_HOOKS_REL), "arbiter tool-hook codex")) {
			found.add("Codex");
		}
		if (hasArbiterMcpServer(repoDir.resolve(MCP_JSON_REL))) {
			found.add("MCP (.mcp.json)");
		}
		if (hasArbiterMcpServer(repoDir.resolve(CURSOR_MCP_REL))) {
			found.add("Cursor");
		}
		return found;
	}

	private static void upsertToolHooksFile(Path filePath, String command) throws IOException {
		ObjectNode root = readObjectOrCreate(filePath);
		ObjectNode hooks = root.has("hooks") && root.get("hooks").isObject()
				? (ObjectNode) root.get("hooks")
				: root.putObject("hooks");

		for (String event : HOOK_EVENTS) {
			ArrayNode list = hooks.has(event) && hooks.get(event).isArray()
					? (ArrayNode) hooks.get(event)
					: hooks.putArray(event);
			if (!arrayContainsArbiterHook(list)) {
				ObjectNode matcherBlock = MAPPER.createObjectNode();
				if ("PreToolUse".equals(event) || "PostToolUse".equals(event)) {
					matcherBlock.put("matcher", "*");
				}
				ArrayNode innerHooks = matcherBlock.putArray("hooks");
				ObjectNode hookEntry = innerHooks.addObject();
				hookEntry.put("type", "command");
				hookEntry.put("command", command);
				hookEntry.put("timeout", 15);
				list.add(matcherBlock);
			}
		}
		writePrettyJson(filePath, root);
	}

	private static void upsertMcpServer(Path filePath, String mcpEndpoint, boolean includeHttpType) throws IOException {
		ObjectNode root = readObjectOrCreate(filePath);
		ObjectNode servers = root.has("mcpServers") && root.get("mcpServers").isObject()
				? (ObjectNode) root.get("mcpServers")
				: root.putObject("mcpServers");
		ObjectNode arbiter = MAPPER.createObjectNode();
		if (includeHttpType) {
			arbiter.put("type", "http");
		}
		arbiter.put("url", mcpEndpoint);
		servers.set("arbiter", arbiter);
		writePrettyJson(filePath, root);
	}

	private static boolean removeArbiterHooksFromFile(Path filePath) throws IOException {
		if (!Files.isRegularFile(filePath)) {
			return false;
		}
		ObjectNode root = readObjectOrCreate(filePath);
		JsonNode hooksNode = root.get("hooks");
		if (!(hooksNode instanceof ObjectNode hooks)) {
			return false;
		}
		boolean changed = false;
		for (String event : HOOK_EVENTS) {
			JsonNode arrNode = hooks.get(event);
			if (!(arrNode instanceof ArrayNode arr)) {
				continue;
			}
			for (int i = arr.size() - 1; i >= 0; i--) {
				if (nodeContainsArbiterHook(arr.get(i))) {
					arr.remove(i);
					changed = true;
				}
			}
			if (arr.isEmpty()) {
				hooks.remove(event);
			}
		}
		if (hooks.isEmpty()) {
			root.remove("hooks");
		}
		if (changed) {
			if (root.isEmpty()) {
				Files.deleteIfExists(filePath);
			} else {
				writePrettyJson(filePath, root);
			}
		}
		return changed;
	}

	private static boolean removeArbiterMcpServer(Path filePath) throws IOException {
		if (!Files.isRegularFile(filePath)) {
			return false;
		}
		ObjectNode root = readObjectOrCreate(filePath);
		JsonNode serversNode = root.get("mcpServers");
		if (!(serversNode instanceof ObjectNode servers) || !servers.has("arbiter")) {
			return false;
		}
		servers.remove("arbiter");
		if (servers.isEmpty()) {
			root.remove("mcpServers");
		}
		if (root.isEmpty()) {
			Files.deleteIfExists(filePath);
		} else {
			writePrettyJson(filePath, root);
		}
		return true;
	}

	private static boolean hasArbiterHook(Path filePath, String expectedCmd) {
		if (!Files.isRegularFile(filePath)) {
			return false;
		}
		try {
			JsonNode root = MAPPER.readTree(Files.readString(filePath, StandardCharsets.UTF_8));
			JsonNode hooks = root.path("hooks");
			for (String event : HOOK_EVENTS) {
				JsonNode arr = hooks.path(event);
				if (arr.isArray()) {
					for (JsonNode item : arr) {
						for (JsonNode inner : item.path("hooks")) {
							if (inner.path("command").asText("").contains(expectedCmd)) {
								return true;
							}
						}
					}
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	private static boolean hasArbiterMcpServer(Path filePath) {
		if (!Files.isRegularFile(filePath)) {
			return false;
		}
		try {
			JsonNode root = MAPPER.readTree(Files.readString(filePath, StandardCharsets.UTF_8));
			return root.path("mcpServers").has("arbiter");
		} catch (Exception ignored) {
			return false;
		}
	}

	private static boolean arrayContainsArbiterHook(ArrayNode arr) {
		for (JsonNode item : arr) {
			if (nodeContainsArbiterHook(item)) {
				return true;
			}
		}
		return false;
	}

	private static boolean nodeContainsArbiterHook(JsonNode item) {
		JsonNode innerHooks = item.path("hooks");
		if (innerHooks.isArray()) {
			for (JsonNode h : innerHooks) {
				if (h.path("command").asText("").contains("arbiter tool-hook")) {
					return true;
				}
			}
		}
		return item.path("command").asText("").contains("arbiter tool-hook");
	}

	private static ObjectNode readObjectOrCreate(Path filePath) throws IOException {
		if (Files.isRegularFile(filePath)) {
			String raw = Files.readString(filePath, StandardCharsets.UTF_8);
			if (!raw.isBlank()) {
				JsonNode parsed = MAPPER.readTree(raw);
				if (parsed instanceof ObjectNode obj) {
					return obj;
				}
			}
		}
		return MAPPER.createObjectNode();
	}

	private static void writePrettyJson(Path filePath, ObjectNode node) throws IOException {
		Path parent = filePath.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n";
		Files.writeString(filePath, json, StandardCharsets.UTF_8);
	}

	private static String stripTrailingSlash(String url) {
		if (url == null || url.isBlank()) {
			return "http://127.0.0.1:8080";
		}
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}

	public static Map<String, Object> summaryMap(List<String> updatedFiles) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("updatedFiles", updatedFiles);
		map.put("count", updatedFiles.size());
		return map;
	}

}

package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Fetches ready-to-paste MCP client configuration snippets from the running Arbiter daemon.
 */
public final class McpCommand implements CliCommand {

	@Override
	public String name() {
		return "mcp";
	}

	@Override
	public String description() {
		return "Print ready-to-paste MCP configuration snippets for AI coding clients";
	}

	@Override
	public String usage() {
		return "arbiter mcp config";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		if (!"config".equals(sub)) {
			throw new CliException(
					CliExitCodes.USAGE,
					"Unknown mcp subcommand '" + sub + "'. Expected: config"
			);
		}

		String url = ArbiterApiClient.withQuery("/api/mcp/config", Map.of("baseUrl", ctx.daemonUrl()));
		JsonNode config = ctx.apiClient().readTree(ctx.apiClient().get(url));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(config);
			return CliExitCodes.OK;
		}

		ctx.output().section("Arbiter MCP Configuration");
		ctx.output().kv("MCP Endpoint", config.path("mcpEndpoint").asText("-"));
		ctx.output().kv("Protocol Version", config.path("protocolVersion").asText("-"));

		ctx.output().section("Claude Code");
		ctx.output().info("  CLI: " + config.path("claudeCode").path("cliCommand").asText("-"));
		ctx.output().printJson(Map.of("mcpServers", config.path("claudeCode").path("mcpServers")));

		ctx.output().section("Cursor");
		ctx.output().printJson(config.path("cursor"));

		ctx.output().section("Gemini CLI");
		ctx.output().printJson(config.path("geminiCli"));
		return CliExitCodes.OK;
	}

}

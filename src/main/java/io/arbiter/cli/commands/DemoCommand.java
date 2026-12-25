package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Starts or resets zero-API-key multi-agent conflict/policy/merge-bisection demos.
 */
public final class DemoCommand implements CliCommand {

	@Override
	public String name() {
		return "demo";
	}

	@Override
	public String description() {
		return "Start or reset deterministic multi-agent demo scenarios";
	}

	@Override
	public String usage() {
		return """
				arbiter demo start [--scenario line|semantic|policy|merge]
				  arbiter demo reset""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "start" -> handleStart(args, ctx);
			case "reset" -> handleReset(ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown demo subcommand '" + sub + "'. Expected: start, reset"
			);
		};
	}

	private int handleStart(CliArgs args, CliContext ctx) {
		String scenario = args.optional("scenario")
				.map(s -> s.toLowerCase(Locale.ROOT))
				.orElse("line");

		String url = ArbiterApiClient.withQuery("/api/demo/start", Map.of("scenario", scenario));
		JsonNode resp = ctx.apiClient().readTree(ctx.apiClient().postJson(url, Map.of()));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(resp);
			return CliExitCodes.OK;
		}

		ctx.output().section("Demo Scenario Started (" + scenario + ")");
		ctx.output().kv("Status", ctx.output().badge(resp.path("status").asText("-")));
		ctx.output().kv("Sandbox Path", resp.path("sandboxPath").asText("-"));
		ctx.output().kv("Agents", resp.path("agents").size());
		ctx.output().kv("Leases", resp.path("leases").size());
		ctx.output().kv("Open Conflicts", resp.path("conflicts").size());
		if (resp.path("mergedAgentIds").isArray() && !resp.path("mergedAgentIds").isEmpty()) {
			ctx.output().kv("Merged Agents", joinArray(resp.path("mergedAgentIds")));
			ctx.output().kv("Blamed Agents", joinArray(resp.path("blamedAgentIds")));
			ctx.output().kv("Bisect Steps", resp.path("bisectStepsCount").asInt());
		}
		return CliExitCodes.OK;
	}

	private int handleReset(CliContext ctx) {
		JsonNode resp = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/demo/reset", Map.of()));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(resp);
			return CliExitCodes.OK;
		}
		ctx.output().info("Reset demo sandbox: " + resp.path("sandboxPath").asText("-"));
		return CliExitCodes.OK;
	}

	private static String joinArray(JsonNode array) {
		List<String> items = new ArrayList<>();
		for (JsonNode item : array) {
			items.add(item.asText());
		}
		return items.isEmpty() ? "-" : String.join(", ", items);
	}

}

package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.cli.CliOutput;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Inspects and resolves line-hunk and semantic file collisions ({@code list}, {@code resolve}).
 */
public final class ConflictsCommand implements CliCommand {

	@Override
	public String name() {
		return "conflicts";
	}

	@Override
	public String description() {
		return "List or resolve line-hunk and semantic collisions";
	}

	@Override
	public String usage() {
		return """
				arbiter conflicts list [--repo <path>] [--status OPEN|RESOLVED]
				  arbiter conflicts resolve <conflictId> [--strategy KEEP_OWNER|PROMOTE_COLLIDING|MARK_RESOLVED]""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "list" -> handleList(args, ctx);
			case "resolve" -> handleResolve(args, ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown conflicts subcommand '" + sub + "'. Expected: list, resolve"
			);
		};
	}

	private int handleList(CliArgs args, CliContext ctx) {
		String repoFilter = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		Map<String, String> params = new LinkedHashMap<>();
		args.optional("status").ifPresent(s -> params.put("status", s.toUpperCase(Locale.ROOT)));

		String url = ArbiterApiClient.withQuery("/api/conflicts", params);
		JsonNode raw = ctx.apiClient().readTree(ctx.apiClient().get(url));

		List<JsonNode> filtered = new ArrayList<>();
		for (JsonNode c : raw) {
			if (CliSupport.repoMatches(c.path("repoPath").asText(), repoFilter)) {
				filtered.add(c);
			}
		}

		if (ctx.jsonOutput()) {
			ctx.output().printJson(filtered);
			return CliExitCodes.OK;
		}

		if (filtered.isEmpty()) {
			ctx.output().info("No matching conflicts found.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(filtered.size());
		for (JsonNode c : filtered) {
			String fileAndSymbol = c.path("filePath").asText("-");
			if (c.hasNonNull("symbolName")) {
				fileAndSymbol += " (" + c.path("symbolName").asText() + ")";
			}
			rows.add(List.of(
					c.path("conflictId").asText("-"),
					c.path("conflictType").asText("LINE_HUNK"),
					ctx.output().badge(c.path("severity").asText("HIGH")),
					ctx.output().badge(c.path("status").asText("-")),
					CliOutput.truncate(fileAndSymbol, 42),
					c.path("ownerAgentId").asText("-") + " vs " + c.path("collidingAgentId").asText("-")
			));
		}
		ctx.output().table(
				List.of("CONFLICT ID", "TYPE", "SEVERITY", "STATUS", "TARGET", "AGENTS"),
				rows
		);
		return CliExitCodes.OK;
	}

	private int handleResolve(CliArgs args, CliContext ctx) {
		String conflictId = args.requiredPositional(1, "conflictId");
		String strategy = args.optional("strategy")
				.map(s -> s.toUpperCase(Locale.ROOT))
				.orElse("MARK_RESOLVED");

		JsonNode result = ctx.apiClient().readTree(ctx.apiClient().postJson(
				"/api/conflicts/" + conflictId + "/resolve",
				Map.of("strategy", strategy)
		));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(result);
			return CliExitCodes.OK;
		}

		ctx.output().info("Resolved conflict " + conflictId + " using strategy " + strategy);
		return CliExitCodes.OK;
	}

}

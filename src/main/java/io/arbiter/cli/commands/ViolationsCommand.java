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
 * Inspects, dismisses, or rolls back policy firewall violations ({@code list}, {@code dismiss}, {@code rollback}).
 */
public final class ViolationsCommand implements CliCommand {

	@Override
	public String name() {
		return "violations";
	}

	@Override
	public String description() {
		return "List, dismiss, or rollback policy and secret firewall violations";
	}

	@Override
	public String usage() {
		return """
				arbiter violations list [--repo <path>] [--agent <agentId>] [--status OPEN|DISMISSED|RESOLVED]
				  arbiter violations dismiss <violationId> [--reason <text>]
				  arbiter violations rollback <violationId>""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "list" -> handleList(args, ctx);
			case "dismiss" -> handleResolve(args, ctx, "DISMISS", "Dismissed policy violation");
			case "rollback" -> handleResolve(args, ctx, "ROLLBACK_FILE", "Rolled back violating file for");
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown violations subcommand '" + sub + "'. Expected: list, dismiss, rollback"
			);
		};
	}

	private int handleList(CliArgs args, CliContext ctx) {
		String repoFilter = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		Map<String, String> params = new LinkedHashMap<>();
		args.optional("status").ifPresent(s -> params.put("status", s.toUpperCase(Locale.ROOT)));
		args.optional("agent").ifPresent(a -> params.put("agentId", a));

		String url = ArbiterApiClient.withQuery("/api/violations", params);
		JsonNode raw = ctx.apiClient().readTree(ctx.apiClient().get(url));

		List<JsonNode> filtered = new ArrayList<>();
		for (JsonNode v : raw) {
			if (CliSupport.repoMatches(v.path("repoPath").asText(), repoFilter)) {
				filtered.add(v);
			}
		}

		if (ctx.jsonOutput()) {
			ctx.output().printJson(filtered);
			return CliExitCodes.OK;
		}

		if (filtered.isEmpty()) {
			ctx.output().info("No matching policy violations found.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(filtered.size());
		for (JsonNode v : filtered) {
			rows.add(List.of(
					v.path("violationId").asText("-"),
					v.path("agentId").asText("-"),
					v.path("ruleType").asText("-"),
					ctx.output().badge(v.path("action").asText("-")),
					ctx.output().badge(v.path("status").asText("-")),
					CliOutput.truncate(v.path("filePath").asText("-"), 28),
					CliOutput.truncate(v.path("detail").asText("-"), 48)
			));
		}
		ctx.output().table(
				List.of("VIOLATION ID", "AGENT", "RULE", "ACTION", "STATUS", "FILE", "DETAIL"),
				rows
		);
		return CliExitCodes.OK;
	}

	private int handleResolve(CliArgs args, CliContext ctx, String action, String label) {
		String violationId = args.requiredPositional(1, "violationId");
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("action", action);
		args.optional("reason").ifPresent(r -> body.put("reason", r));

		JsonNode result = ctx.apiClient().readTree(ctx.apiClient().postJson(
				"/api/violations/" + violationId + "/resolve",
				body
		));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(result);
			return CliExitCodes.OK;
		}
		ctx.output().info(label + " " + violationId);
		return CliExitCodes.OK;
	}

}

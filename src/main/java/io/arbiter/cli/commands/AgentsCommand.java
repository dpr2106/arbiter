package io.arbiter.cli.commands;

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
 * Manages isolated agent worktrees and Virtual Thread lanes ({@code list}, {@code create},
 * {@code freeze}, {@code resume}, {@code complete}, {@code delete}).
 */
public final class AgentsCommand implements CliCommand {

	@Override
	public String name() {
		return "agents";
	}

	@Override
	public String description() {
		return "List, create, freeze, resume, complete, or delete agent worktrees";
	}

	@Override
	public String usage() {
		return """
				arbiter agents list [--repo <path>]
				  arbiter agents create --id <agentId> --repo <path> [--base <baseBranch>]
				  arbiter agents freeze <agentId> [--reason <text>]
				  arbiter agents resume <agentId>
				  arbiter agents complete <agentId>
				  arbiter agents delete <agentId>""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "list" -> handleList(args, ctx);
			case "create" -> handleCreate(args, ctx);
			case "freeze" -> handleFreeze(args, ctx);
			case "resume" -> handleSimpleTransition(args, ctx, "resume", "Resumed agent");
			case "complete" -> handleSimpleTransition(args, ctx, "complete", "Completed agent");
			case "delete" -> handleDelete(args, ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown agents subcommand '" + sub + "'. Expected: list, create, freeze, resume, complete, delete"
			);
		};
	}

	private int handleList(CliArgs args, CliContext ctx) {
		String repoFilter = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		JsonNode raw = ctx.apiClient().readTree(ctx.apiClient().get("/api/agents"));

		List<JsonNode> filtered = new ArrayList<>();
		for (JsonNode node : raw) {
			if (CliSupport.repoMatches(node.path("repoPath").asText(), repoFilter)) {
				filtered.add(node);
			}
		}

		if (ctx.jsonOutput()) {
			ctx.output().printJson(filtered);
			return CliExitCodes.OK;
		}

		if (filtered.isEmpty()) {
			ctx.output().info("No registered agents found.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(filtered.size());
		for (JsonNode a : filtered) {
			rows.add(List.of(
					a.path("agentId").asText("-"),
					ctx.output().badge(a.path("status").asText("-")),
					a.path("branchName").asText("-"),
					CliOutput.truncate(a.path("worktreePath").asText("-"), 48),
					a.path("createdAt").asText("-")
			));
		}
		ctx.output().table(List.of("AGENT ID", "STATUS", "BRANCH", "WORKTREE", "CREATED AT"), rows);
		return CliExitCodes.OK;
	}

	private int handleCreate(CliArgs args, CliContext ctx) {
		String agentId = args.required("id");
		String repoPath = CliSupport.resolveExistingDir(java.util.Optional.of(args.required("repo"))).toString();
		String baseRef = args.optional("base").or(() -> args.optional("branch")).orElse(null);

		Map<String, Object> body = new LinkedHashMap<>();
		body.put("agentId", agentId);
		body.put("repoPath", repoPath);
		if (baseRef != null) {
			body.put("baseRef", baseRef);
		}

		JsonNode created = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/agents", body));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(created);
			return CliExitCodes.OK;
		}

		ctx.output().section("Created Agent Worktree");
		ctx.output().kv("Agent ID", created.path("agentId").asText());
		ctx.output().kv("Status", ctx.output().badge(created.path("status").asText()));
		ctx.output().kv("Branch", created.path("branchName").asText());
		ctx.output().kv("Worktree Path", created.path("worktreePath").asText());
		return CliExitCodes.OK;
	}

	private int handleFreeze(CliArgs args, CliContext ctx) {
		String agentId = args.requiredPositional(1, "agentId");
		Map<String, Object> body = new LinkedHashMap<>();
		args.optional("reason").ifPresent(r -> body.put("reason", r));

		JsonNode updated = ctx.apiClient().readTree(
				ctx.apiClient().postJson("/api/agents/" + agentId + "/freeze", body)
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(updated);
			return CliExitCodes.OK;
		}
		ctx.output().info("Froze agent " + updated.path("agentId").asText()
				+ " " + ctx.output().badge(updated.path("status").asText()));
		return CliExitCodes.OK;
	}

	private int handleSimpleTransition(CliArgs args, CliContext ctx, String action, String label) {
		String agentId = args.requiredPositional(1, "agentId");
		JsonNode updated = ctx.apiClient().readTree(
				ctx.apiClient().postJson("/api/agents/" + agentId + "/" + action, Map.of())
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(updated);
			return CliExitCodes.OK;
		}
		ctx.output().info(label + " " + updated.path("agentId").asText()
				+ " " + ctx.output().badge(updated.path("status").asText()));
		return CliExitCodes.OK;
	}

	private int handleDelete(CliArgs args, CliContext ctx) {
		String agentId = args.requiredPositional(1, "agentId");
		ctx.apiClient().requireSuccess(ctx.apiClient().delete("/api/agents/" + agentId));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(Map.of("deleted", true, "agentId", agentId));
			return CliExitCodes.OK;
		}
		ctx.output().info("Deleted agent worktree: " + agentId);
		return CliExitCodes.OK;
	}

}

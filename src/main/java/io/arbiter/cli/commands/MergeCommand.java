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
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * CLI interface to Arbiter's speculative merge queue, zero-mutation {@code git merge-tree}
 * preflight checks, and O(log N) bisection run history.
 */
public final class MergeCommand implements CliCommand {

	@Override
	public String name() {
		return "merge";
	}

	@Override
	public String description() {
		return "Inspect, preflight, enqueue, cancel, and run the speculative merge queue";
	}

	@Override
	public String usage() {
		return """
				arbiter merge list [--repo <path>] [--base <branch>]
				  arbiter merge enqueue --repo <path> --agent <agentId> --branch <branch> [--base <baseBranch>]
				  arbiter merge cancel <entryId>
				  arbiter merge preflight --repo <path> --branch <branch> [--base <baseBranch>]
				  arbiter merge run --repo <path> [--base <baseBranch>] [--verify <cmd>]
				  arbiter merge runs [--repo <path>] [--limit <n>]
				  arbiter merge run-detail <runId>""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "list" -> handleList(args, ctx);
			case "enqueue" -> handleEnqueue(args, ctx);
			case "cancel" -> handleCancel(args, ctx);
			case "preflight" -> handlePreflight(args, ctx);
			case "run" -> handleRun(args, ctx);
			case "runs" -> handleRuns(args, ctx);
			case "run-detail" -> handleRunDetail(args, ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown merge subcommand '" + sub + "'. Expected: list, enqueue, cancel, preflight, run, runs, run-detail"
			);
		};
	}

	private int handleList(CliArgs args, CliContext ctx) {
		Map<String, String> params = new LinkedHashMap<>();
		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		if (repoPath != null) {
			params.put("repoPath", repoPath);
		}
		args.optional("base").ifPresent(b -> params.put("baseBranch", b));
		args.optional("status").ifPresent(s -> params.put("status", s.toUpperCase(Locale.ROOT)));

		JsonNode entries = ctx.apiClient().readTree(
				ctx.apiClient().get(ArbiterApiClient.withQuery("/api/merge-queue", params))
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(entries);
			return CliExitCodes.OK;
		}
		if (entries.isEmpty()) {
			ctx.output().info("Merge queue is empty.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(entries.size());
		for (JsonNode e : entries) {
			String blame = e.hasNonNull("blameReason") ? e.path("blameReason").asText() : "-";
			if (e.hasNonNull("interactingAgentId")) {
				blame = "[" + e.path("interactingAgentId").asText() + "] " + blame;
			}
			rows.add(List.of(
					e.path("entryId").asText("-"),
					String.valueOf(e.path("position").asInt()),
					e.path("agentId").asText("-"),
					e.path("branchName").asText("-") + " -> " + e.path("baseBranch").asText("main"),
					ctx.output().badge(e.path("status").asText("-")),
					CliOutput.truncate(blame, 45)
			));
		}
		ctx.output().table(List.of("ENTRY ID", "POS", "AGENT", "BRANCH", "STATUS", "BLAME / DETAIL"), rows);
		return CliExitCodes.OK;
	}

	private int handleEnqueue(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(Optional.of(args.required("repo"))).toString();
		String agentId = args.required("agent");
		String branch = args.required("branch");
		String base = args.optional("base").orElse("main");

		Map<String, Object> body = new LinkedHashMap<>();
		body.put("repoPath", repoPath);
		body.put("agentId", agentId);
		body.put("branchName", branch);
		body.put("baseBranch", base);

		JsonNode entry = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/merge-queue/enqueue", body));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(entry);
			return CliExitCodes.OK;
		}

		ctx.output().section("Enqueued Merge Request");
		ctx.output().kv("Entry ID", entry.path("entryId").asText());
		ctx.output().kv("Agent", entry.path("agentId").asText());
		ctx.output().kv("Branch", entry.path("branchName").asText() + " -> " + entry.path("baseBranch").asText());
		ctx.output().kv("Status", ctx.output().badge(entry.path("status").asText()));
		ctx.output().kv("Position", entry.path("position").asInt());
		return CliExitCodes.OK;
	}

	private int handleCancel(CliArgs args, CliContext ctx) {
		String entryId = args.requiredPositional(1, "entryId");
		JsonNode cancelled = ctx.apiClient().readTree(
				ctx.apiClient().postJson("/api/merge-queue/" + entryId + "/cancel", Map.of())
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(cancelled);
			return CliExitCodes.OK;
		}
		ctx.output().info("Cancelled merge entry " + entryId + " "
				+ ctx.output().badge(cancelled.path("status").asText()));
		return CliExitCodes.OK;
	}

	private int handlePreflight(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(Optional.of(args.required("repo"))).toString();
		String branch = args.required("branch");
		String base = args.optional("base").orElse("main");

		JsonNode res = ctx.apiClient().readTree(ctx.apiClient().postJson(
				"/api/merge-queue/preflight",
				Map.of("repoPath", repoPath, "baseBranch", base, "branchName", branch)
		));
		boolean mergeable = res.path("mergeable").asBoolean();

		if (ctx.jsonOutput()) {
			ctx.output().printJson(res);
			return mergeable ? CliExitCodes.OK : CliExitCodes.ERROR;
		}

		ctx.output().section("Merge Preflight Check");
		ctx.output().kv("Mergeable", ctx.output().badge(mergeable ? "PASS" : "CONFLICT"));
		ctx.output().kv("Branch", branch + " -> " + base);
		ctx.output().kv("Tree OID", res.path("treeOid").asText("-"));
		JsonNode conflicts = res.path("conflictingFiles");
		if (!conflicts.isEmpty()) {
			List<String> files = new ArrayList<>();
			for (JsonNode f : conflicts) {
				files.add(f.asText());
			}
			ctx.output().kv("Conflicting Files", String.join(", ", files));
		}
		return mergeable ? CliExitCodes.OK : CliExitCodes.ERROR;
	}

	private int handleRun(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(Optional.of(args.required("repo"))).toString();
		String base = args.optional("base").orElse("main");
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("repoPath", repoPath);
		body.put("baseBranch", base);
		args.optional("verify").ifPresent(v -> body.put("verifyCommand", v));

		JsonNode run = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/merge-queue/run", body));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(run);
			return CliExitCodes.OK;
		}

		renderRunSummary(run, ctx);

		JsonNode blamed = run.path("blamedAgentIds");
		if (blamed.isArray() && !blamed.isEmpty()) {
			String queueUrl = ArbiterApiClient.withQuery("/api/merge-queue", Map.of("repoPath", repoPath));
			try {
				JsonNode entries = ctx.apiClient().readTree(ctx.apiClient().get(queueUrl));
				for (JsonNode b : blamed) {
					String agentId = b.asText();
					for (JsonNode entry : entries) {
						if (agentId.equals(entry.path("agentId").asText())
								&& entry.hasNonNull("errorTail")
								&& !entry.path("errorTail").asText().isBlank()) {
							ctx.output().section("Failure Tail (" + agentId + " - " + entry.path("status").asText() + ")");
							ctx.output().info(CliOutput.truncate(entry.path("errorTail").asText(), 800));
							break;
						}
					}
				}
			} catch (RuntimeException ignored) {
			}
		}

		return CliExitCodes.OK;
	}

	private int handleRuns(CliArgs args, CliContext ctx) {
		Map<String, String> params = new LinkedHashMap<>();
		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		if (repoPath != null) {
			params.put("repoPath", repoPath);
		}
		args.optionalInt("limit").ifPresent(l -> params.put("limit", String.valueOf(l)));

		JsonNode runs = ctx.apiClient().readTree(
				ctx.apiClient().get(ArbiterApiClient.withQuery("/api/merge-queue/runs", params))
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(runs);
			return CliExitCodes.OK;
		}
		if (runs.isEmpty()) {
			ctx.output().info("No merge runs recorded.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(runs.size());
		for (JsonNode r : runs) {
			rows.add(List.of(
					r.path("runId").asText("-"),
					r.path("baseBranch").asText("-"),
					joinArray(r.path("mergedAgentIds")),
					joinArray(r.path("blamedAgentIds")),
					String.valueOf(r.path("bisectSteps").size()),
					CliOutput.truncate(r.path("summary").asText("-"), 46)
			));
		}
		ctx.output().table(List.of("RUN ID", "BASE", "MERGED", "BLAMED", "STEPS", "SUMMARY"), rows);
		return CliExitCodes.OK;
	}

	private int handleRunDetail(CliArgs args, CliContext ctx) {
		String runId = args.requiredPositional(1, "runId");
		JsonNode run = ctx.apiClient().readTree(ctx.apiClient().get("/api/merge-queue/runs/" + runId));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(run);
			return CliExitCodes.OK;
		}
		renderRunSummary(run, ctx);
		return CliExitCodes.OK;
	}

	private static void renderRunSummary(JsonNode run, CliContext ctx) {
		CliOutput out = ctx.output();
		out.section("Speculative Merge Run: " + run.path("runId").asText("-"));
		out.kv("Base Branch", run.path("baseBranch").asText("-"));
		out.kv("Snapshot Ref", run.path("preMergeSnapshotRef").asText("-"));
		out.kv("Merged Agents", joinArray(run.path("mergedAgentIds")));
		out.kv("Blamed Agents", joinArray(run.path("blamedAgentIds")));
		out.kv("Summary", run.path("summary").asText("-"));

		JsonNode steps = run.path("bisectSteps");
		if (steps.isArray() && !steps.isEmpty()) {
			List<List<String>> rows = new ArrayList<>(steps.size());
			for (JsonNode s : steps) {
				rows.add(List.of(
						String.valueOf(s.path("stepIndex").asInt()),
						joinArray(s.path("candidateAgentIds")),
						out.badge(s.path("outcome").asText("-")),
						s.path("durationMs").asLong() + "ms",
						CliOutput.truncate(s.path("detail").asText("-"), 48)
				));
			}
			out.table(List.of("STEP", "CANDIDATES", "OUTCOME", "DURATION", "DETAIL"), rows);
		}
	}

	private static String joinArray(JsonNode arrayNode) {
		if (!arrayNode.isArray() || arrayNode.isEmpty()) {
			return "-";
		}
		List<String> items = new ArrayList<>(arrayNode.size());
		for (JsonNode item : arrayNode) {
			items.add(item.asText());
		}
		return String.join(", ", items);
	}

}

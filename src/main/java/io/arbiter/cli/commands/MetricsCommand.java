package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.cli.CliOutput;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Displays policy firewall stats, speculative merge queue metrics, and agent scorecards.
 */
public final class MetricsCommand implements CliCommand {

	@Override
	public String name() {
		return "metrics";
	}

	@Override
	public String description() {
		return "Display control-plane telemetry and agent reliability scorecards";
	}

	@Override
	public String usage() {
		return "arbiter metrics [--repo <path>]";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		String url = ArbiterApiClient.withQuery("/api/metrics",
				repoPath == null ? Map.of() : Map.of("repoPath", repoPath));
		JsonNode metrics = ctx.apiClient().readTree(ctx.apiClient().get(url));

		if (ctx.jsonOutput()) {
			ctx.output().printJson(metrics);
			return CliExitCodes.OK;
		}

		CliOutput out = ctx.output();
		out.section("Control-Plane Telemetry");
		out.kv("Generated At", metrics.path("generatedAt").asText("-"));
		out.kv("Repo Scope", metrics.hasNonNull("repoKey") ? metrics.path("repoKey").asText() : "all");
		out.kv("Agents", metrics.path("activeAgents").asInt() + " active, "
				+ metrics.path("frozenAgents").asInt() + " frozen, "
				+ metrics.path("completedAgents").asInt() + " completed");

		JsonNode pm = metrics.path("policyMetrics");
		out.section("Policy & Secret Firewall");
		out.kv("Violations", pm.path("openViolations").asInt() + " open / " + pm.path("totalViolations").asInt() + " total");
		out.kv("Secrets Blocked", pm.path("secretsBlocked").asInt());
		out.kv("Protected Paths", pm.path("protectedPathsBlocked").asInt());
		out.kv("Diff Budgets", pm.path("diffBudgetsBlocked").asInt());
		out.kv("Loop Triggers", pm.path("loopBreakerTriggers").asInt());
		out.kv("Auto-Freezes", pm.path("autoFreezes").asInt());

		JsonNode mq = metrics.path("mergeQueueMetrics");
		out.section("Speculative Merge Queue");
		out.kv("Runs", mq.path("totalRuns").asInt());
		out.kv("Merged Branches", mq.path("totalMergedBranches").asInt());
		out.kv("Blamed Branches", mq.path("totalBlamedBranches").asInt());
		out.kv("Interaction Failures", mq.path("interactionFailuresCaught").asInt());
		out.kv("Bisect Steps", mq.path("totalBisectSteps").asInt());
		out.kv("Queued Now", mq.path("queuedNow").asInt());

		JsonNode scorecards = metrics.path("agentScorecards");
		out.section("Agent Reliability Scorecards");
		if (!scorecards.isArray() || scorecards.isEmpty()) {
			out.info("No agent scorecards recorded.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(scorecards.size());
		for (JsonNode sc : scorecards) {
			rows.add(List.of(
					sc.path("agentId").asText("-"),
					out.badge(sc.path("status").asText("-")),
					String.valueOf(sc.path("reliabilityScore").asDouble()),
					String.valueOf(sc.path("conflictsCount").asInt()),
					String.valueOf(sc.path("openViolationsCount").asInt()),
					String.valueOf(sc.path("mergesSucceeded").asInt()),
					String.valueOf(sc.path("mergesBlamed").asInt()),
					String.valueOf(sc.path("interactionFailures").asInt())
			));
		}
		out.table(
				List.of("AGENT ID", "STATUS", "RELIABILITY", "CONFLICTS", "OPEN VIOL", "MERGED", "BLAMED", "INTERACT"),
				rows
		);
		return CliExitCodes.OK;
	}

}

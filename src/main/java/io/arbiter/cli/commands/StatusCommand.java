package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.cli.CliOutput;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Displays a one-screen control-plane health, telemetry, merge queue, and audit chain summary.
 */
public final class StatusCommand implements CliCommand {

	@Override
	public String name() {
		return "status";
	}

	@Override
	public String description() {
		return "Show Arbiter daemon health, metrics, and audit integrity summary";
	}

	@Override
	public String usage() {
		return "arbiter status [--repo <path>]";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String repoFilter = CliSupport.resolveOptionalRepoPath(args.optional("repo"));

		JsonNode health = ctx.apiClient().readTree(ctx.apiClient().get("/api/health"));
		String metricsPath = ArbiterApiClient.withQuery("/api/metrics",
				repoFilter == null ? Map.of() : Map.of("repoPath", repoFilter));
		JsonNode metrics = ctx.apiClient().readTree(ctx.apiClient().get(metricsPath));
		JsonNode auditVerify = ctx.apiClient().readTree(ctx.apiClient().get("/api/audit/verify"));

		if (ctx.jsonOutput()) {
			Map<String, Object> combined = new LinkedHashMap<>();
			combined.put("health", health);
			combined.put("metrics", metrics);
			combined.put("auditVerification", auditVerify);
			ctx.output().printJson(combined);
			return CliExitCodes.OK;
		}

		CliOutput out = ctx.output();
		out.section("Arbiter Control-Plane Status");
		out.kv("Daemon", out.badge(health.path("status").asText("UNKNOWN"))
				+ " @ " + ctx.daemonUrl());
		out.kv("Runtime", "Java " + health.path("javaVersion").asText("-")
				+ " (virtualThread=" + health.path("virtualThread").asBoolean() + ")");
		if (repoFilter != null) {
			out.kv("Repo Scope", repoFilter);
		}
		out.kv("Agents", metrics.path("activeAgents").asInt() + " active, "
				+ metrics.path("frozenAgents").asInt() + " frozen, "
				+ metrics.path("completedAgents").asInt() + " completed");
		out.kv("Open Conflicts", metrics.path("openLineConflicts").asInt() + " line hunk, "
				+ metrics.path("openSemanticConflicts").asInt() + " semantic");

		JsonNode pm = metrics.path("policyMetrics");
		out.kv("Policy Firewall", pm.path("openViolations").asInt() + " open / "
				+ pm.path("totalViolations").asInt() + " total (secretsBlocked="
				+ pm.path("secretsBlocked").asInt() + ", autoFreezes=" + pm.path("autoFreezes").asInt() + ")");

		JsonNode mq = metrics.path("mergeQueueMetrics");
		out.kv("Merge Queue", mq.path("queuedNow").asInt() + " queued, "
				+ mq.path("totalRuns").asInt() + " runs (merged="
				+ mq.path("totalMergedBranches").asInt() + ", blamed=" + mq.path("totalBlamedBranches").asInt() + ")");

		boolean valid = auditVerify.path("valid").asBoolean();
		String verdict = valid ? "VALID" : "TAMPERED";
		out.kv("Audit Chain", out.badge(verdict) + " (" + auditVerify.path("verifiedEntries").asLong()
				+ "/" + auditVerify.path("totalEntries").asLong() + ", head="
				+ CliOutput.truncate(auditVerify.path("headHash").asText("-"), 15) + ")");
		return CliExitCodes.OK;
	}

}

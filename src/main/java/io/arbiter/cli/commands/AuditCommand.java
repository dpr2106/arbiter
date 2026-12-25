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
 * Queries and cryptographically verifies Arbiter's SHA-256 hash-chained {@code audit_ledger}.
 */
public final class AuditCommand implements CliCommand {

	@Override
	public String name() {
		return "audit";
	}

	@Override
	public String description() {
		return "Query tamper-evident audit receipts or verify the SHA-256 hash chain";
	}

	@Override
	public String usage() {
		return """
				arbiter audit list [--repo <path>] [--agent <agentId>] [--action <ACTION>] [--limit <n>]
				  arbiter audit verify""";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "list" -> handleList(args, ctx);
			case "verify" -> handleVerify(ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown audit subcommand '" + sub + "'. Expected: list, verify"
			);
		};
	}

	private int handleList(CliArgs args, CliContext ctx) {
		Map<String, String> params = new LinkedHashMap<>();
		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		if (repoPath != null) {
			params.put("repoPath", repoPath);
		}
		args.optional("agent").ifPresent(a -> params.put("agentId", a));
		args.optional("action").ifPresent(a -> params.put("action", a.toUpperCase(Locale.ROOT)));
		args.optionalInt("limit").ifPresent(l -> params.put("limit", String.valueOf(l)));

		JsonNode entries = ctx.apiClient().readTree(
				ctx.apiClient().get(ArbiterApiClient.withQuery("/api/audit", params))
		);
		if (ctx.jsonOutput()) {
			ctx.output().printJson(entries);
			return CliExitCodes.OK;
		}
		if (entries.isEmpty()) {
			ctx.output().info("No matching audit ledger entries found.");
			return CliExitCodes.OK;
		}

		List<List<String>> rows = new ArrayList<>(entries.size());
		for (JsonNode e : entries) {
			rows.add(List.of(
					String.valueOf(e.path("seqId").asLong()),
					e.path("timestamp").asText("-"),
					e.path("action").asText("-"),
					e.path("agentId").asText("-"),
					ctx.output().badge(e.path("outcome").asText("-")),
					CliOutput.truncate(e.path("resourceRef").asText("-"), 30),
					CliOutput.truncate(e.path("entryHash").asText("-"), 15)
			));
		}
		ctx.output().table(
				List.of("SEQ", "TIMESTAMP", "ACTION", "AGENT", "OUTCOME", "RESOURCE", "HASH"),
				rows
		);
		return CliExitCodes.OK;
	}

	private int handleVerify(CliContext ctx) {
		JsonNode verify = ctx.apiClient().readTree(ctx.apiClient().get("/api/audit/verify"));
		boolean valid = verify.path("valid").asBoolean();

		if (ctx.jsonOutput()) {
			ctx.output().printJson(verify);
			return valid ? CliExitCodes.OK : CliExitCodes.ERROR;
		}

		CliOutput out = ctx.output();
		out.section("Audit Chain Verification");
		out.kv("Integrity Verdict", out.badge(valid ? "VALID" : "TAMPERED"));
		out.kv("Verified Entries", verify.path("verifiedEntries").asLong() + " / " + verify.path("totalEntries").asLong());
		out.kv("Head Hash", verify.path("headHash").asText("-"));
		if (!valid) {
			out.kv("First Broken Seq", verify.path("firstBrokenSeqId").asText("-"));
			out.kv("Failure Reason", verify.path("failureReason").asText("-"));
		}
		return valid ? CliExitCodes.OK : CliExitCodes.ERROR;
	}

}

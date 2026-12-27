package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.ArbiterCli;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.policy.SecretFirewall;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Exports Markdown or JSON post-mortem incident reports and Pull Request verification packets
 * to stdout or atomically to {@code --out}.
 */
public final class ReportCommand implements ArbiterCli.FlagAwareCommand {

	@Override
	public String name() {
		return "report";
	}

	@Override
	public String description() {
		return "Export Markdown/JSON incident reports or Pull Request verification packets (--pr)";
	}

	@Override
	public String usage() {
		return "arbiter report [--repo <path>] [--pr] [--format markdown|json] [--limit <n>] [--out <filePath>]";
	}

	@Override
	public Set<String> booleanFlags() {
		return Set.of("pr");
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) throws IOException {
		String format = args.optional("format")
				.map(f -> f.toLowerCase(Locale.ROOT))
				.orElse(ctx.jsonOutput() ? "json" : "markdown");

		if (!"markdown".equals(format) && !"md".equals(format) && !"json".equals(format)) {
			throw new CliException(
					CliExitCodes.USAGE,
					"Invalid report format '" + format + "'. Expected: markdown or json"
			);
		}

		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		if (args.hasFlag("pr")) {
			return exportPrPacket(args, ctx, repoPath, format);
		}

		Map<String, String> params = new LinkedHashMap<>();
		if (repoPath != null) {
			params.put("repoPath", repoPath);
		}
		params.put("format", format);
		args.optionalInt("limit").ifPresent(l -> params.put("limit", String.valueOf(l)));

		String url = ArbiterApiClient.withQuery("/api/reports/incident", params);
		ArbiterApiClient.ApiResponse response = ctx.apiClient().get(url);
		String body = ctx.apiClient().requireSuccess(response);
		String safeBody = SecretFirewall.redactText(body);

		return deliverReportOutput(args, ctx, format, safeBody, "incident report");
	}

	private int exportPrPacket(
			CliArgs args,
			CliContext ctx,
			String repoPath,
			String format
	) throws IOException {
		String metricsPath = ArbiterApiClient.withQuery(
				"/api/metrics",
				repoPath == null ? Map.of() : Map.of("repoPath", repoPath)
		);
		JsonNode metrics = ctx.apiClient().readTree(ctx.apiClient().get(metricsPath));
		JsonNode auditVerify = ctx.apiClient().readTree(ctx.apiClient().get("/api/audit/verify"));

		if ("json".equals(format) || ctx.jsonOutput()) {
			Map<String, Object> packet = new LinkedHashMap<>();
			packet.put("packetType", "pr_verification");
			if (repoPath != null) {
				packet.put("repoPath", repoPath);
			}
			packet.put("metrics", metrics);
			packet.put("auditVerification", auditVerify);
			String json = ctx.objectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(packet);
			return deliverReportOutput(args, ctx, "json", SecretFirewall.redactText(json), "PR packet");
		}

		JsonNode pm = metrics.path("policyMetrics");
		JsonNode mq = metrics.path("mergeQueueMetrics");
		int openConflicts = metrics.path("openLineConflicts").asInt() + metrics.path("openSemanticConflicts").asInt();
		int openViolations = pm.path("openViolations").asInt();
		boolean auditValid = auditVerify.path("valid").asBoolean();
		String verdict = (openConflicts == 0 && openViolations == 0 && auditValid) ? "CLEAN" : "ATTENTION REQUIRED";

		StringBuilder md = new StringBuilder();
		md.append("## Arbiter Multi-Agent Verification Packet — **").append(verdict).append("**\n\n");
		if (repoPath != null) {
			md.append("- **Repository:** `").append(repoPath).append("`\n");
		}
		md.append("- **Agents:** ")
				.append(metrics.path("activeAgents").asInt()).append(" active · ")
				.append(metrics.path("frozenAgents").asInt()).append(" frozen · ")
				.append(metrics.path("completedAgents").asInt()).append(" completed\n");
		md.append("- **Conflict Engine:** ")
				.append(metrics.path("openLineConflicts").asInt()).append(" open line-hunk · ")
				.append(metrics.path("openSemanticConflicts").asInt()).append(" open semantic\n");
		md.append("- **Policy & Secret Firewall:** ")
				.append(openViolations).append(" open / ")
				.append(pm.path("totalViolations").asInt()).append(" total (secretsBlocked=")
				.append(pm.path("secretsBlocked").asInt()).append(", autoFreezes=")
				.append(pm.path("autoFreezes").asInt()).append(")\n");
		md.append("- **Speculative Merge Queue:** ")
				.append(mq.path("totalRuns").asInt()).append(" runs (merged=")
				.append(mq.path("branchesMerged").asInt()).append(", blamed=")
				.append(mq.path("culpritsBlamed").asInt()).append(")\n");
		md.append("- **SHA-256 Audit Ledger:** ")
				.append(auditValid ? "`VALID`" : "`TAMPERED`").append(" (")
				.append(auditVerify.path("verifiedEntries").asLong()).append("/")
				.append(auditVerify.path("totalEntries").asLong()).append(", head `")
				.append(auditVerify.path("headHash").asText("-")).append("`)\n");

		return deliverReportOutput(args, ctx, format, SecretFirewall.redactText(md.toString()), "PR packet");
	}

	private int deliverReportOutput(
			CliArgs args,
			CliContext ctx,
			String format,
			String safeBody,
			String label
	) throws IOException {
		if (args.optional("out").isPresent()) {
			Path outPath = Path.of(args.optional("out").get()).toAbsolutePath().normalize();
			writeAtomically(outPath, safeBody);
			if (ctx.jsonOutput()) {
				ctx.output().printJson(Map.of(
						"exported", true,
						"format", format,
						"path", outPath.toString()
				));
			} else {
				ctx.output().info("Exported " + format + " " + label + " to: " + outPath);
			}
			return CliExitCodes.OK;
		}

		if ("json".equals(format) || ctx.jsonOutput()) {
			ctx.output().printRawJson(safeBody);
		} else {
			ctx.out().print(safeBody);
			if (!safeBody.endsWith("\n")) {
				ctx.out().println();
			}
		}
		return CliExitCodes.OK;
	}

	private static void writeAtomically(Path target, String content) throws IOException {
		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path temp = Files.createTempFile(
				parent != null ? parent : Path.of(".").toAbsolutePath(),
				"arbiter-report-",
				".tmp"
		);
		try {
			Files.writeString(temp, content, StandardCharsets.UTF_8);
			try {
				Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException ex) {
				Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
	}

}

package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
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

/**
 * Exports Markdown or JSON post-mortem incident reports to stdout or atomically to {@code --out}.
 */
public final class ReportCommand implements CliCommand {

	@Override
	public String name() {
		return "report";
	}

	@Override
	public String description() {
		return "Export Markdown or JSON post-mortem incident reports";
	}

	@Override
	public String usage() {
		return "arbiter report [--repo <path>] [--format markdown|json] [--limit <n>] [--out <filePath>]";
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

		Map<String, String> params = new LinkedHashMap<>();
		String repoPath = CliSupport.resolveOptionalRepoPath(args.optional("repo"));
		if (repoPath != null) {
			params.put("repoPath", repoPath);
		}
		params.put("format", format);
		args.optionalInt("limit").ifPresent(l -> params.put("limit", String.valueOf(l)));

		String url = ArbiterApiClient.withQuery("/api/reports/incident", params);
		ArbiterApiClient.ApiResponse response = ctx.apiClient().get(url);
		String body = ctx.apiClient().requireSuccess(response);
		String safeBody = SecretFirewall.redactText(body);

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
				ctx.output().info("Exported " + format + " incident report to: " + outPath);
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

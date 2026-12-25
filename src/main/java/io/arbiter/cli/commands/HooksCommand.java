package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.ArbiterCli;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Installs, uninstalls, or inspects worktree-safe Arbiter Git hooks ({@code pre-commit}, {@code pre-push}).
 */
public final class HooksCommand implements ArbiterCli.FlagAwareCommand {

	@Override
	public String name() {
		return "hooks";
	}

	@Override
	public String description() {
		return "Install, uninstall, or check Arbiter Git hooks status";
	}

	@Override
	public String usage() {
		return """
				arbiter hooks install [--repo <path>] [--daemon-url <url>] [--fail-open]
				  arbiter hooks uninstall [--repo <path>]
				  arbiter hooks status [--repo <path>]""";
	}

	@Override
	public Set<String> booleanFlags() {
		return Set.of("fail-open");
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		String sub = args.requiredPositional(0, "subcommand").toLowerCase(Locale.ROOT);
		return switch (sub) {
			case "install" -> handleInstall(args, ctx);
			case "uninstall" -> handleUninstall(args, ctx);
			case "status" -> handleStatus(args, ctx);
			default -> throw new CliException(
					CliExitCodes.USAGE,
					"Unknown hooks subcommand '" + sub + "'. Expected: install, uninstall, status"
			);
		};
	}

	private int handleInstall(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(args.optional("repo")).toString();
		String daemonUrl = args.optional("daemon-url").orElse(ctx.daemonUrl());
		boolean failOpen = args.hasFlag("fail-open");

		Map<String, Object> body = new LinkedHashMap<>();
		body.put("repoPath", repoPath);
		body.put("daemonUrl", daemonUrl);
		body.put("failOpen", failOpen);

		JsonNode res = ctx.apiClient().readTree(ctx.apiClient().postJson("/api/hooks/install", body));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(res);
			return CliExitCodes.OK;
		}
		ctx.output().section("Installed Arbiter Git Hooks");
		ctx.output().kv("Repo", res.path("repoPath").asText("-"));
		ctx.output().kv("Hooks Dir", res.path("hooksDir").asText("-"));
		ctx.output().kv("Daemon URL", res.path("daemonUrl").asText("-"));
		ctx.output().kv("Fail Open", res.path("failOpen").asBoolean());
		renderHooksTable(res.path("hooks"), ctx);
		return CliExitCodes.OK;
	}

	private int handleUninstall(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(args.optional("repo")).toString();
		JsonNode res = ctx.apiClient().readTree(ctx.apiClient().postJson(
				"/api/hooks/uninstall",
				Map.of("repoPath", repoPath)
		));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(res);
			return CliExitCodes.OK;
		}
		ctx.output().info("Uninstalled Arbiter hooks from: " + res.path("hooksDir").asText("-"));
		return CliExitCodes.OK;
	}

	private int handleStatus(CliArgs args, CliContext ctx) {
		String repoPath = CliSupport.resolveExistingDir(args.optional("repo")).toString();
		String url = ArbiterApiClient.withQuery("/api/hooks/status", Map.of("repoPath", repoPath));
		JsonNode res = ctx.apiClient().readTree(ctx.apiClient().get(url));
		if (ctx.jsonOutput()) {
			ctx.output().printJson(res);
			return CliExitCodes.OK;
		}
		ctx.output().section("Git Hooks Status");
		ctx.output().kv("Repo", res.path("repoPath").asText("-"));
		ctx.output().kv("Hooks Dir", res.path("hooksDir").asText("-"));
		ctx.output().kv("Daemon URL", res.path("configuredDaemonUrl").asText("-"));
		renderHooksTable(res.path("hooks"), ctx);
		return CliExitCodes.OK;
	}

	private void renderHooksTable(JsonNode hooksArray, CliContext ctx) {
		List<List<String>> rows = new ArrayList<>();
		for (JsonNode h : hooksArray) {
			rows.add(List.of(
					h.path("hook").asText("-"),
					String.valueOf(h.path("installed").asBoolean()),
					String.valueOf(h.path("managedByArbiter").asBoolean()),
					String.valueOf(h.path("hasBackup").asBoolean()),
					h.path("daemonUrl").asText("-")
			));
		}
		if (!rows.isEmpty()) {
			ctx.output().table(List.of("HOOK", "INSTALLED", "ARBITER MANAGED", "BACKUP", "DAEMON URL"), rows);
		}
	}

}

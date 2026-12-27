package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterCli;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.cli.DaemonUnreachableException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Cleanly removes Arbiter AI tool-hook / MCP configurations and Git hooks from a repository
 * while leaving user-owned settings untouched.
 */
public final class UninstallCommand implements ArbiterCli.FlagAwareCommand {

	@Override
	public String name() {
		return "uninstall";
	}

	@Override
	public String description() {
		return "Remove Arbiter AI coding-tool hooks, MCP configs, and Git hooks from a repo";
	}

	@Override
	public String usage() {
		return "arbiter uninstall [--repo <path>] [--hooks] [--tools]";
	}

	@Override
	public Set<String> booleanFlags() {
		return Set.of("hooks", "tools");
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) throws IOException {
		Path repoDir = CliSupport.resolveExistingDir(args.optional("repo"));
		boolean explicitHooks = args.hasFlag("hooks");
		boolean explicitTools = args.hasFlag("tools");
		boolean uninstallHooks = explicitHooks || !explicitTools;
		boolean uninstallTools = explicitTools || !explicitHooks;

		List<String> cleanedToolFiles = uninstallTools
				? ToolConfigManager.uninstall(repoDir, Set.of("claude", "codex", "mcp", "cursor"))
				: List.of();

		JsonNode hookUninstallResult = null;
		String hookWarning = null;
		if (uninstallHooks) {
			try {
				hookUninstallResult = ctx.apiClient().readTree(ctx.apiClient().postJson(
						"/api/hooks/uninstall",
						Map.of("repoPath", repoDir.toString())
				));
			} catch (DaemonUnreachableException ex) {
				if (explicitHooks) {
					throw ex;
				}
				hookWarning = "Daemon unreachable; skipped Git hook uninstall (re-run with `--hooks` while daemon is running).";
			}
		}

		if (ctx.jsonOutput()) {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("uninstalled", true);
			out.put("repoPath", repoDir.toString());
			out.put("cleanedToolFiles", cleanedToolFiles);
			if (hookUninstallResult != null) {
				out.put("hooks", hookUninstallResult);
			}
			if (hookWarning != null) {
				out.put("warning", hookWarning);
			}
			ctx.output().printJson(out);
			return CliExitCodes.OK;
		}

		ctx.output().section("Uninstalled Arbiter Integrations");
		ctx.output().kv("Repo", repoDir.toString());
		ctx.output().kv("AI Tool Files", cleanedToolFiles.isEmpty() ? "(none found)" : String.join(", ", cleanedToolFiles));
		if (hookUninstallResult != null) {
			ctx.output().kv("Git Hooks Dir", hookUninstallResult.path("hooksDir").asText("-"));
		}
		if (hookWarning != null) {
			ctx.output().info(ctx.output().badge("WARN") + " " + hookWarning);
		}
		return CliExitCodes.OK;
	}

}

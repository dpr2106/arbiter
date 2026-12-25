package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterCli;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Scaffolds a documented starter {@code arbiter.yml} policy config in a repository and
 * optionally installs Arbiter Git hooks via the running daemon.
 */
public final class InitCommand implements ArbiterCli.FlagAwareCommand {

	private static final String STARTER_POLICY_YAML = """
			# Arbiter Workspace Policy & Speculative Merge Queue Configuration
			protectedPaths:
			  - .env
			  - .env.*
			  - arbiter.yml
			  - .arbiter.yml
			  - "**/*.pem"
			  - "**/*.key"
			  - "**/id_rsa*"
			  - pom.xml
			  - "**/migrations/**"
			protectedPathAction: FREEZE

			diffBudget:
			  maxFilesPerAgent: 25
			  maxChangedLinesPerAgent: 800
			  maxChangedLinesPerFile: 400
			  action: FREEZE

			secretFirewall:
			  enabled: true
			  minEntropyThreshold: 4.2
			  minSecretTokenLength: 20
			  action: FREEZE

			loopBreaker:
			  enabled: true
			  windowSeconds: 120
			  maxOscillations: 2
			  maxRapidEditsSameFile: 8
			  action: FREEZE

			mergeQueue:
			  verifyCommand: "mvnw.cmd test"
			  verifyTimeoutSeconds: 120
			  maxBatchSize: 8
			  requireCleanPolicies: true
			""";

	@Override
	public String name() {
		return "init";
	}

	@Override
	public String description() {
		return "Scaffold starter arbiter.yml policy file and optionally install Git hooks";
	}

	@Override
	public String usage() {
		return "arbiter init [--repo <path>] [--install-hooks] [--force]";
	}

	@Override
	public Set<String> booleanFlags() {
		return Set.of("install-hooks", "force");
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) throws IOException {
		Path repoDir = CliSupport.resolveExistingDir(args.optional("repo"));
		Path policyFile = repoDir.resolve("arbiter.yml");
		boolean force = args.hasFlag("force");

		if (Files.exists(policyFile) && !force) {
			throw new CliException(
					CliExitCodes.ERROR,
					"arbiter.yml already exists at " + policyFile + " (re-run with --force to overwrite)"
			);
		}

		Files.writeString(policyFile, STARTER_POLICY_YAML, StandardCharsets.UTF_8);

		JsonNode hookInstallResult = null;
		if (args.hasFlag("install-hooks")) {
			hookInstallResult = ctx.apiClient().readTree(ctx.apiClient().postJson(
					"/api/hooks/install",
					Map.of("repoPath", repoDir.toString(), "daemonUrl", ctx.daemonUrl())
			));
		}

		if (ctx.jsonOutput()) {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("initialized", true);
			out.put("repoPath", repoDir.toString());
			out.put("policyPath", policyFile.toString());
			if (hookInstallResult != null) {
				out.put("hooks", hookInstallResult);
			}
			ctx.output().printJson(out);
			return CliExitCodes.OK;
		}

		ctx.output().info("Initialized starter policy file: " + policyFile);
		if (hookInstallResult != null) {
			ctx.output().info("Installed Git hooks in: " + hookInstallResult.path("hooksDir").asText("-"));
		}
		return CliExitCodes.OK;
	}

}

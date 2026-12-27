package io.arbiter.cli.commands;

import io.arbiter.cli.ArbiterApiClient;
import io.arbiter.cli.CliArgs;
import io.arbiter.cli.CliCommand;
import io.arbiter.cli.CliContext;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.cli.CliOutput;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Runs a complete non-aborting local environment and control-plane diagnostic checklist
 * covering Java runtime, Git {@code merge-tree}, daemon health, audit chain integrity,
 * repository configuration, and Git hooks.
 */
public final class DoctorCommand implements CliCommand {

	private static final Pattern GIT_VERSION_PATTERN = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");

	public record DiagnosticCheck(String name, String status, String detail) {
	}

	@Override
	public String name() {
		return "doctor";
	}

	@Override
	public String description() {
		return "Run environment, Git, daemon, hooks, and audit integrity diagnostics";
	}

	@Override
	public String usage() {
		return "arbiter doctor [--repo <path>]";
	}

	@Override
	public int execute(CliArgs args, CliContext ctx) {
		List<DiagnosticCheck> checks = new ArrayList<>();

		// 1. Java Runtime
		checks.add(checkJavaRuntime());

		// 2. Git & merge-tree --write-tree support
		checks.add(checkGitVersion());

		// 3. Daemon Health
		boolean daemonReachable = checkDaemonHealth(ctx, checks);

		// 4. Audit Chain Integrity
		checkAuditChain(ctx, daemonReachable, checks);

		// 5. Repository & Hooks
		checkRepoAndHooks(args, ctx, daemonReachable, checks);

		boolean anyFail = checks.stream().anyMatch(c -> "FAIL".equals(c.status()));
		boolean anyWarn = checks.stream().anyMatch(c -> "WARN".equals(c.status()));
		String overallStatus = anyFail ? "FAIL" : (anyWarn ? "WARN" : "PASS");

		if (ctx.jsonOutput()) {
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("overallStatus", overallStatus);
			payload.put("checks", checks);
			ctx.output().printJson(payload);
			return anyFail ? CliExitCodes.ERROR : CliExitCodes.OK;
		}

		ctx.output().section("Arbiter Diagnostics (" + ctx.output().badge(overallStatus) + ")");
		List<List<String>> rows = new ArrayList<>(checks.size());
		for (DiagnosticCheck c : checks) {
			rows.add(List.of(c.name(), ctx.output().badge(c.status()), c.detail()));
		}
		ctx.output().table(List.of("CHECK", "STATUS", "DETAIL"), rows);
		return anyFail ? CliExitCodes.ERROR : CliExitCodes.OK;
	}

	private static DiagnosticCheck checkJavaRuntime() {
		Runtime.Version version = Runtime.version();
		int feature = version.feature();
		if (feature >= 25) {
			return new DiagnosticCheck("Java Runtime", "PASS", "Java " + version + " (virtual threads ready)");
		}
		return new DiagnosticCheck(
				"Java Runtime",
				"WARN",
				"Java " + version + " detected; JDK 25+ recommended for virtual threads"
		);
	}

	private static DiagnosticCheck checkGitVersion() {
		ProcessResult res = runShortCommand(Path.of(".").toAbsolutePath().normalize(), List.of("git", "--version"));
		if (res.exitCode() != 0 || res.output().isBlank()) {
			return new DiagnosticCheck(
					"Git & merge-tree",
					"FAIL",
					"Git CLI unavailable or failed: " + res.output()
			);
		}
		String versionLine = res.output().lines().findFirst().orElse(res.output()).trim();
		Matcher m = GIT_VERSION_PATTERN.matcher(versionLine);
		if (!m.find()) {
			return new DiagnosticCheck("Git & merge-tree", "WARN", versionLine + " (unrecognized version format)");
		}
		int major = Integer.parseInt(m.group(1));
		int minor = Integer.parseInt(m.group(2));
		boolean supportsWriteTree = (major > 2) || (major == 2 && minor >= 38);
		if (supportsWriteTree) {
			return new DiagnosticCheck(
					"Git & merge-tree",
					"PASS",
					versionLine + " (supports merge-tree --write-tree)"
			);
		}
		return new DiagnosticCheck(
				"Git & merge-tree",
				"WARN",
				versionLine + " (Git 2.38+ recommended for non-destructive merge-tree)"
		);
	}

	private static boolean checkDaemonHealth(CliContext ctx, List<DiagnosticCheck> checks) {
		try {
			ArbiterApiClient.ApiResponse resp = ctx.apiClient().get("/api/health");
			if (!resp.is2xx()) {
				checks.add(new DiagnosticCheck(
						"Daemon Health",
						"FAIL",
						"Daemon at " + ctx.daemonUrl() + " returned HTTP " + resp.statusCode()
				));
				return false;
			}
			JsonNode node = ctx.objectMapper().readTree(resp.body());
			checks.add(new DiagnosticCheck(
					"Daemon Health",
					"PASS",
					node.path("status").asText("UP") + " @ " + ctx.daemonUrl()
							+ " (Java " + node.path("javaVersion").asText("-")
							+ ", virtualThread=" + node.path("virtualThread").asBoolean() + ")"
			));
			return true;
		} catch (Exception ex) {
			checks.add(new DiagnosticCheck(
					"Daemon Health",
					"FAIL",
					"Unreachable at " + ctx.daemonUrl()
							+ " — start daemon via `mvnw.cmd spring-boot:run` or `java -jar arbiter.jar`"
			));
			return false;
		}
	}

	private static void checkAuditChain(
			CliContext ctx,
			boolean daemonReachable,
			List<DiagnosticCheck> checks
	) {
		if (!daemonReachable) {
			checks.add(new DiagnosticCheck(
					"Audit Chain",
					"WARN",
					"Skipped (daemon unreachable)"
			));
			return;
		}
		try {
			JsonNode verify = ctx.apiClient().readTree(ctx.apiClient().get("/api/audit/verify"));
			boolean valid = verify.path("valid").asBoolean();
			if (valid) {
				checks.add(new DiagnosticCheck(
						"Audit Chain",
						"PASS",
						"VALID (" + verify.path("verifiedEntries").asLong() + "/"
								+ verify.path("totalEntries").asLong() + " verified, head="
								+ CliOutput.truncate(verify.path("headHash").asText("-"), 15) + ")"
				));
			} else {
				checks.add(new DiagnosticCheck(
						"Audit Chain",
						"FAIL",
						"TAMPERED at seqId=" + verify.path("firstBrokenSeqId").asText("-")
								+ ": " + verify.path("failureReason").asText("hash verification failed")
				));
			}
		} catch (Exception ex) {
			checks.add(new DiagnosticCheck(
					"Audit Chain",
					"FAIL",
					"Failed to verify audit chain: " + ex.getMessage()
			));
		}
	}

	private static void checkRepoAndHooks(
			CliArgs args,
			CliContext ctx,
			boolean daemonReachable,
			List<DiagnosticCheck> checks
	) {
		boolean explicitRepo = args.optional("repo").isPresent();
		Path candidate = Path.of(args.optional("repo").orElse(".")).toAbsolutePath().normalize();
		if (!Files.isDirectory(candidate)) {
			if (explicitRepo) {
				checks.add(new DiagnosticCheck(
						"Git Repository",
						"FAIL",
						"Directory does not exist: " + candidate
				));
			}
			return;
		}

		ProcessResult topLevel = runShortCommand(candidate, List.of("git", "rev-parse", "--show-toplevel"));
		if (topLevel.exitCode() != 0 || topLevel.output().isBlank()) {
			if (explicitRepo) {
				checks.add(new DiagnosticCheck(
						"Git Repository",
						"FAIL",
						"Not a valid Git repository: " + candidate
				));
			} else {
				checks.add(new DiagnosticCheck(
						"Git Repository",
						"WARN",
						"Working directory is not a Git repository (pass --repo <path>)"
				));
			}
			return;
		}

		Path repoRoot;
		try {
			repoRoot = Path.of(topLevel.output().lines().findFirst().orElse("").trim()).toRealPath();
		} catch (IOException ex) {
			repoRoot = candidate;
		}

		checks.add(new DiagnosticCheck("Git Repository", "PASS", repoRoot.toString()));

		boolean hasPolicy = Files.isRegularFile(repoRoot.resolve("arbiter.yml"))
				|| Files.isRegularFile(repoRoot.resolve(".arbiter.yml"));
		if (hasPolicy) {
			checks.add(new DiagnosticCheck("Policy Config", "PASS", "arbiter.yml present"));
		} else {
			checks.add(new DiagnosticCheck(
					"Policy Config",
					"WARN",
					"No arbiter.yml found — run `arbiter init --repo \"" + repoRoot + "\"`"
			));
		}

		if (!daemonReachable) {
			checks.add(new DiagnosticCheck("Git Hooks", "WARN", "Skipped (daemon unreachable)"));
			return;
		}

		try {
			String url = ArbiterApiClient.withQuery("/api/hooks/status", Map.of("repoPath", repoRoot.toString()));
			JsonNode hookStatus = ctx.apiClient().readTree(ctx.apiClient().get(url));
			JsonNode hooks = hookStatus.path("hooks");
			int managed = 0;
			int total = 0;
			for (JsonNode h : hooks) {
				total++;
				if (h.path("installed").asBoolean() && h.path("managedByArbiter").asBoolean()) {
					managed++;
				}
			}
			List<String> toolConfigs = ToolConfigManager.detectConfiguredTools(repoRoot);
			String toolSuffix = toolConfigs.isEmpty()
					? "; tool hooks: none (run `arbiter init --all`)"
					: "; tool hooks: " + String.join(", ", toolConfigs);

			if (total > 0 && managed == total) {
				checks.add(new DiagnosticCheck(
						"Git Hooks",
						"PASS",
						"All " + total + " Arbiter hooks installed in "
								+ hookStatus.path("hooksDir").asText("-") + toolSuffix
				));
			} else {
				checks.add(new DiagnosticCheck(
						"Git Hooks",
						"WARN",
						managed + "/" + total + " Arbiter hooks installed — run `arbiter hooks install --repo \""
								+ repoRoot + "\"`" + toolSuffix
				));
			}
		} catch (Exception ex) {
			checks.add(new DiagnosticCheck(
					"Git Hooks",
					"WARN",
					"Unable to query hooks status: " + ex.getMessage()
			));
		}
	}

	private static ProcessResult runShortCommand(Path workingDir, List<String> command) {
		ProcessBuilder pb = new ProcessBuilder(command);
		pb.directory(workingDir.toFile());
		pb.redirectErrorStream(true);
		try {
			Process process = pb.start();
			String out;
			try (InputStream is = process.getInputStream()) {
				out = new String(is.readAllBytes(), StandardCharsets.UTF_8).stripTrailing();
			}
			boolean finished = process.waitFor(5, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				return new ProcessResult(-1, "Command timed out");
			}
			return new ProcessResult(process.exitValue(), out);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return new ProcessResult(-1, "Interrupted");
		} catch (IOException ex) {
			return new ProcessResult(-1, ex.getMessage() != null ? ex.getMessage() : "I/O error");
		}
	}

	private record ProcessResult(int exitCode, String output) {
	}

}

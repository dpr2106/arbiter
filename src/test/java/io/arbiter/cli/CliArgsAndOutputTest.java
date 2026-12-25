package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CliArgsAndOutputTest {

	@Test
	void parsesGlobalOptionsAndSubcommandArgumentsCleanly() {
		CliArgs.GlobalParseResult g1 = CliArgs.extractGlobalOptions(
				new String[]{"--url", "http://127.0.0.1:9090/", "--json", "--no-color", "agents", "list", "--repo", "C:/repo"}
		);
		assertThat(g1.urlOverride()).isEqualTo("http://127.0.0.1:9090/");
		assertThat(g1.jsonOutput()).isTrue();
		assertThat(g1.noColor()).isTrue();
		assertThat(g1.remainingArgs()).containsExactly("agents", "list", "--repo", "C:/repo");

		CliArgs.GlobalParseResult g2 = CliArgs.extractGlobalOptions(
				new String[]{"--url=http://localhost:8081", "status"}
		);
		assertThat(g2.urlOverride()).isEqualTo("http://localhost:8081");
		assertThat(g2.remainingArgs()).containsExactly("status");

		CliArgs args = CliArgs.parse(
				List.of("create", "--id", "agent-1", "--force", "--limit=25"),
				Set.of("force")
		);
		assertThat(args.positional(0)).contains("create");
		assertThat(args.required("id")).isEqualTo("agent-1");
		assertThat(args.hasFlag("force")).isTrue();
		assertThat(args.optionalInt("limit")).contains(25);

		assertThatThrownBy(() -> CliArgs.extractGlobalOptions(new String[]{"--url"}))
				.isInstanceOf(CliException.class)
				.satisfies(ex -> assertThat(((CliException) ex).getExitCode()).isEqualTo(CliExitCodes.USAGE));
	}

	@Test
	void resolvesDaemonUrlAndNoColorFromFlagsAndEnvironment() {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		Map<String, String> env = Map.of("ARBITER_URL", "http://127.0.0.1:9999/", "NO_COLOR", "1");

		CliContext fromEnv = CliContext.build(
				null, false, false, new PrintStream(out), new PrintStream(err), env::get
		);
		assertThat(fromEnv.daemonUrl()).isEqualTo("http://127.0.0.1:9999");
		assertThat(fromEnv.colorEnabled()).isFalse();

		CliContext defaultCtx = CliContext.build(
				null, true, false, new PrintStream(out), new PrintStream(err), k -> null
		);
		assertThat(defaultCtx.daemonUrl()).isEqualTo("http://127.0.0.1:8080");
		assertThat(defaultCtx.jsonOutput()).isTrue();
		assertThat(defaultCtx.colorEnabled()).isTrue();

		CliContext overrideCtx = CliContext.build(
				"http://localhost:7070/", false, true, new PrintStream(out), new PrintStream(err), env::get
		);
		assertThat(overrideCtx.daemonUrl()).isEqualTo("http://localhost:7070");
		assertThat(overrideCtx.colorEnabled()).isFalse();
	}

	@Test
	void preservesDaemonStartupDetectionAndHandlesUnknownCommandWithExitCode2() {
		assertThat(ArbiterCli.isCliInvocation(new String[]{})).isFalse();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--server.port=9090"})).isFalse();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--spring.profiles.active=dev"})).isFalse();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"serve"})).isFalse();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"daemon"})).isFalse();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--mcp-stdio"})).isFalse();

		assertThat(ArbiterCli.isCliInvocation(new String[]{"status"})).isTrue();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--json", "agents", "list"})).isTrue();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--url", "http://127.0.0.1:8080", "merge", "run"})).isTrue();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--help"})).isTrue();
		assertThat(ArbiterCli.isCliInvocation(new String[]{"--version"})).isTrue();

		ArbiterCli cli = new ArbiterCli(List.of());
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int unknownExit = cli.run(
				new String[]{"bogus"},
				new PrintStream(out, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8)
		);
		assertThat(unknownExit).isEqualTo(CliExitCodes.USAGE);
		assertThat(err.toString(StandardCharsets.UTF_8)).contains("Unknown command: bogus");

		ByteArrayOutputStream helpOut = new ByteArrayOutputStream();
		int helpExit = cli.run(
				new String[]{"--help"},
				new PrintStream(helpOut, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8)
		);
		assertThat(helpExit).isEqualTo(CliExitCodes.OK);
		assertThat(helpOut.toString(StandardCharsets.UTF_8)).contains("Multi-Agent Workspace & Conflict Arbiter CLI");
	}

	@Test
	void rendersPlainTablesAndUrlEncodesQueriesSafely() {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		CliOutput formatter = new CliOutput(
				false,
				new PrintStream(out, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8),
				new ObjectMapper()
		);

		formatter.section("Agents");
		formatter.table(
				List.of("AGENT ID", "STATUS"),
				List.of(List.of("agent-1", formatter.badge("ACTIVE")), List.of("agent-2", formatter.badge("FROZEN")))
		);
		String rendered = out.toString(StandardCharsets.UTF_8);
		assertThat(rendered).contains("AGENT ID");
		assertThat(rendered).contains("agent-1");
		assertThat(rendered).contains("[ACTIVE]");
		assertThat(rendered).contains("[FROZEN]");

		String encoded = ArbiterApiClient.withQuery("/api/metrics", Map.of("repoPath", "C:\\repo with spaces"));
		assertThat(encoded).contains("repoPath=C%3A%5Crepo+with+spaces");
	}

}

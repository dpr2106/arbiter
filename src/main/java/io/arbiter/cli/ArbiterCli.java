package io.arbiter.cli;

import io.arbiter.cli.commands.AgentsCommand;
import io.arbiter.cli.commands.AuditCommand;
import io.arbiter.cli.commands.ConflictsCommand;
import io.arbiter.cli.commands.DemoCommand;
import io.arbiter.cli.commands.DoctorCommand;
import io.arbiter.cli.commands.HooksCommand;
import io.arbiter.cli.commands.InitCommand;
import io.arbiter.cli.commands.McpCommand;
import io.arbiter.cli.commands.MergeCommand;
import io.arbiter.cli.commands.MetricsCommand;
import io.arbiter.cli.commands.ReportCommand;
import io.arbiter.cli.commands.StatusCommand;
import io.arbiter.cli.commands.ToolHookCommand;
import io.arbiter.cli.commands.UninstallCommand;
import io.arbiter.cli.commands.ViolationsCommand;
import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Fast-path developer CLI router for {@code arbiter}.
 * Invoked directly by {@code ArbiterApplication.main} when CLI client subcommands are passed,
 * bypassing Spring Boot startup for instant command execution.
 */
public final class ArbiterCli {

	public static final String CLI_VERSION = "arbiter-cli 1.1.0";

	private static final Set<String> RECOGNIZED_INVOCATION_TOKENS = Set.of(
			"status", "init", "uninstall", "agents", "conflicts", "violations", "hooks",
			"tool-hook", "merge", "audit", "metrics", "report", "mcp", "demo", "doctor",
			"help", "--help", "-h", "--version"
	);

	private final Map<String, CliCommand> commands = new LinkedHashMap<>();
	private final UnaryOperator<String> envLookup;

	public ArbiterCli(List<CliCommand> commandList) {
		this(commandList, System::getenv);
	}

	public ArbiterCli(List<CliCommand> commandList, UnaryOperator<String> envLookup) {
		this.envLookup = envLookup == null ? System::getenv : envLookup;
		if (commandList != null) {
			for (CliCommand command : commandList) {
				commands.put(command.name().toLowerCase(Locale.ROOT), command);
			}
		}
	}

	public static ArbiterCli createDefault() {
		return createDefault(System::getenv);
	}

	public static ArbiterCli createDefault(UnaryOperator<String> envLookup) {
		return new ArbiterCli(
				List.of(
						new StatusCommand(),
						new InitCommand(),
						new UninstallCommand(),
						new AgentsCommand(),
						new ConflictsCommand(),
						new ViolationsCommand(),
						new HooksCommand(),
						new ToolHookCommand(),
						new MergeCommand(),
						new AuditCommand(),
						new MetricsCommand(),
						new ReportCommand(),
						new McpCommand(),
						new DemoCommand(),
						new DoctorCommand()
				),
				envLookup
		);
	}

	/**
	 * Determines whether {@code args} should fast-path through the CLI client rather than
	 * starting the Spring Boot daemon or MCP stdio server.
	 */
	public static boolean isCliInvocation(String[] args) {
		if (args == null || args.length == 0) {
			return false;
		}
		for (int i = 0; i < args.length; i++) {
			String token = args[i];
			if (token == null || token.isBlank()) {
				continue;
			}
			if ("--json".equals(token) || "--no-color".equals(token) || token.startsWith("--url=")) {
				continue;
			}
			if ("--url".equals(token)) {
				i++;
				continue;
			}
			return RECOGNIZED_INVOCATION_TOKENS.contains(token.trim().toLowerCase(Locale.ROOT));
		}
		return false;
	}

	public int run(String[] rawArgs, PrintStream out, PrintStream err) {
		CliArgs.GlobalParseResult global;
		try {
			global = CliArgs.extractGlobalOptions(rawArgs);
		} catch (CliException ex) {
			err.println("Error: " + ex.getMessage());
			return ex.getExitCode();
		}

		CliContext ctx;
		try {
			ctx = CliContext.build(
					global.urlOverride(),
					global.jsonOutput(),
					global.noColor(),
					out,
					err,
					envLookup
			);
		} catch (CliException ex) {
			err.println("Error: " + ex.getMessage());
			return ex.getExitCode();
		}

		if (global.versionRequested()) {
			out.println(CLI_VERSION);
			return CliExitCodes.OK;
		}

		List<String> tokens = global.remainingArgs();
		if (tokens.isEmpty() || "help".equalsIgnoreCase(tokens.getFirst())
				|| "--help".equals(tokens.getFirst())
				|| "-h".equals(tokens.getFirst())) {
			if (tokens.size() >= 2 && "help".equalsIgnoreCase(tokens.getFirst())) {
				String targetName = tokens.get(1).toLowerCase(Locale.ROOT);
				CliCommand target = commands.get(targetName);
				if (target == null) {
					ctx.output().error("Unknown command: " + tokens.get(1));
					printTopLevelHelp(out);
					return CliExitCodes.USAGE;
				}
				printCommandHelp(out, target);
				return CliExitCodes.OK;
			}
			printTopLevelHelp(out);
			return CliExitCodes.OK;
		}

		String commandName = tokens.getFirst().toLowerCase(Locale.ROOT);
		CliCommand command = commands.get(commandName);
		if (command == null) {
			ctx.output().error("Unknown command: " + tokens.getFirst());
			printTopLevelHelp(err);
			return CliExitCodes.USAGE;
		}

		List<String> subTokens = tokens.subList(1, tokens.size());
		if (subTokens.stream().anyMatch(t -> "-h".equals(t) || "--help".equals(t))) {
			printCommandHelp(out, command);
			return CliExitCodes.OK;
		}

		try {
			CliArgs parsedArgs = CliArgs.parse(subTokens, booleanFlagsFor(command));
			return command.execute(parsedArgs, ctx);
		} catch (CliException ex) {
			ctx.output().error(ex.getMessage());
			return ex.getExitCode();
		} catch (DaemonUnreachableException ex) {
			ctx.output().error(ex.getMessage() + " Start the daemon with `mvnw.cmd spring-boot:run` or `java -jar arbiter.jar`.");
			return CliExitCodes.UNREACHABLE;
		} catch (Exception ex) {
			ctx.output().error(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
			return CliExitCodes.ERROR;
		}
	}

	private static Set<String> booleanFlagsFor(CliCommand command) {
		if (command instanceof FlagAwareCommand aware) {
			return aware.booleanFlags();
		}
		return Set.of();
	}

	private void printCommandHelp(PrintStream stream, CliCommand command) {
		stream.println(command.name() + " - " + command.description());
		stream.println();
		stream.println("Usage:");
		stream.println("  " + command.usage());
	}

	private void printTopLevelHelp(PrintStream stream) {
		stream.println(CLI_VERSION + " - Multi-Agent Workspace & Conflict Arbiter CLI");
		stream.println();
		stream.println("Usage:");
		stream.println("  arbiter [global options] <command> [subcommand/options]");
		stream.println();
		stream.println("Global Options:");
		stream.println("  --url <url>     Daemon base URL (default: $ARBITER_URL or http://127.0.0.1:8080)");
		stream.println("  --json          Output raw/pretty JSON instead of tables");
		stream.println("  --no-color      Disable ANSI color output (also honors $NO_COLOR)");
		stream.println("  -h, --help      Show help");
		stream.println("  --version       Print CLI version");
		stream.println();
		stream.println("Commands:");
		if (commands.isEmpty()) {
			stream.println("  (no subcommands registered)");
		} else {
			for (CliCommand cmd : commands.values()) {
				stream.printf("  %-14s %s%n", cmd.name(), cmd.description());
			}
		}
	}

	/**
	 * Optional interface for commands declaring boolean flags so {@code --flag} doesn't consume
	 * a following positional argument.
	 */
	public interface FlagAwareCommand extends CliCommand {
		Set<String> booleanFlags();
	}

}

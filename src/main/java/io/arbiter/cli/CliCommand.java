package io.arbiter.cli;

/**
 * Contract for a subcommand executed by {@link ArbiterCli}.
 */
public interface CliCommand {

	String name();

	String description();

	String usage();

	int execute(CliArgs args, CliContext ctx) throws Exception;

}

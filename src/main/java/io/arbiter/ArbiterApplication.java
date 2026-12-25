package io.arbiter;

import io.arbiter.cli.ArbiterCli;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ArbiterApplication {

	public static void main(String[] args) {
		if (ArbiterCli.isCliInvocation(args)) {
			int exitCode = ArbiterCli.createDefault().run(args, System.out, System.err);
			System.exit(exitCode);
			return;
		}
		ensureStorageDirectories(Path.of(".arbiter", "worktrees"));
		SpringApplication.run(ArbiterApplication.class, args);
	}

	static void ensureStorageDirectories(Path worktreesDir) {
		try {
			Files.createDirectories(worktreesDir);
		} catch (IOException ex) {
			throw new UncheckedIOException("Failed to create Arbiter storage directory: " + worktreesDir, ex);
		}
	}

}

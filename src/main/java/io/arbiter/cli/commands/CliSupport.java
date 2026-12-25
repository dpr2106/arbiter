package io.arbiter.cli.commands;

import io.arbiter.cli.CliException;
import io.arbiter.cli.CliExitCodes;
import io.arbiter.lease.LeaseRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Shared path resolution and filtering helpers across CLI commands.
 */
public final class CliSupport {

	private CliSupport() {
	}

	public static Path resolveExistingDir(Optional<String> rawPath) {
		Path path = Path.of(rawPath.orElse(".")).toAbsolutePath().normalize();
		if (!Files.isDirectory(path)) {
			throw new CliException(CliExitCodes.ERROR, "Target directory does not exist: " + path);
		}
		try {
			return path.toRealPath();
		} catch (IOException ex) {
			return path;
		}
	}

	public static String resolveOptionalRepoPath(Optional<String> rawRepo) {
		if (rawRepo.isEmpty()) {
			return null;
		}
		Path path = Path.of(rawRepo.get()).toAbsolutePath().normalize();
		try {
			return Files.exists(path) ? path.toRealPath().toString() : path.toString();
		} catch (IOException ex) {
			return path.toString();
		}
	}

	public static boolean repoMatches(String candidateRepo, String filterRepo) {
		if (filterRepo == null || filterRepo.isBlank()) {
			return true;
		}
		if (candidateRepo == null || candidateRepo.isBlank()) {
			return false;
		}
		return LeaseRegistry.normalizeRepoPath(candidateRepo)
				.equals(LeaseRegistry.normalizeRepoPath(filterRepo));
	}

}

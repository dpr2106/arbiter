package io.arbiter.merge;

import io.arbiter.lease.DiffHunkParser;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Verifies a speculative batch of candidate branches inside an isolated, detached ephemeral
 * Git worktree under {@code <repoRoot>/.arbiter/merge-sandboxes/<sandboxId>}.
 * Always cleans up the ephemeral worktree and directory in {@code finally}.
 */
@Service
public class MergeVerificationRunner {

	public static final int MAX_ERROR_TAIL_BYTES = 8 * 1024;
	private static final String SANDBOXES_DIR_NAME = ".arbiter";
	private static final String MERGE_SANDBOXES_SUBDIR = "merge-sandboxes";

	private final GitWorktreeService gitWorktreeService;

	public MergeVerificationRunner(GitWorktreeService gitWorktreeService) {
		this.gitWorktreeService = gitWorktreeService;
	}

	public VerificationOutcome verifyBatch(
			Path repoRoot,
			String baseCommitSha,
			List<CandidateBranch> candidates,
			String verifyCommand,
			int timeoutSeconds
	) {
		List<String> shellCommand = (verifyCommand == null || verifyCommand.isBlank())
				? List.of()
				: wrapShellCommand(verifyCommand.trim());
		return verifyBatchWithCommandList(repoRoot, baseCommitSha, candidates, shellCommand, timeoutSeconds);
	}

	public VerificationOutcome verifyBatchWithCommandList(
			Path repoRoot,
			String baseCommitSha,
			List<CandidateBranch> candidates,
			List<String> commandArgs,
			int timeoutSeconds
	) {
		MergePreflightService.validateRef(baseCommitSha, "baseCommitSha");
		if (candidates == null || candidates.isEmpty()) {
			return new VerificationOutcome(OutcomeStatus.PASS, null, List.of(), 0, false, "", 0L);
		}
		for (CandidateBranch candidate : candidates) {
			MergePreflightService.validateRef(candidate.branchName(), "branchName");
		}

		long startNanos = System.nanoTime();
		String sandboxId = "mq-" + UUID.randomUUID().toString().substring(0, 8);
		Path arbiterDir = repoRoot.resolve(SANDBOXES_DIR_NAME);
		Path sandboxesParent = arbiterDir.resolve(MERGE_SANDBOXES_SUBDIR);
		Path sandboxPath = sandboxesParent.resolve(sandboxId);

		try {
			Files.createDirectories(sandboxesParent);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to create merge sandbox directory: " + ex.getMessage(),
					ex
			);
		}

		try {
			GitWorktreeService.GitResult addResult = gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("worktree", "add", "--detach", sandboxPath.toString(), baseCommitSha)
			);
			if (addResult.exitCode() != 0) {
				throw new WorktreeException(
						HttpStatus.CONFLICT,
						"Failed to create ephemeral merge worktree: " + addResult.output()
				);
			}

			for (CandidateBranch candidate : candidates) {
				GitWorktreeService.GitResult mergeResult = gitWorktreeService.runGitCommand(
						sandboxPath,
						List.of("merge", "--no-ff", "--no-edit", candidate.branchName())
				);
				if (mergeResult.exitCode() != 0) {
					List<String> conflictedFiles = readUnmergedFiles(sandboxPath);
					gitWorktreeService.runGitCommand(sandboxPath, List.of("merge", "--abort"));
					long elapsedMs = elapsedMillis(startNanos);
					return new VerificationOutcome(
							OutcomeStatus.CONFLICT,
							candidate.agentId(),
							conflictedFiles,
							mergeResult.exitCode(),
							false,
							tailUtf8(mergeResult.output()),
							elapsedMs
					);
				}
			}

			if (commandArgs == null || commandArgs.isEmpty()) {
				return new VerificationOutcome(
						OutcomeStatus.PASS,
						null,
						List.of(),
						0,
						false,
						"",
						elapsedMillis(startNanos)
				);
			}

			CommandExecutionResult cmdResult = executeVerificationCommand(
					sandboxPath,
					commandArgs,
					Math.max(1, timeoutSeconds)
			);
			OutcomeStatus status = (cmdResult.exitCode() == 0 && !cmdResult.timedOut())
					? OutcomeStatus.PASS
					: OutcomeStatus.BUILD_FAILED;
			return new VerificationOutcome(
					status,
					null,
					List.of(),
					cmdResult.exitCode(),
					cmdResult.timedOut(),
					cmdResult.outputTail(),
					elapsedMillis(startNanos)
			);
		} finally {
			cleanupSandbox(repoRoot, arbiterDir, sandboxesParent, sandboxPath);
		}
	}

	private List<String> readUnmergedFiles(Path sandboxPath) {
		GitWorktreeService.GitResult unmerged = gitWorktreeService.runGitCommand(
				sandboxPath,
				List.of("diff", "--name-only", "--diff-filter=U")
		);
		if (unmerged.exitCode() != 0 || unmerged.output() == null || unmerged.output().isBlank()) {
			return List.of();
		}
		List<String> files = new ArrayList<>();
		for (String line : unmerged.output().split("\\r?\\n")) {
			String trimmed = line.trim();
			if (!trimmed.isEmpty()) {
				files.add(DiffHunkParser.cleanGitPath(trimmed).replace('\\', '/'));
			}
		}
		return files;
	}

	private CommandExecutionResult executeVerificationCommand(
			Path sandboxPath,
			List<String> commandArgs,
			int timeoutSeconds
	) {
		ProcessBuilder pb = new ProcessBuilder(commandArgs);
		pb.directory(sandboxPath.toFile());
		pb.redirectErrorStream(true);

		Process process;
		try {
			process = pb.start();
		} catch (IOException ex) {
			return new CommandExecutionResult(-1, false, "Failed to start verification command: " + ex.getMessage());
		}

		CompletableFuture<String> outputFuture = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> {
			try (InputStream is = process.getInputStream()) {
				outputFuture.complete(readBoundedTail(is, MAX_ERROR_TAIL_BYTES));
			} catch (IOException ex) {
				outputFuture.complete("");
			}
		});

		try {
			boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
			if (!finished) {
				destroyProcessTree(process);
				process.waitFor(2, TimeUnit.SECONDS);
				String tail = drainQuietly(outputFuture);
				String msg = "[Verification command timed out after " + timeoutSeconds + "s]"
						+ (tail.isBlank() ? "" : "\n" + tail);
				return new CommandExecutionResult(-1, true, tailUtf8(msg));
			}
			String tail = drainQuietly(outputFuture);
			return new CommandExecutionResult(process.exitValue(), false, tail);
		} catch (InterruptedException ex) {
			destroyProcessTree(process);
			Thread.currentThread().interrupt();
			return new CommandExecutionResult(-1, true, "Verification command interrupted");
		}
	}

	private static List<String> wrapShellCommand(String verifyCommand) {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			return List.of("cmd", "/c", verifyCommand);
		}
		return List.of("sh", "-c", verifyCommand);
	}

	private static String readBoundedTail(InputStream is, int maxBytes) throws IOException {
		byte[] chunk = new byte[4096];
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		int read;
		while ((read = is.read(chunk)) != -1) {
			buffer.write(chunk, 0, read);
			if (buffer.size() > maxBytes * 2) {
				byte[] all = buffer.toByteArray();
				buffer.reset();
				buffer.write(all, all.length - maxBytes, maxBytes);
			}
		}
		byte[] finalBytes = buffer.toByteArray();
		if (finalBytes.length <= maxBytes) {
			return new String(finalBytes, StandardCharsets.UTF_8).stripTrailing();
		}
		int offset = finalBytes.length - maxBytes;
		return new String(finalBytes, offset, maxBytes, StandardCharsets.UTF_8).stripTrailing();
	}

	private static String tailUtf8(String text) {
		if (text == null || text.isBlank()) {
			return "";
		}
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		if (bytes.length <= MAX_ERROR_TAIL_BYTES) {
			return text.stripTrailing();
		}
		int offset = bytes.length - MAX_ERROR_TAIL_BYTES;
		return new String(bytes, offset, MAX_ERROR_TAIL_BYTES, StandardCharsets.UTF_8).stripTrailing();
	}

	private static void destroyProcessTree(Process process) {
		process.descendants().forEach(ProcessHandle::destroyForcibly);
		process.destroyForcibly();
	}

	private static String drainQuietly(CompletableFuture<String> future) {
		try {
			return future.get(5, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return "";
		} catch (ExecutionException | TimeoutException ex) {
			return "";
		}
	}

	private void cleanupSandbox(Path repoRoot, Path arbiterDir, Path sandboxesParent, Path sandboxPath) {
		try {
			gitWorktreeService.runGitCommand(
					repoRoot,
					List.of("worktree", "remove", "--force", sandboxPath.toString())
			);
		} catch (RuntimeException ignored) {
			// Fallback directory delete below handles partial/locked worktrees.
		}

		deleteDirectoryQuietly(sandboxPath);

		try {
			gitWorktreeService.runGitCommand(repoRoot, List.of("worktree", "prune"));
		} catch (RuntimeException ignored) {
			// Best-effort prune during teardown.
		}

		deleteIfEmptyDirectory(sandboxesParent);
		deleteIfEmptyDirectory(arbiterDir);
	}

	private static void deleteDirectoryQuietly(Path dir) {
		if (dir == null || !Files.exists(dir)) {
			return;
		}
		for (int attempt = 0; attempt < 3; attempt++) {
			try (Stream<Path> walk = Files.walk(dir)) {
				List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
				for (Path path : paths) {
					try {
						path.toFile().setWritable(true);
					} catch (SecurityException ignored) {
					}
					Files.deleteIfExists(path);
				}
				return;
			} catch (IOException ex) {
				if (attempt < 2) {
					try {
						Thread.sleep(50);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return;
					}
				}
			}
		}
	}

	private static void deleteIfEmptyDirectory(Path dir) {
		if (dir == null || !Files.isDirectory(dir)) {
			return;
		}
		try (Stream<Path> entries = Files.list(dir)) {
			if (entries.findAny().isEmpty()) {
				Files.deleteIfExists(dir);
			}
		} catch (IOException ignored) {
			// Leave directory intact if non-empty or concurrently accessed.
		}
	}

	private static long elapsedMillis(long startNanos) {
		return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
	}

	public enum OutcomeStatus {
		PASS,
		CONFLICT,
		BUILD_FAILED
	}

	public record CandidateBranch(String agentId, String branchName) {
	}

	public record VerificationOutcome(
			OutcomeStatus status,
			String conflictingAgentId,
			List<String> conflictedFiles,
			int exitCode,
			boolean timedOut,
			String errorTail,
			long durationMs
	) {
	}

	private record CommandExecutionResult(int exitCode, boolean timedOut, String outputTail) {
	}

}

package io.arbiter.merge;

import io.arbiter.lease.DiffHunkParser;
import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Performs non-destructive mergeability preflight checks via {@code git merge-tree --write-tree}
 * without mutating the repository's working tree, index, or refs.
 */
@Service
public class MergePreflightService {

	private final GitWorktreeService gitWorktreeService;

	public MergePreflightService(GitWorktreeService gitWorktreeService) {
		this.gitWorktreeService = gitWorktreeService;
	}

	public PreflightResult checkMergeability(Path repoRoot, String baseRef, String candidateRef) {
		validateRef(baseRef, "baseRef");
		validateRef(candidateRef, "candidateRef");

		GitWorktreeService.GitResult result = gitWorktreeService.runGitCommand(
				repoRoot,
				List.of("merge-tree", "--write-tree", "--name-only", baseRef, candidateRef)
		);

		String output = result.output() == null ? "" : result.output();
		List<String> lines = output.lines().toList();
		String treeOid = lines.isEmpty() ? null : lines.getFirst().trim();

		if (result.exitCode() == 0) {
			return new PreflightResult(true, treeOid, List.of(), output);
		}
		if (result.exitCode() == 1) {
			List<String> conflicts = parseConflictedFiles(lines);
			return new PreflightResult(false, treeOid, conflicts, output);
		}

		throw new WorktreeException(
				HttpStatus.CONFLICT,
				"git merge-tree failed for " + baseRef + " and " + candidateRef + ": " + output
		);
	}

	static List<String> parseConflictedFiles(List<String> lines) {
		if (lines == null || lines.size() <= 1) {
			return List.of();
		}
		Set<String> files = new LinkedHashSet<>();
		// Line 0 is the tree OID; subsequent non-blank lines before informational messages are conflicted paths.
		for (int i = 1; i < lines.size(); i++) {
			String raw = lines.get(i);
			if (raw == null) {
				continue;
			}
			String trimmed = raw.trim();
			if (trimmed.isEmpty()) {
				if (!files.isEmpty()) {
					break;
				}
				continue;
			}
			if (trimmed.startsWith("CONFLICT (")
					|| trimmed.startsWith("Auto-merging ")
					|| trimmed.startsWith("Informational messages:")) {
				break;
			}
			files.add(DiffHunkParser.cleanGitPath(trimmed).replace('\\', '/'));
		}
		return new ArrayList<>(files);
	}

	static void validateRef(String ref, String fieldName) {
		if (ref == null || ref.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must not be blank");
		}
		String trimmed = ref.trim();
		if (trimmed.startsWith("-")) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, fieldName + " must not start with '-'");
		}
		if (trimmed.contains("..") || trimmed.contains("~0:") || trimmed.contains(" ") || trimmed.contains("\\")) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid " + fieldName + ": " + ref);
		}
	}

	public record PreflightResult(
			boolean clean,
			String treeOid,
			List<String> conflictedFiles,
			String rawOutput
	) {
	}

}

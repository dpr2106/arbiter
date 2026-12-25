package io.arbiter.merge;

import io.arbiter.worktree.WorktreeException;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for the speculative merge queue, non-destructive merge preflight checks,
 * O(log N) bisection execution, and persisted merge run history.
 */
@RestController
@RequestMapping("/api/merge-queue")
public class MergeQueueController {

	private final SpeculativeMergeQueueService mergeQueueService;

	public MergeQueueController(SpeculativeMergeQueueService mergeQueueService) {
		this.mergeQueueService = mergeQueueService;
	}

	public record EnqueueRequest(
			String repoPath,
			String agentId,
			String branchName,
			String baseBranch
	) {
	}

	public record PreflightRequest(
			String repoPath,
			String baseBranch,
			String branchName
	) {
	}

	public record PreflightResponse(
			boolean mergeable,
			String treeOid,
			List<String> conflictingFiles
	) {
	}

	public record RunQueueRequest(
			String repoPath,
			String baseBranch,
			String verifyCommand
	) {
	}

	@GetMapping
	public List<MergeQueueEntry> listQueue(
			@RequestParam(required = false) String repoPath,
			@RequestParam(required = false) String baseBranch,
			@RequestParam(required = false) String status
	) {
		MergeQueueStatus parsedStatus = parseStatus(status);
		return mergeQueueService.listEntries(repoPath, baseBranch, parsedStatus);
	}

	@PostMapping("/enqueue")
	@ResponseStatus(HttpStatus.CREATED)
	public MergeQueueEntry enqueue(@RequestBody EnqueueRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		return mergeQueueService.enqueue(
				request.repoPath(),
				request.agentId(),
				request.branchName(),
				request.baseBranch()
		);
	}

	@PostMapping("/{entryId}/cancel")
	public MergeQueueEntry cancel(@PathVariable String entryId) {
		return mergeQueueService.cancel(entryId);
	}

	@PostMapping("/preflight")
	public PreflightResponse preflight(@RequestBody PreflightRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		MergePreflightService.PreflightResult result = mergeQueueService.preflight(
				request.repoPath(),
				request.baseBranch(),
				request.branchName()
		);
		return new PreflightResponse(result.clean(), result.treeOid(), result.conflictedFiles());
	}

	@PostMapping("/run")
	public MergeRunRecord processQueue(@RequestBody RunQueueRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Request body is required");
		}
		return mergeQueueService.processQueue(
				request.repoPath(),
				request.baseBranch(),
				request.verifyCommand()
		);
	}

	@GetMapping("/runs")
	public List<MergeRunRecord> listRuns(
			@RequestParam(required = false) String repoPath,
			@RequestParam(defaultValue = "20") int limit
	) {
		if (limit < 1 || limit > 200) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 200");
		}
		return mergeQueueService.listRuns(repoPath, limit);
	}

	@GetMapping("/runs/{runId}")
	public MergeRunRecord getRun(@PathVariable String runId) {
		return mergeQueueService.getRun(runId);
	}

	private static MergeQueueStatus parseStatus(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		try {
			return MergeQueueStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException ex) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid merge queue status: " + raw
			);
		}
	}

}

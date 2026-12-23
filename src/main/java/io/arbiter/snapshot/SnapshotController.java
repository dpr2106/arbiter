package io.arbiter.snapshot;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for listing, creating, and restoring Git-ref snapshots of an agent worktree.
 */
@RestController
@RequestMapping("/api/agents/{agentId}/snapshots")
public class SnapshotController {

	private final SnapshotService snapshotService;

	public SnapshotController(SnapshotService snapshotService) {
		this.snapshotService = snapshotService;
	}

	@GetMapping
	public List<SnapshotRecord> listSnapshots(@PathVariable String agentId) {
		return snapshotService.listSnapshots(agentId);
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	public SnapshotRecord createSnapshot(
			@PathVariable String agentId,
			@RequestBody(required = false) CreateSnapshotRequest request
	) {
		String reason = request != null ? request.reason() : null;
		return snapshotService.createSnapshot(agentId, reason);
	}

	@PostMapping("/{snapshotId}/restore")
	public SnapshotRecord restoreSnapshot(
			@PathVariable String agentId,
			@PathVariable String snapshotId
	) {
		return snapshotService.restoreSnapshot(agentId, snapshotId);
	}

}

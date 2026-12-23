package io.arbiter.lease;

import io.arbiter.runner.ConflictResolutionService;
import io.arbiter.runner.ConflictResolutionService.ResolutionResult;
import io.arbiter.runner.ResolveConflictRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for inspecting and resolving detected file/hunk collisions across active agents.
 */
@RestController
@RequestMapping("/api/conflicts")
public class ConflictController {

	private final LeaseRegistry leaseRegistry;
	private final ConflictResolutionService conflictResolutionService;

	public ConflictController(
			LeaseRegistry leaseRegistry,
			ConflictResolutionService conflictResolutionService
	) {
		this.leaseRegistry = leaseRegistry;
		this.conflictResolutionService = conflictResolutionService;
	}

	@GetMapping
	public List<ConflictRecord> listConflicts(
			@RequestParam(required = false) String status,
			@RequestParam(required = false) String type
	) {
		return leaseRegistry.listConflicts(status, type);
	}

	@PostMapping("/{conflictId}/resolve")
	public ResolutionResult resolveConflict(
			@PathVariable String conflictId,
			@RequestBody ResolveConflictRequest request
	) {
		return conflictResolutionService.resolve(conflictId, request);
	}

}

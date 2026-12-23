package io.arbiter.lease;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint for inspecting detected file/hunk collisions across active agents.
 */
@RestController
@RequestMapping("/api/conflicts")
public class ConflictController {

	private final LeaseRegistry leaseRegistry;

	public ConflictController(LeaseRegistry leaseRegistry) {
		this.leaseRegistry = leaseRegistry;
	}

	@GetMapping
	public List<ConflictRecord> listConflicts(@RequestParam(required = false) String status) {
		return leaseRegistry.listConflicts(status);
	}

}

package io.arbiter.lease;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for listing active hunk-level leases and pre-flight lease checking.
 */
@RestController
@RequestMapping("/api/leases")
public class LeaseController {

	private final LeaseRegistry leaseRegistry;

	public LeaseController(LeaseRegistry leaseRegistry) {
		this.leaseRegistry = leaseRegistry;
	}

	@GetMapping
	public List<LeaseRecord> listLeases() {
		return leaseRegistry.listLeases();
	}

	@PostMapping("/check")
	public ResponseEntity<LeaseCheckResponse> checkLease(@RequestBody LeaseCheckRequest request) {
		LeaseCheckResponse response = leaseRegistry.checkAndAcquireLease(request);
		if ("CONFLICT".equals(response.decision())) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
		}
		return ResponseEntity.ok(response);
	}

}

package io.arbiter.worktree;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for health inspection and isolated agent worktree lifecycle management.
 */
@RestController
@RequestMapping("/api")
public class AgentController {

	private final GitWorktreeService gitWorktreeService;

	public AgentController(GitWorktreeService gitWorktreeService) {
		this.gitWorktreeService = gitWorktreeService;
	}

	public record HealthResponse(
			String status,
			String javaVersion,
			boolean virtualThread
	) {
	}

	@GetMapping("/health")
	public HealthResponse health() {
		return new HealthResponse(
				"UP",
				System.getProperty("java.version"),
				Thread.currentThread().isVirtual()
		);
	}

	@GetMapping("/agents")
	public List<AgentRecord> listAgents() {
		return gitWorktreeService.listAgents();
	}

	@PostMapping("/agents")
	@ResponseStatus(HttpStatus.CREATED)
	public AgentRecord createAgent(@RequestBody CreateAgentRequest request) {
		return gitWorktreeService.createAgent(request);
	}

	@DeleteMapping("/agents/{agentId}")
	public ResponseEntity<Void> deleteAgent(@PathVariable String agentId) {
		gitWorktreeService.deleteAgent(agentId);
		return ResponseEntity.noContent().build();
	}

}

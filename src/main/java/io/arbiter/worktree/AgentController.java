package io.arbiter.worktree;

import io.arbiter.runner.AgentRunnerService;
import io.arbiter.runner.LogRingBuffer.LogEntry;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for health inspection and isolated agent worktree/lane lifecycle management.
 */
@RestController
@RequestMapping("/api")
public class AgentController {

	private final GitWorktreeService gitWorktreeService;
	private final AgentRunnerService agentRunnerService;

	public AgentController(
			GitWorktreeService gitWorktreeService,
			AgentRunnerService agentRunnerService
	) {
		this.gitWorktreeService = gitWorktreeService;
		this.agentRunnerService = agentRunnerService;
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

	@PostMapping("/agents/{agentId}/freeze")
	public AgentRecord freezeAgent(@PathVariable String agentId) {
		return agentRunnerService.freezeAgent(agentId, "Manual freeze via API", null);
	}

	@PostMapping("/agents/{agentId}/resume")
	public AgentRecord resumeAgent(@PathVariable String agentId) {
		return agentRunnerService.resumeAgent(agentId);
	}

	@PostMapping("/agents/{agentId}/complete")
	public AgentRecord completeAgent(@PathVariable String agentId) {
		return agentRunnerService.completeAgent(agentId);
	}

	@GetMapping("/agents/{agentId}/logs")
	public List<LogEntry> getAgentLogs(
			@PathVariable String agentId,
			@RequestParam(defaultValue = "200") int limit
	) {
		return agentRunnerService.getLogs(agentId, limit);
	}

}

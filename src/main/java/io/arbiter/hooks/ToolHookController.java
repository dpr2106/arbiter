package io.arbiter.hooks;

import io.arbiter.hooks.ToolHookEvaluationService.ToolSessionClaim;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for pre-write secret scanning, protected-path guards, and live session
 * file-claim arbitration triggered by AI coding tools ({@code Claude Code}, {@code Codex}).
 */
@RestController
@RequestMapping("/api/tool-hooks")
public class ToolHookController {

	private final ToolHookEvaluationService toolHookEvaluationService;

	public ToolHookController(ToolHookEvaluationService toolHookEvaluationService) {
		this.toolHookEvaluationService = toolHookEvaluationService;
	}

	@PostMapping("/evaluate")
	public ToolHookResult evaluate(@RequestBody(required = false) ToolHookRequest request) {
		return toolHookEvaluationService.evaluate(request);
	}

	@GetMapping("/claims")
	public List<ToolSessionClaim> listClaims(@RequestParam(required = false) String repoPath) {
		return toolHookEvaluationService.listClaims(repoPath);
	}

}

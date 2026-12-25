package io.arbiter.hooks;

import io.arbiter.hooks.GitHookInstallerService.HookInstallRequest;
import io.arbiter.hooks.GitHookInstallerService.HookInstallResult;
import io.arbiter.hooks.GitHookInstallerService.HookStatusResponse;
import io.arbiter.hooks.GitHookInstallerService.HookUninstallRequest;
import io.arbiter.hooks.GitHookInstallerService.HookUninstallResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for installing, uninstalling, inspecting, and evaluating Arbiter Git hooks.
 */
@RestController
@RequestMapping("/api/hooks")
public class GitHookController {

	private final GitHookInstallerService hookInstallerService;
	private final GitHookEvaluationService hookEvaluationService;

	public GitHookController(
			GitHookInstallerService hookInstallerService,
			GitHookEvaluationService hookEvaluationService
	) {
		this.hookInstallerService = hookInstallerService;
		this.hookEvaluationService = hookEvaluationService;
	}

	@PostMapping("/install")
	public HookInstallResult installHooks(@RequestBody(required = false) HookInstallRequest request) {
		return hookInstallerService.installHooks(request);
	}

	@PostMapping("/uninstall")
	public HookUninstallResult uninstallHooks(@RequestBody(required = false) HookUninstallRequest request) {
		return hookInstallerService.uninstallHooks(request);
	}

	@GetMapping("/status")
	public HookStatusResponse getStatus(@RequestParam String repoPath) {
		return hookInstallerService.getHookStatus(repoPath);
	}

	@PostMapping("/evaluate")
	public HookEvaluationResult evaluateHook(@RequestBody(required = false) HookEvaluationRequest request) {
		return hookEvaluationService.evaluate(request);
	}

}

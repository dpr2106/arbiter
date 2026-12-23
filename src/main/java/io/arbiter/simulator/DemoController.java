package io.arbiter.simulator;

import io.arbiter.simulator.DemoSimulatorService.DemoResetResponse;
import io.arbiter.simulator.DemoSimulatorService.DemoStartResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for launching and resetting the zero-API 3-agent deterministic simulator.
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

	private final DemoSimulatorService demoSimulatorService;

	public DemoController(DemoSimulatorService demoSimulatorService) {
		this.demoSimulatorService = demoSimulatorService;
	}

	@PostMapping("/start")
	@ResponseStatus(HttpStatus.CREATED)
	public DemoStartResponse startDemo(@RequestParam(defaultValue = "line") String scenario) {
		return demoSimulatorService.startDemo(scenario);
	}

	@PostMapping("/reset")
	public DemoResetResponse resetDemo() {
		return demoSimulatorService.resetDemo();
	}

}

package io.arbiter.events;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint for querying and replaying persisted Arbiter events.
 */
@RestController
@RequestMapping("/api/events")
public class EventController {

	private final EventBus eventBus;

	public EventController(EventBus eventBus) {
		this.eventBus = eventBus;
	}

	@GetMapping
	public List<ArbiterEvent> listEvents(
			@RequestParam(defaultValue = "50") int limit,
			@RequestParam(required = false) String agentId,
			@RequestParam(required = false) Long afterSeq
	) {
		return eventBus.queryEvents(limit, agentId, afterSeq);
	}

}

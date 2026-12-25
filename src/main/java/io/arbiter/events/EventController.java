package io.arbiter.events;

import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * REST and SSE endpoints for querying, replaying, and live-streaming Arbiter events.
 */
@RestController
@RequestMapping("/api/events")
public class EventController {

	private final EventBus eventBus;
	private final EventStreamService eventStreamService;

	public EventController(EventBus eventBus, EventStreamService eventStreamService) {
		this.eventBus = eventBus;
		this.eventStreamService = eventStreamService;
	}

	@GetMapping
	public List<ArbiterEvent> listEvents(
			@RequestParam(defaultValue = "50") int limit,
			@RequestParam(required = false) String agentId,
			@RequestParam(required = false) Long afterSeq
	) {
		return eventBus.queryEvents(limit, agentId, afterSeq);
	}

	@GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter streamEvents() {
		return eventStreamService.connect();
	}

}

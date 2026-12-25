package io.arbiter.events;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Manages active Server-Sent Events ({@code text/event-stream}) client connections and
 * broadcasts live {@link ArbiterEvent} records emitted via {@link EventBus}.
 */
@Service
public class EventStreamService {

	private final EventBus eventBus;
	private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
	private volatile AutoCloseable subscription;

	public EventStreamService(EventBus eventBus) {
		this.eventBus = eventBus;
	}

	@PostConstruct
	public void start() {
		this.subscription = eventBus.subscribe(this::broadcast);
	}

	@PreDestroy
	public void stop() {
		AutoCloseable sub = this.subscription;
		this.subscription = null;
		if (sub != null) {
			try {
				sub.close();
			} catch (Exception ignored) {
			}
		}
		for (SseEmitter emitter : emitters) {
			try {
				emitter.complete();
			} catch (Exception ignored) {
			}
		}
		emitters.clear();
	}

	public SseEmitter connect() {
		SseEmitter emitter = new SseEmitter(0L);
		emitters.add(emitter);
		emitter.onCompletion(() -> emitters.remove(emitter));
		emitter.onTimeout(() -> {
			emitters.remove(emitter);
			try {
				emitter.complete();
			} catch (Exception ignored) {
			}
		});
		emitter.onError(ex -> emitters.remove(emitter));

		try {
			List<ArbiterEvent> recent = eventBus.recentEventsSnapshot();
			long headSeq = recent.isEmpty() ? 0L : recent.getLast().seq();
			emitter.send(SseEmitter.event()
					.name("connected")
					.data(Map.of("status", "LIVE", "headSeq", headSeq, "recentCount", recent.size()),
							MediaType.APPLICATION_JSON));
		} catch (IOException | IllegalStateException ex) {
			emitters.remove(emitter);
			try {
				emitter.completeWithError(ex);
			} catch (Exception ignored) {
			}
		}

		return emitter;
	}

	public void broadcast(ArbiterEvent event) {
		if (event == null || emitters.isEmpty()) {
			return;
		}
		for (SseEmitter emitter : emitters) {
			try {
				emitter.send(SseEmitter.event()
						.id(Long.toString(event.seq()))
						.name("arbiter-event")
						.data(event, MediaType.APPLICATION_JSON));
			} catch (IOException | IllegalStateException ex) {
				emitters.remove(emitter);
			}
		}
	}

	public int activeSubscriberCount() {
		return emitters.size();
	}

}

package io.arbiter.events;

import io.arbiter.worktree.WorktreeException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe event bus backed by a bounded 500-event in-memory ring buffer,
 * synchronous SQLite persistence, and live in-process subscribers.
 */
@Service
@Order(50)
public class EventBus implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(EventBus.class);
	static final int RING_CAPACITY = 500;

	private final JdbcTemplate jdbcTemplate;
	private final ObjectMapper objectMapper;
	private final AtomicLong seq = new AtomicLong(0);
	private final CopyOnWriteArrayList<Consumer<ArbiterEvent>> subscribers = new CopyOnWriteArrayList<>();
	private final Deque<ArbiterEvent> ringBuffer = new ArrayDeque<>(RING_CAPACITY);
	private final Object publishLock = new Object();

	@Autowired
	public EventBus(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
		this.jdbcTemplate = jdbcTemplate;
		this.objectMapper = objectMapper;
	}

	@Override
	public void run(ApplicationArguments args) {
		hydrateFromDatabase();
	}

	/**
	 * Hydrates the monotonic sequence counter and recent ring buffer from SQLite.
	 */
	public void hydrateFromDatabase() {
		synchronized (publishLock) {
			Long maxSeq = jdbcTemplate.queryForObject("SELECT COALESCE(MAX(seq), 0) FROM events", Long.class);
			seq.set(maxSeq != null ? maxSeq : 0L);

			ringBuffer.clear();
			List<ArbiterEvent> recentDesc = jdbcTemplate.query(
					"""
					SELECT event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
					FROM events
					ORDER BY seq DESC
					LIMIT ?
					""",
					(rs, rowNum) -> mapRow(rs),
					RING_CAPACITY
			);
			List<ArbiterEvent> chronological = new ArrayList<>(recentDesc);
			Collections.reverse(chronological);
			ringBuffer.addAll(chronological);
		}
	}

	public ArbiterEvent emit(
			ArbiterEventType type,
			String agentId,
			String conflictId,
			String repoPath,
			String filePath,
			String message,
			Long latencyMs,
			Map<String, Object> metadata
	) {
		Map<String, Object> safeMeta = metadata == null ? Map.of() : Map.copyOf(metadata);
		String metadataJson = serializeMetadata(safeMeta);

		ArbiterEvent event;
		synchronized (publishLock) {
			long nextSeq = seq.incrementAndGet();
			event = new ArbiterEvent(
					UUID.randomUUID().toString(),
					nextSeq,
					type.name(),
					agentId,
					conflictId,
					repoPath,
					filePath,
					message,
					latencyMs,
					Instant.now().toString(),
					safeMeta
			);

			jdbcTemplate.update(
					"""
					INSERT INTO events (
						event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
					) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
					""",
					event.eventId(),
					event.seq(),
					event.type(),
					event.agentId(),
					event.conflictId(),
					event.repoPath(),
					event.filePath(),
					event.message(),
					event.latencyMs(),
					event.timestamp(),
					metadataJson
			);

			if (ringBuffer.size() >= RING_CAPACITY) {
				ringBuffer.removeFirst();
			}
			ringBuffer.addLast(event);
		}

		for (Consumer<ArbiterEvent> subscriber : subscribers) {
			try {
				subscriber.accept(event);
			} catch (RuntimeException ex) {
				log.warn("Event subscriber failed on seq {}: {}", event.seq(), ex.getMessage());
			}
		}

		return event;
	}

	public AutoCloseable subscribe(Consumer<ArbiterEvent> subscriber) {
		subscribers.add(subscriber);
		return () -> subscribers.remove(subscriber);
	}

	public List<ArbiterEvent> recentEventsSnapshot() {
		synchronized (publishLock) {
			return List.copyOf(ringBuffer);
		}
	}

	public List<ArbiterEvent> queryEvents(int limit, String agentId, Long afterSeq) {
		if (limit < 1 || limit > 500) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 500");
		}
		boolean hasAgent = agentId != null && !agentId.isBlank();
		String cleanAgent = hasAgent ? agentId.trim() : null;

		if (afterSeq != null) {
			if (hasAgent) {
				return jdbcTemplate.query(
						"""
						SELECT event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
						FROM events
						WHERE seq > ? AND agent_id = ?
						ORDER BY seq ASC
						LIMIT ?
						""",
						(rs, rowNum) -> mapRow(rs),
						afterSeq,
						cleanAgent,
						limit
				);
			}
			return jdbcTemplate.query(
					"""
					SELECT event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
					FROM events
					WHERE seq > ?
					ORDER BY seq ASC
					LIMIT ?
					""",
					(rs, rowNum) -> mapRow(rs),
					afterSeq,
					limit
			);
		}

		if (hasAgent) {
			return jdbcTemplate.query(
					"""
					SELECT event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
					FROM events
					WHERE agent_id = ?
					ORDER BY seq DESC
					LIMIT ?
					""",
					(rs, rowNum) -> mapRow(rs),
					cleanAgent,
					limit
			);
		}
		return jdbcTemplate.query(
				"""
				SELECT event_id, seq, type, agent_id, conflict_id, repo_path, file_path, message, latency_ms, timestamp, metadata_json
				FROM events
				ORDER BY seq DESC
				LIMIT ?
				""",
				(rs, rowNum) -> mapRow(rs),
				limit
		);
	}

	private String serializeMetadata(Map<String, Object> metadata) {
		if (metadata.isEmpty()) {
			return "{}";
		}
		try {
			return objectMapper.writeValueAsString(metadata);
		} catch (RuntimeException ex) {
			return "{}";
		}
	}

	private ArbiterEvent mapRow(ResultSet rs) throws SQLException {
		long rawLatency = rs.getLong("latency_ms");
		Long latencyMs = rs.wasNull() ? null : rawLatency;
		String json = rs.getString("metadata_json");
		Map<String, Object> metadata = Map.of();
		if (json != null && !json.isBlank()) {
			try {
				metadata = objectMapper.readValue(json, new TypeReference<>() {});
			} catch (RuntimeException ignored) {
				metadata = Map.of();
			}
		}
		return new ArbiterEvent(
				rs.getString("event_id"),
				rs.getLong("seq"),
				rs.getString("type"),
				rs.getString("agent_id"),
				rs.getString("conflict_id"),
				rs.getString("repo_path"),
				rs.getString("file_path"),
				rs.getString("message"),
				latencyMs,
				rs.getString("timestamp"),
				metadata
		);
	}

}

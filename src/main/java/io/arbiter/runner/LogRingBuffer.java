package io.arbiter.runner;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Thread-safe bounded ring buffer storing recent timestamped stdout/stderr/runner log lines for one agent.
 */
public class LogRingBuffer {

	private final int capacity;
	private final Deque<LogEntry> entries;

	public record LogEntry(
			String timestamp,
			String stream,
			String message
	) {
	}

	public LogRingBuffer(int capacity) {
		this.capacity = Math.max(1, capacity);
		this.entries = new ArrayDeque<>(this.capacity);
	}

	public synchronized void append(String stream, String message) {
		if (entries.size() >= capacity) {
			entries.removeFirst();
		}
		entries.addLast(new LogEntry(Instant.now().toString(), stream, message));
	}

	public synchronized List<LogEntry> tail(int limit) {
		int safeLimit = Math.max(1, Math.min(limit, capacity));
		List<LogEntry> all = new ArrayList<>(entries);
		if (all.size() <= safeLimit) {
			return List.copyOf(all);
		}
		return List.copyOf(all.subList(all.size() - safeLimit, all.size()));
	}

}

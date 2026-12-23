package io.arbiter.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.arbiter.db.DatabaseInitializer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

class EventBusTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;
	private final ObjectMapper objectMapper = new ObjectMapper();

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("events-test.db"));
		config.setDriverClassName("org.sqlite.JDBC");
		config.setMaximumPoolSize(1);
		dataSource = new HikariDataSource(config);
		jdbcTemplate = new JdbcTemplate(dataSource);
		new DatabaseInitializer(jdbcTemplate).run(new DefaultApplicationArguments());
	}

	@AfterEach
	void tearDown() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	@Test
	void publishesToSubscribersEnforcesRingBufferCapAndHydratesSeqAcrossRestart() throws Exception {
		EventBus bus1 = new EventBus(jdbcTemplate, objectMapper);
		List<ArbiterEvent> received = new CopyOnWriteArrayList<>();

		try (AutoCloseable ignored = bus1.subscribe(received::add)) {
			for (int i = 1; i <= 520; i++) {
				bus1.emit(
						ArbiterEventType.LEASE_ACQUIRED,
						"agent-1",
						null,
						"c:/repo",
						"File.java",
						"event-" + i,
						(long) i,
						Map.of("iteration", i)
				);
			}
		}

		assertThat(received).hasSize(520);
		assertThat(bus1.recentEventsSnapshot()).hasSize(500);
		assertThat(bus1.recentEventsSnapshot().getFirst().seq()).isEqualTo(21L);
		assertThat(bus1.recentEventsSnapshot().getLast().seq()).isEqualTo(520L);

		// Simulate process restart against the same SQLite database.
		EventBus bus2 = new EventBus(jdbcTemplate, objectMapper);
		bus2.hydrateFromDatabase();

		assertThat(bus2.recentEventsSnapshot()).hasSize(500);
		ArbiterEvent next = bus2.emit(
				ArbiterEventType.AGENT_COMPLETED,
				"agent-1",
				null,
				"c:/repo",
				null,
				"after-restart",
				null,
				Map.of()
		);
		assertThat(next.seq()).isEqualTo(521L);

		List<ArbiterEvent> replayed = bus2.queryEvents(10, "agent-1", 518L);
		assertThat(replayed).extracting(ArbiterEvent::seq).containsExactly(519L, 520L, 521L);
	}

}

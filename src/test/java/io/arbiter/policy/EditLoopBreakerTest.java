package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.arbiter.db.DatabaseInitializer;
import io.arbiter.worktree.AgentDeletingEvent;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

class EditLoopBreakerTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;
	private MutableClock clock;

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("loop-breaker-test.db"));
		config.setDriverClassName("org.sqlite.JDBC");
		config.setMaximumPoolSize(1);
		dataSource = new HikariDataSource(config);
		jdbcTemplate = new JdbcTemplate(dataSource);
		new DatabaseInitializer(jdbcTemplate).run(new DefaultApplicationArguments());
		clock = new MutableClock(Instant.parse("2026-12-24T12:00:00Z"));
	}

	@AfterEach
	void tearDown() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	@Test
	void identicalHashAcrossTwentyScansProducesZeroFindingsAndOneHistoryRow() {
		EditLoopBreaker loopBreaker = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = ArbiterPolicyConfig.defaults();

		for (int i = 0; i < 20; i++) {
			clock.advanceSeconds(2);
			Optional<PolicyFinding> finding = loopBreaker.recordAndEvaluate(
					"agent-1", "C:\\repo", "src/AuthService.java", "hash-same", 5, config
			);
			assertThat(finding).isEmpty();
		}

		assertThat(loopBreaker.trackedEntryCount("agent-1")).isEqualTo(1);
		Integer persisted = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM agent_edit_history WHERE agent_id = 'agent-1'",
				Integer.class
		);
		assertThat(persisted).isEqualTo(1);
	}

	@Test
	void detectsOscillationCycleABABA() {
		EditLoopBreaker loopBreaker = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = ArbiterPolicyConfig.defaults(); // maxOscillations = 2

		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "Auth.java", "H_A", 3, config)).isEmpty();
		clock.advanceSeconds(1);
		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "Auth.java", "H_B", 3, config)).isEmpty();
		clock.advanceSeconds(1);
		// First revert A -> B -> A (oscillation count = 1, below default 2)
		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "Auth.java", "H_A", 3, config)).isEmpty();
		clock.advanceSeconds(1);
		// Second revert A -> B -> A -> B (oscillation count = 2, hits threshold!)
		Optional<PolicyFinding> secondRevert = loopBreaker.recordAndEvaluate(
				"agent-1", "c:/repo", "Auth.java", "H_B", 3, config
		);
		assertThat(secondRevert).isPresent();
		assertThat(secondRevert.get().ruleType()).isEqualTo(PolicyRuleType.EDIT_LOOP);
		assertThat(secondRevert.get().action()).isEqualTo(PolicyAction.FREEZE);
		assertThat(secondRevert.get().detail()).contains("oscillation");

		clock.advanceSeconds(1);
		Optional<PolicyFinding> thirdRevert = loopBreaker.recordAndEvaluate(
				"agent-1", "c:/repo", "Auth.java", "H_A", 3, config
		);
		assertThat(thirdRevert).isPresent();
		assertThat(thirdRevert.get().ruleType()).isEqualTo(PolicyRuleType.EDIT_LOOP);
	}

	@Test
	void detectsRapidDistinctThrashingWithinWindow() {
		EditLoopBreaker loopBreaker = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.FREEZE,
				true, 60, 5, 4, PolicyAction.FREEZE
		);

		for (int i = 1; i <= 4; i++) {
			clock.advanceSeconds(1);
			assertThat(loopBreaker.recordAndEvaluate(
					"agent-1", "c:/repo", "Service.java", "H_" + i, 2, config
			)).isEmpty();
		}

		clock.advanceSeconds(1);
		Optional<PolicyFinding> thrash = loopBreaker.recordAndEvaluate(
				"agent-1", "c:/repo", "Service.java", "H_5", 2, config
		);
		assertThat(thrash).isPresent();
		assertThat(thrash.get().ruleType()).isEqualTo(PolicyRuleType.EDIT_LOOP);
		assertThat(thrash.get().detail()).contains("Rapid edit thrashing");
	}

	@Test
	void expiresEditsOutsideWindowWithoutFalsePositive() {
		EditLoopBreaker loopBreaker = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.FREEZE,
				true, 30, 1, 3, PolicyAction.FREEZE
		);

		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "App.java", "H_A", 2, config)).isEmpty();
		clock.advanceSeconds(5);
		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "App.java", "H_B", 2, config)).isEmpty();

		// Advance past 30s loopWindowSeconds: H_A and H_B expire before H_A returns.
		clock.advanceSeconds(40);
		assertThat(loopBreaker.recordAndEvaluate("agent-1", "c:/repo", "App.java", "H_A", 2, config)).isEmpty();
		assertThat(loopBreaker.trackedEntryCount("agent-1")).isEqualTo(1);
	}

	@Test
	void hydratesFromSqliteAcrossRestartAndPurgesOnAgentDeleting() {
		EditLoopBreaker first = new EditLoopBreaker(jdbcTemplate, clock);
		ArbiterPolicyConfig config = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.FREEZE,
				true, 120, 1, 8, PolicyAction.FREEZE
		);

		assertThat(first.recordAndEvaluate("agent-1", "C:\\Repo", "Auth.java", "H_A", 4, config)).isEmpty();
		clock.advanceSeconds(5);
		assertThat(first.recordAndEvaluate("agent-1", "c:/repo", "Auth.java", "H_B", 4, config)).isEmpty();

		// Fresh instance hydrates previous A and B edits from SQLite.
		EditLoopBreaker hydrated = new EditLoopBreaker(jdbcTemplate, clock);
		hydrated.hydrateFromDatabase();
		assertThat(hydrated.trackedEntryCount("agent-1")).isEqualTo(2);

		// Unchanged hash after restart does NOT record or trigger.
		assertThat(hydrated.recordAndEvaluate("agent-1", "c:/repo", "Auth.java", "H_B", 4, config)).isEmpty();

		// Reverting to H_A after restart triggers oscillation loop!
		clock.advanceSeconds(5);
		Optional<PolicyFinding> loop = hydrated.recordAndEvaluate(
				"agent-1", "c:/repo", "Auth.java", "H_A", 4, config
		);
		assertThat(loop).isPresent();
		assertThat(loop.get().ruleType()).isEqualTo(PolicyRuleType.EDIT_LOOP);

		// Purge via AgentDeletingEvent cleans memory and SQLite.
		hydrated.onAgentDeleting(new AgentDeletingEvent("agent-1", "c:/repo", "c:/wt1"));
		assertThat(hydrated.trackedEntryCount("agent-1")).isZero();
		Integer rowsLeft = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM agent_edit_history WHERE agent_id = 'agent-1'",
				Integer.class
		);
		assertThat(rowsLeft).isZero();
	}

	private static final class MutableClock extends Clock {
		private final AtomicReference<Instant> current;

		private MutableClock(Instant initial) {
			this.current = new AtomicReference<>(initial);
		}

		void advanceSeconds(long seconds) {
			current.updateAndGet(t -> t.plusSeconds(seconds));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}
	}

}

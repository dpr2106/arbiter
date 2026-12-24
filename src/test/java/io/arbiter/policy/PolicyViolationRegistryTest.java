package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.arbiter.db.DatabaseInitializer;
import io.arbiter.worktree.AgentDeletingEvent;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

class PolicyViolationRegistryTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("policy-violations-test.db"));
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
	void persistsDeduplicatesHydratesQueriesUpdatesAndPurgesOnAgentDeletion() {
		PolicyViolationRegistry registry = new PolicyViolationRegistry(jdbcTemplate);

		PolicyFinding protectedFinding = new PolicyFinding(
				PolicyRuleType.PROTECTED_PATH,
				"HIGH",
				PolicyAction.FREEZE,
				"config\\.env.prod",
				"Protected path matched pattern '.env.*': config/.env.prod",
				"pattern=.env.*",
				"fp-protected-1"
		);
		PolicyFinding secretFinding = new PolicyFinding(
				PolicyRuleType.SECRET_DETECTED,
				"CRITICAL",
				PolicyAction.FREEZE,
				"src/App.java",
				"AWS Access Key ID detected in src/App.java at line 4 (AKIA***W3Z)",
				"L4: String k = \"AKIA***W3Z\";",
				"fp-secret-1"
		);
		PolicyFinding otherAgentFinding = new PolicyFinding(
				PolicyRuleType.DIFF_BUDGET,
				"HIGH",
				PolicyAction.FREEZE,
				null,
				"Agent file count budget exceeded: 30 > 25 files",
				"files=30/25",
				"fp-budget-2"
		);

		List<PolicyViolationRecord> firstInsert = registry.recordFindings(
				"agent-1", "C:\\Projects\\Repo", List.of(protectedFinding, secretFinding)
		);
		assertThat(firstInsert).hasSize(2);
		assertThat(firstInsert.getFirst().filePath()).isEqualTo("config/.env.prod");

		// Repeated tick with equivalent Windows repo casing/slashes and identical fingerprint must deduplicate.
		List<PolicyViolationRecord> duplicateTick = registry.recordFindings(
				"agent-1", "c:/projects/repo", List.of(protectedFinding, secretFinding)
		);
		assertThat(duplicateTick).isEmpty();

		registry.recordFinding("agent-2", "c:/projects/repo", otherAgentFinding);

		assertThat(registry.listViolations(null, null, null)).hasSize(3);
		assertThat(registry.listViolations("OPEN", "agent-1", null)).hasSize(2);
		assertThat(registry.listViolations("OPEN", "agent-1", PolicyRuleType.SECRET_DETECTED)).hasSize(1);

		// Hydrate fresh registry from SQLite and verify state + dedupe continue working.
		PolicyViolationRegistry hydrated = new PolicyViolationRegistry(jdbcTemplate);
		assertThat(hydrated.listViolations(null, null, null)).isEmpty();
		hydrated.hydrateFromDatabase();
		assertThat(hydrated.listViolations("OPEN", null, null)).hasSize(3);
		assertThat(hydrated.recordFinding("agent-1", "c:/projects/repo", protectedFinding)).isEmpty();

		// Dismiss one violation and verify status transitions and 409 guard.
		String secretId = hydrated.listViolations("OPEN", "agent-1", PolicyRuleType.SECRET_DETECTED)
				.getFirst()
				.violationId();
		PolicyViolationRecord dismissed = hydrated.updateStatus(secretId, "DISMISSED");
		assertThat(dismissed.status()).isEqualTo("DISMISSED");
		assertThat(dismissed.resolvedAt()).isNotBlank();
		assertThat(hydrated.listViolations("OPEN", "agent-1", null)).hasSize(1);
		assertThat(hydrated.listViolations("DISMISSED", "agent-1", null)).hasSize(1);

		assertThatThrownBy(() -> hydrated.updateStatus(secretId, "RESOLVED"))
				.isInstanceOf(WorktreeException.class)
				.extracting(ex -> ((WorktreeException) ex).getStatus())
				.isEqualTo(HttpStatus.CONFLICT);

		assertThatThrownBy(() -> hydrated.listViolations("BOGUS", null, null))
				.isInstanceOf(WorktreeException.class)
				.extracting(ex -> ((WorktreeException) ex).getStatus())
				.isEqualTo(HttpStatus.BAD_REQUEST);

		// Purge agent-1 via AgentDeletingEvent; agent-2 remains intact.
		hydrated.onAgentDeleting(new AgentDeletingEvent("agent-1", "c:/projects/repo", "c:/wt1"));
		assertThat(hydrated.listViolations(null, "agent-1", null)).isEmpty();
		assertThat(hydrated.listViolations(null, "agent-2", null)).hasSize(1);

		Integer agent1Rows = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM policy_violations WHERE agent_id = 'agent-1'",
				Integer.class
		);
		assertThat(agent1Rows).isZero();
	}

	@Test
	void throwsNotFoundForUnknownViolation() {
		PolicyViolationRegistry registry = new PolicyViolationRegistry(jdbcTemplate);
		assertThatThrownBy(() -> registry.getViolation("missing-id"))
				.isInstanceOf(WorktreeException.class)
				.extracting(ex -> ((WorktreeException) ex).getStatus())
				.isEqualTo(HttpStatus.NOT_FOUND);
	}

}

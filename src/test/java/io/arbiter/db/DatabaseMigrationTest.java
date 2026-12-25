package io.arbiter.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

class DatabaseMigrationTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("legacy-m3.db"));
		config.setDriverClassName("org.sqlite.JDBC");
		config.setMaximumPoolSize(1);
		dataSource = new HikariDataSource(config);
		jdbcTemplate = new JdbcTemplate(dataSource);
	}

	@AfterEach
	void tearDown() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	@Test
	void migratesLegacyMilestone3DatabaseIdempotentlyWithoutDataLoss() {
		jdbcTemplate.execute("""
				CREATE TABLE agents (
					agent_id TEXT PRIMARY KEY,
					repo_path TEXT NOT NULL,
					branch_name TEXT NOT NULL,
					worktree_path TEXT NOT NULL,
					status TEXT NOT NULL,
					created_at TEXT NOT NULL
				)
				""");
		jdbcTemplate.execute("""
				CREATE TABLE conflicts (
					conflict_id TEXT PRIMARY KEY,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					owner_agent_id TEXT NOT NULL,
					colliding_agent_id TEXT NOT NULL,
					owner_range TEXT NOT NULL,
					colliding_range TEXT NOT NULL,
					owner_diff TEXT,
					colliding_diff TEXT,
					status TEXT NOT NULL,
					detected_at TEXT NOT NULL,
					resolved_at TEXT
				)
				""");

		jdbcTemplate.update("""
				INSERT INTO conflicts (
					conflict_id, repo_path, file_path, owner_agent_id, colliding_agent_id,
					owner_range, colliding_range, owner_diff, colliding_diff, status, detected_at, resolved_at
				) VALUES ('c-legacy-1', 'c:/repo', 'AuthService.java', 'alpha', 'beta', '10-20', '15-25', 'd1', 'd2', 'OPEN', '2026-01-01T00:00:00Z', NULL)
				""");

		DatabaseInitializer initializer = new DatabaseInitializer(jdbcTemplate);
		initializer.run(new DefaultApplicationArguments());
		// Run a second time to verify idempotency.
		initializer.run(new DefaultApplicationArguments());

		List<String> conflictCols = jdbcTemplate.queryForList("PRAGMA table_info(conflicts);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(conflictCols).contains(
				"conflict_type", "symbol_name", "related_file_path", "severity"
		);

		Map<String, Object> legacyRow = jdbcTemplate.queryForMap(
				"SELECT * FROM conflicts WHERE conflict_id = 'c-legacy-1'"
		);
		assertThat(legacyRow.get("owner_agent_id")).isEqualTo("alpha");
		assertThat(legacyRow.get("conflict_type")).isEqualTo("LINE_HUNK");
		assertThat(legacyRow.get("severity")).isEqualTo("HIGH");
		assertThat(legacyRow.get("symbol_name")).isNull();
		assertThat(legacyRow.get("related_file_path")).isNull();

		List<String> symbolLeaseCols = jdbcTemplate.queryForList("PRAGMA table_info(symbol_leases);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(symbolLeaseCols).containsExactly(
				"symbol_lease_id", "agent_id", "repo_path", "file_path", "symbol_name", "symbol_kind",
				"signature", "param_count", "start_line", "end_line", "updated_at"
		);

		List<String> policyViolationCols = jdbcTemplate.queryForList("PRAGMA table_info(policy_violations);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(policyViolationCols).containsExactly(
				"violation_id", "agent_id", "repo_path", "file_path", "rule_type", "severity",
				"action", "detail", "redacted_snippet", "status", "fingerprint", "detected_at", "resolved_at"
		);

		List<String> editHistoryCols = jdbcTemplate.queryForList("PRAGMA table_info(agent_edit_history);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(editHistoryCols).containsExactly(
				"entry_id", "agent_id", "repo_path", "file_path", "content_hash", "diff_lines", "recorded_at"
		);

		List<String> mergeQueueCols = jdbcTemplate.queryForList("PRAGMA table_info(merge_queue_entries);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(mergeQueueCols).containsExactly(
				"entry_id", "repo_key", "repo_path", "agent_id", "branch_name", "base_branch",
				"status", "position", "blame_reason", "interacting_agent_id", "error_tail",
				"enqueued_at", "updated_at"
		);

		List<String> mergeRunsCols = jdbcTemplate.queryForList("PRAGMA table_info(merge_runs);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(mergeRunsCols).containsExactly(
				"run_id", "repo_key", "base_branch", "started_at", "finished_at", "verify_command",
				"pre_merge_snapshot_ref", "merged_agent_ids_json", "blamed_agent_ids_json",
				"bisect_steps_json", "summary"
		);

		List<String> auditCols = jdbcTemplate.queryForList("PRAGMA table_info(audit_ledger);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(auditCols).containsExactly(
				"seq_id", "entry_id", "timestamp", "repo_key", "agent_id", "actor",
				"action", "outcome", "resource_ref", "details_json", "prev_hash", "entry_hash"
		);
	}

}

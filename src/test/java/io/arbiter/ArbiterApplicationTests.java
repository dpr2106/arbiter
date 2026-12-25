package io.arbiter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ArbiterApplicationTests {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-test.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Test
	void sqliteWalAndAgentsTableAreInitialized() {
		String journalMode = jdbcTemplate.queryForObject("PRAGMA journal_mode;", String.class);
		Integer busyTimeout = jdbcTemplate.queryForObject("PRAGMA busy_timeout;", Integer.class);
		Integer foreignKeys = jdbcTemplate.queryForObject("PRAGMA foreign_keys;", Integer.class);

		assertThat(journalMode).isEqualToIgnoringCase("wal");
		assertThat(busyTimeout).isEqualTo(5000);
		assertThat(foreignKeys).isEqualTo(1);

		List<Map<String, Object>> columns = jdbcTemplate.queryForList("PRAGMA table_info(agents);");
		List<String> columnNames = columns.stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(columnNames).containsExactly(
				"agent_id", "repo_path", "branch_name", "worktree_path", "status", "created_at"
		);

		List<String> leaseCols = jdbcTemplate.queryForList("PRAGMA table_info(leases);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(leaseCols).containsExactly(
				"lease_id", "agent_id", "repo_path", "file_path", "start_line", "end_line", "acquired_at", "updated_at",
				"diff_snippet"
		);

		List<String> conflictCols = jdbcTemplate.queryForList("PRAGMA table_info(conflicts);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(conflictCols).containsExactly(
				"conflict_id", "repo_path", "file_path", "owner_agent_id", "colliding_agent_id",
				"owner_range", "colliding_range", "owner_diff", "colliding_diff", "status", "detected_at", "resolved_at",
				"conflict_type", "symbol_name", "related_file_path", "severity"
		);

		List<String> symbolLeaseCols = jdbcTemplate.queryForList("PRAGMA table_info(symbol_leases);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(symbolLeaseCols).containsExactly(
				"symbol_lease_id", "agent_id", "repo_path", "file_path", "symbol_name", "symbol_kind",
				"signature", "param_count", "start_line", "end_line", "updated_at"
		);

		List<String> sigChangeCols = jdbcTemplate.queryForList("PRAGMA table_info(signature_changes);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(sigChangeCols).containsExactly(
				"signature_change_id", "agent_id", "repo_path", "file_path", "symbol_name", "qualified_name",
				"previous_signature", "current_signature", "previous_param_count", "current_param_count",
				"change_kind", "start_line", "end_line", "diff_snippet",
				"previous_min_param_count", "current_min_param_count"
		);

		List<String> depEdgeCols = jdbcTemplate.queryForList("PRAGMA table_info(dependency_edges);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(depEdgeCols).containsExactly(
				"edge_id", "repo_path", "caller_agent_id", "caller_file_path", "callee_file_path",
				"symbol_name", "arg_count", "line_number", "diff_snippet"
		);

		List<String> eventCols = jdbcTemplate.queryForList("PRAGMA table_info(events);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(eventCols).containsExactly(
				"event_id", "seq", "type", "agent_id", "conflict_id", "repo_path", "file_path",
				"message", "latency_ms", "timestamp", "metadata_json"
		);

		List<String> snapshotCols = jdbcTemplate.queryForList("PRAGMA table_info(snapshots);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(snapshotCols).containsExactly(
				"snapshot_id", "agent_id", "repo_path", "git_ref", "reason", "created_at", "file_summary"
		);

		List<String> suppressionCols = jdbcTemplate.queryForList("PRAGMA table_info(resolved_suppressions);").stream()
				.map(row -> String.valueOf(row.get("name")))
				.toList();
		assertThat(suppressionCols).containsExactly(
				"suppression_id", "repo_path", "file_path", "related_file_path", "symbol_name",
				"conflict_type", "owner_agent_id", "colliding_agent_id", "fingerprint", "created_at"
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

	@Test
	void ensureStorageDirectoriesCreatesWorktreesDirectory(@TempDir Path dir) {
		Path worktrees = dir.resolve(".arbiter").resolve("worktrees");
		ArbiterApplication.ensureStorageDirectories(worktrees);
		assertThat(Files.isDirectory(worktrees)).isTrue();
	}

}

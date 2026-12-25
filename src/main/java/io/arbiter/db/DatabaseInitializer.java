package io.arbiter.db;

import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Initializes SQLite connection PRAGMAs (WAL mode, busy timeout, foreign keys),
 * creates core schema tables, and applies idempotent column migrations.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DatabaseInitializer implements ApplicationRunner {

	private final JdbcTemplate jdbcTemplate;

	public DatabaseInitializer(JdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = jdbcTemplate;
	}

	@Override
	public void run(ApplicationArguments args) {
		executePragma("PRAGMA journal_mode=WAL;");
		executePragma("PRAGMA busy_timeout=5000;");
		executePragma("PRAGMA foreign_keys=ON;");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS agents (
					agent_id TEXT PRIMARY KEY,
					repo_path TEXT NOT NULL,
					branch_name TEXT NOT NULL,
					worktree_path TEXT NOT NULL,
					status TEXT NOT NULL,
					created_at TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS leases (
					lease_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					start_line INTEGER NOT NULL,
					end_line INTEGER NOT NULL,
					acquired_at TEXT NOT NULL,
					updated_at TEXT NOT NULL,
					FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE
				)
				""");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS conflicts (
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

		migrateConflictsColumns();
		migrateLeasesColumns();

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS resolved_suppressions (
					suppression_id TEXT PRIMARY KEY,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					related_file_path TEXT,
					symbol_name TEXT,
					conflict_type TEXT NOT NULL,
					owner_agent_id TEXT NOT NULL,
					colliding_agent_id TEXT NOT NULL,
					fingerprint TEXT NOT NULL,
					created_at TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_resolved_suppressions_lookup ON resolved_suppressions(repo_path, conflict_type, fingerprint)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS symbol_leases (
					symbol_lease_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					symbol_name TEXT NOT NULL,
					symbol_kind TEXT NOT NULL,
					signature TEXT NOT NULL,
					param_count INTEGER NOT NULL,
					start_line INTEGER NOT NULL,
					end_line INTEGER NOT NULL,
					updated_at TEXT NOT NULL,
					FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_symbol_leases_repo_file ON symbol_leases(repo_path, file_path)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS signature_changes (
					signature_change_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					symbol_name TEXT NOT NULL,
					qualified_name TEXT NOT NULL,
					previous_signature TEXT NOT NULL,
					current_signature TEXT,
					previous_param_count INTEGER NOT NULL,
					current_param_count INTEGER NOT NULL,
					change_kind TEXT NOT NULL,
					start_line INTEGER NOT NULL,
					end_line INTEGER NOT NULL,
					diff_snippet TEXT,
					previous_min_param_count INTEGER NOT NULL DEFAULT 0,
					current_min_param_count INTEGER NOT NULL DEFAULT 0,
					FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE
				)
				""");

		migrateSignatureChangesColumns();

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_sig_changes_repo_agent ON signature_changes(repo_path, agent_id)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS dependency_edges (
					edge_id TEXT PRIMARY KEY,
					repo_path TEXT NOT NULL,
					caller_agent_id TEXT NOT NULL,
					caller_file_path TEXT NOT NULL,
					callee_file_path TEXT,
					symbol_name TEXT NOT NULL,
					arg_count INTEGER NOT NULL,
					line_number INTEGER NOT NULL,
					diff_snippet TEXT,
					FOREIGN KEY (caller_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_dep_edges_repo_agent ON dependency_edges(repo_path, caller_agent_id)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS events (
					event_id TEXT PRIMARY KEY,
					seq INTEGER NOT NULL,
					type TEXT NOT NULL,
					agent_id TEXT,
					conflict_id TEXT,
					repo_path TEXT,
					file_path TEXT,
					message TEXT NOT NULL,
					latency_ms INTEGER,
					timestamp TEXT NOT NULL,
					metadata_json TEXT
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_events_seq ON events(seq)");
		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_events_agent_seq ON events(agent_id, seq)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS snapshots (
					snapshot_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					git_ref TEXT NOT NULL,
					reason TEXT NOT NULL,
					created_at TEXT NOT NULL,
					file_summary TEXT
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_agent ON snapshots(agent_id, created_at)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS policy_violations (
					violation_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					file_path TEXT,
					rule_type TEXT NOT NULL,
					severity TEXT NOT NULL,
					action TEXT NOT NULL,
					detail TEXT NOT NULL,
					redacted_snippet TEXT,
					status TEXT NOT NULL DEFAULT 'OPEN',
					fingerprint TEXT NOT NULL,
					detected_at TEXT NOT NULL,
					resolved_at TEXT
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_policy_violations_repo_status ON policy_violations(repo_path, status)");
		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_policy_violations_agent ON policy_violations(agent_id)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS agent_edit_history (
					entry_id TEXT PRIMARY KEY,
					agent_id TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					file_path TEXT NOT NULL,
					content_hash TEXT NOT NULL,
					diff_lines INTEGER NOT NULL,
					recorded_at TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_agent_edit_history_lookup ON agent_edit_history(agent_id, file_path, recorded_at)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS merge_queue_entries (
					entry_id TEXT PRIMARY KEY,
					repo_key TEXT NOT NULL,
					repo_path TEXT NOT NULL,
					agent_id TEXT NOT NULL,
					branch_name TEXT NOT NULL,
					base_branch TEXT NOT NULL,
					status TEXT NOT NULL,
					position INTEGER NOT NULL,
					blame_reason TEXT,
					interacting_agent_id TEXT,
					error_tail TEXT,
					enqueued_at TEXT NOT NULL,
					updated_at TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_merge_queue_repo_status ON merge_queue_entries(repo_key, status, position)");
		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_merge_queue_branch ON merge_queue_entries(repo_key, branch_name, status)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS merge_runs (
					run_id TEXT PRIMARY KEY,
					repo_key TEXT NOT NULL,
					base_branch TEXT NOT NULL,
					started_at TEXT NOT NULL,
					finished_at TEXT NOT NULL,
					verify_command TEXT NOT NULL,
					pre_merge_snapshot_ref TEXT,
					merged_agent_ids_json TEXT NOT NULL,
					blamed_agent_ids_json TEXT NOT NULL,
					bisect_steps_json TEXT NOT NULL,
					summary TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_merge_runs_repo ON merge_runs(repo_key, started_at DESC)");

		jdbcTemplate.execute("""
				CREATE TABLE IF NOT EXISTS audit_ledger (
					seq_id INTEGER PRIMARY KEY,
					entry_id TEXT NOT NULL UNIQUE,
					timestamp TEXT NOT NULL,
					repo_key TEXT NOT NULL,
					agent_id TEXT,
					actor TEXT NOT NULL,
					action TEXT NOT NULL,
					outcome TEXT NOT NULL,
					resource_ref TEXT,
					details_json TEXT NOT NULL,
					prev_hash TEXT NOT NULL,
					entry_hash TEXT NOT NULL
				)
				""");

		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_audit_ledger_repo ON audit_ledger(repo_key, seq_id DESC)");
		jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_audit_ledger_agent ON audit_ledger(agent_id, seq_id DESC)");
	}

	private void migrateConflictsColumns() {
		Set<String> existingColumns = listTableColumns("conflicts");
		addColumnIfMissing("conflicts", existingColumns, "conflict_type", "TEXT NOT NULL DEFAULT 'LINE_HUNK'");
		addColumnIfMissing("conflicts", existingColumns, "symbol_name", "TEXT");
		addColumnIfMissing("conflicts", existingColumns, "related_file_path", "TEXT");
		addColumnIfMissing("conflicts", existingColumns, "severity", "TEXT NOT NULL DEFAULT 'HIGH'");
	}

	private void migrateLeasesColumns() {
		Set<String> existingColumns = listTableColumns("leases");
		addColumnIfMissing("leases", existingColumns, "diff_snippet", "TEXT");
	}

	private void migrateSignatureChangesColumns() {
		Set<String> existingColumns = listTableColumns("signature_changes");
		addColumnIfMissing("signature_changes", existingColumns, "previous_min_param_count", "INTEGER NOT NULL DEFAULT 0");
		addColumnIfMissing("signature_changes", existingColumns, "current_min_param_count", "INTEGER NOT NULL DEFAULT 0");
	}

	private Set<String> listTableColumns(String tableName) {
		return new HashSet<>(jdbcTemplate.query(
				"PRAGMA table_info(" + tableName + ");",
				(rs, rowNum) -> rs.getString("name").toLowerCase(Locale.ROOT)
		));
	}

	private void addColumnIfMissing(String tableName, Set<String> existingColumns, String columnName, String definition) {
		if (!existingColumns.contains(columnName.toLowerCase(Locale.ROOT))) {
			jdbcTemplate.execute("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + definition);
		}
	}

	private void executePragma(String sql) {
		jdbcTemplate.execute((Statement stmt) -> {
			stmt.execute(sql);
			return null;
		});
	}

}

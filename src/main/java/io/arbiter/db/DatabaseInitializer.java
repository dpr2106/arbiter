package io.arbiter.db;

import java.sql.Statement;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Initializes SQLite connection PRAGMAs (WAL mode, busy timeout, foreign keys)
 * and ensures core schema tables exist on application startup.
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
	}

	private void executePragma(String sql) {
		jdbcTemplate.execute((Statement stmt) -> {
			stmt.execute(sql);
			return null;
		});
	}

}

package io.arbiter.db;

import java.sql.Statement;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Initializes SQLite connection PRAGMAs (WAL mode, busy timeout, foreign keys)
 * and ensures core schema tables exist on application startup.
 */
@Component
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
	}

	private void executePragma(String sql) {
		jdbcTemplate.execute((Statement stmt) -> {
			stmt.execute(sql);
			return null;
		});
	}

}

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
	}

	@Test
	void ensureStorageDirectoriesCreatesWorktreesDirectory(@TempDir Path dir) {
		Path worktrees = dir.resolve(".arbiter").resolve("worktrees");
		ArbiterApplication.ensureStorageDirectories(worktrees);
		assertThat(Files.isDirectory(worktrees)).isTrue();
	}

}

package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.arbiter.db.DatabaseInitializer;
import io.arbiter.semantic.SignatureChange.ChangeKind;
import io.arbiter.worktree.AgentDeletingEvent;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

class SymbolLeaseRegistryTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("symbol-lease-test.db"));
		config.setDriverClassName("org.sqlite.JDBC");
		config.setMaximumPoolSize(1);
		dataSource = new HikariDataSource(config);
		jdbcTemplate = new JdbcTemplate(dataSource);
		new DatabaseInitializer(jdbcTemplate).run(new DefaultApplicationArguments());

		jdbcTemplate.update(
				"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES ('agent-1', 'C:\\repo', 'arbiter/agent-1', 'C:\\wt1', 'ACTIVE', '2026-01-01T00:00:00Z')"
		);
		jdbcTemplate.update(
				"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES ('agent-2', 'c:/repo', 'arbiter/agent-2', 'C:\\wt2', 'ACTIVE', '2026-01-01T00:00:01Z')"
		);
	}

	@AfterEach
	void tearDown() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	@Test
	void persistsHydratesFromSqliteAndPurgesOnAgentDeletion() {
		SymbolLeaseRegistry first = new SymbolLeaseRegistry(jdbcTemplate);
		SymbolDefinition sym = new SymbolDefinition(
				"AuthService.authenticate",
				"authenticate",
				"AuthService",
				SymbolKind.METHOD,
				"authenticate(String, String)",
				List.of("String", "String"),
				2,
				10,
				25
		);
		first.replaceAgentFileSymbolLeases("agent-1", "C:\\repo", "src\\AuthService.java", List.of(sym), "diff-a");
		first.replaceAgentSignatureChangesAndDependencies(
				"agent-1",
				"c:/repo",
				List.of(new SignatureChange(
						"src/AuthService.java", "authenticate", "AuthService.authenticate",
						"authenticate(String, String)", "authenticate(String, String, boolean)",
						2, 3, ChangeKind.MODIFIED, 10, 25
				)),
				List.of(new DependencyEdge(
						"c:/repo", "agent-1", "src/AuthService.java", null, "hash", 1, 15
				))
		);

		assertThat(first.listSymbolLeases("c:/repo")).hasSize(1);
		assertThat(first.hasSignatureChange("agent-1", "C:\\repo", "authenticate")).isTrue();
		assertThat(first.listDependencyEdges(null)).hasSize(1);

		// Hydrate fresh registry instance from SQLite.
		SymbolLeaseRegistry hydrated = new SymbolLeaseRegistry(jdbcTemplate);
		assertThat(hydrated.listSymbolLeases(null)).isEmpty();
		hydrated.hydrateFromDatabase();

		List<SymbolLeaseRecord> loaded = hydrated.listSymbolLeases("c:/repo");
		assertThat(loaded).hasSize(1);
		assertThat(loaded.getFirst().symbolName()).isEqualTo("AuthService.authenticate");
		assertThat(loaded.getFirst().filePath()).isEqualTo("src/AuthService.java");
		assertThat(hydrated.findOtherAgentSymbolLeasesForFile("agent-2", "c:/repo", "src/AuthService.java"))
				.hasSize(1);

		// Purge via AgentDeletingEvent removes both in-memory and SQLite rows.
		first.onAgentDeleting(new AgentDeletingEvent("agent-1", "c:/repo", "c:/wt1"));
		assertThat(first.listSymbolLeases(null)).isEmpty();
		assertThat(first.listSignatureChanges(null)).isEmpty();
		assertThat(first.listDependencyEdges(null)).isEmpty();
		Integer rowsLeft = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM symbol_leases WHERE agent_id = 'agent-1'",
				Integer.class
		);
		assertThat(rowsLeft).isZero();
	}

}

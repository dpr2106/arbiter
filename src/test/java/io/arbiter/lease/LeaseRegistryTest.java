package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.arbiter.db.DatabaseInitializer;
import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

class LeaseRegistryTest {

	@TempDir
	Path tempDir;

	private HikariDataSource dataSource;
	private JdbcTemplate jdbcTemplate;

	@BeforeEach
	void setUp() {
		HikariConfig config = new HikariConfig();
		config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("lease-test.db"));
		config.setDriverClassName("org.sqlite.JDBC");
		config.setMaximumPoolSize(1);
		dataSource = new HikariDataSource(config);
		jdbcTemplate = new JdbcTemplate(dataSource);
		new DatabaseInitializer(jdbcTemplate).run(new DefaultApplicationArguments());

		insertActiveAgent("agent-1", "C:\\foo\\repo");
		insertActiveAgent("agent-2", "c:/foo/repo");
	}

	@AfterEach
	void tearDown() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	@Test
	void allowsNonOverlappingAndFlagsOverlappingWithLineBuffer() {
		LeaseRegistry registry = new LeaseRegistry(jdbcTemplate, 3);

		LeaseCheckResponse r1 = registry.checkAndAcquireLease(
				new LeaseCheckRequest("agent-1", "C:\\foo\\repo", "src\\App.java", 10, 20)
		);
		assertThat(r1.decision()).isEqualTo("ALLOWED");

		// Within buffer=3 of 10..20 (20 + 3 = 23) -> CONFLICT
		LeaseCheckResponse r2 = registry.checkAndAcquireLease(
				new LeaseCheckRequest("agent-2", "c:/foo/repo", "src/App.java", 23, 30)
		);
		assertThat(r2.decision()).isEqualTo("CONFLICT");
		assertThat(r2.conflict().ownerAgentId()).isEqualTo("agent-1");
		assertThat(r2.conflict().ownerRange()).isEqualTo("10-20");

		// Outside buffer=3 (24 > 20 + 3) -> ALLOWED
		LeaseCheckResponse r3 = registry.checkAndAcquireLease(
				new LeaseCheckRequest("agent-2", "c:/foo/repo", "src/App.java", 24, 30)
		);
		assertThat(r3.decision()).isEqualTo("ALLOWED");
		assertThat(registry.listLeases()).hasSize(2);
	}

	@Test
	void normalizesWindowsAndUnixStylePathsToSameLeaseKey() {
		LeaseRegistry registry = new LeaseRegistry(jdbcTemplate, 0);

		LeaseCheckResponse first = registry.checkAndAcquireLease(
				new LeaseCheckRequest("agent-1", "C:\\foo\\repo", "C:\\foo\\repo\\Bar.java", 1, 5)
		);
		assertThat(first.decision()).isEqualTo("ALLOWED");
		assertThat(first.lease().repoPath()).isEqualTo("c:/foo/repo");
		assertThat(first.lease().filePath()).isEqualTo("Bar.java");

		LeaseCheckResponse second = registry.checkAndAcquireLease(
				new LeaseCheckRequest("agent-2", "c:/foo/repo/", "c:/foo/repo/bar.java", 3, 4)
		);
		assertThat(second.decision()).isEqualTo("CONFLICT");
		assertThat(second.conflict().ownerAgentId()).isEqualTo("agent-1");
	}

	@Test
	void hydratesPersistedLeasesFromSqliteOnStartup() {
		LeaseRegistry firstInstance = new LeaseRegistry(jdbcTemplate, 0);
		LeaseCheckResponse acquired = firstInstance.checkAndAcquireLease(
				new LeaseCheckRequest("agent-1", "C:\\foo\\repo", "src/Main.java", 5, 15)
		);
		assertThat(acquired.decision()).isEqualTo("ALLOWED");

		LeaseRegistry restartedInstance = new LeaseRegistry(jdbcTemplate, 0);
		assertThat(restartedInstance.listLeases()).isEmpty();
		restartedInstance.hydrateFromDatabase();

		assertThat(restartedInstance.listLeases()).hasSize(1);
		LeaseCheckResponse colliding = restartedInstance.checkAndAcquireLease(
				new LeaseCheckRequest("agent-2", "c:/foo/repo", "src/Main.java", 10, 12)
		);
		assertThat(colliding.decision()).isEqualTo("CONFLICT");
		assertThat(colliding.conflict().ownerAgentId()).isEqualTo("agent-1");
	}

	@Test
	void deduplicatesOpenConflictsAcrossRepeatedSyncTicks() {
		LeaseRegistry registry = new LeaseRegistry(jdbcTemplate, 0);

		registry.syncAgentWatchedChanges("agent-1", "C:\\foo\\repo", List.of(
				new ParsedFileChange("src/Main.java", List.of(new LineRange(10, 15)), "diff-1")
		));

		List<ParsedFileChange> collidingEdit = List.of(
				new ParsedFileChange("src/Main.java", List.of(new LineRange(12, 14)), "diff-2")
		);
		registry.syncAgentWatchedChanges("agent-2", "c:/foo/repo", collidingEdit);
		registry.syncAgentWatchedChanges("agent-2", "c:/foo/repo", collidingEdit);

		List<ConflictRecord> conflicts = registry.listConflicts("OPEN");
		assertThat(conflicts).hasSize(1);
		assertThat(conflicts.getFirst().ownerAgentId()).isEqualTo("agent-1");
		assertThat(conflicts.getFirst().collidingAgentId()).isEqualTo("agent-2");
		assertThat(conflicts.getFirst().ownerDiff()).isEqualTo("diff-1");
		assertThat(conflicts.getFirst().collidingDiff()).isEqualTo("diff-2");
	}

	@Test
	void handlesConcurrentLeaseRequestsSafely() throws Exception {
		int threadCount = 8;
		for (int i = 3; i <= threadCount; i++) {
			insertActiveAgent("agent-" + i, "C:\\foo\\repo");
		}
		LeaseRegistry registry = new LeaseRegistry(jdbcTemplate, 0);

		List<LeaseCheckResponse> responses = new ArrayList<>();
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Callable<LeaseCheckResponse>> tasks = new ArrayList<>();
			for (int i = 1; i <= threadCount; i++) {
				String agentId = "agent-" + i;
				tasks.add(() -> registry.checkAndAcquireLease(
						new LeaseCheckRequest(agentId, "C:\\foo\\repo", "src/Shared.java", 1, 20)
				));
			}
			for (Future<LeaseCheckResponse> future : pool.invokeAll(tasks)) {
				responses.add(future.get());
			}
		}

		long allowedCount = responses.stream().filter(r -> "ALLOWED".equals(r.decision())).count();
		long conflictCount = responses.stream().filter(r -> "CONFLICT".equals(r.decision())).count();
		assertThat(allowedCount).isEqualTo(1);
		assertThat(conflictCount).isEqualTo(threadCount - 1);
		assertThat(registry.listLeases()).hasSize(1);
	}

	@Test
	void normalizesLogicalDrivePathsWithDotSegmentsAndTrailingSlashes() {
		assertThat(LeaseRegistry.normalizeLogicalDrivePath("C:/foo/./bar/../repo/")).isEqualTo("C:/foo/repo");
		assertThat(LeaseRegistry.normalizeLogicalDrivePath("C:/../../repo")).isEqualTo("C:/repo");
		assertThat(LeaseRegistry.normalizeLogicalDrivePath("c:/")).isEqualTo("c:/");
	}

	private void insertActiveAgent(String agentId, String repoPath) {
		jdbcTemplate.update(
				"INSERT INTO agents (agent_id, repo_path, branch_name, worktree_path, status, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', '2026-01-01T00:00:00Z')",
				agentId,
				repoPath,
				"arbiter/" + agentId,
				tempDir.resolve("wt-" + agentId).toString()
		);
	}

}

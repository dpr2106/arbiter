package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.events.EventBus;
import io.arbiter.runner.ConflictResolutionService;
import io.arbiter.runner.ResolveConflictRequest;
import io.arbiter.semantic.SemanticConflictAnalyzer;
import io.arbiter.semantic.SignatureDiffDetector;
import io.arbiter.semantic.SymbolExtractorRegistry;
import io.arbiter.semantic.SymbolLeaseRegistry;
import io.arbiter.worktree.AgentRecord;
import io.arbiter.worktree.CreateAgentRequest;
import io.arbiter.worktree.GitWorktreeService;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MarkResolvedRestartPersistenceTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-mark-resolved.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private LeaseRegistry leaseRegistry;

	@Autowired
	private WorktreeWatcherService watcherService;

	@Autowired
	private ConflictResolutionService resolutionService;

	@Autowired
	private EventBus eventBus;

	@Autowired
	private SymbolExtractorRegistry extractorRegistry;

	@Autowired
	private SignatureDiffDetector signatureDiffDetector;

	@Autowired
	private ApplicationEventPublisher eventPublisher;

	@Test
	void markResolvedSuppressionSurvivesServerRestartAndFreshRescan() throws Exception {
		Path repo = initRepo();
		AgentRecord agentA = gitWorktreeService.createAgent(new CreateAgentRequest("mr-a", repo.toString(), null));
		AgentRecord agentB = gitWorktreeService.createAgent(new CreateAgentRequest("mr-b", repo.toString(), null));
		try {
			Path fileA = Path.of(agentA.worktreePath(), "Service.java");
			Path fileB = Path.of(agentB.worktreePath(), "Service.java");

			Files.writeString(fileA, "public class Service {\n    int v() { return 10; }\n}\n", StandardCharsets.UTF_8);
			watcherService.triggerScan();

			Files.writeString(fileB, "public class Service {\n    int v() { return 20; }\n}\n", StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<ConflictRecord> openBeforeResolve = leaseRegistry.listConflicts("OPEN", null);
			assertThat(openBeforeResolve).hasSize(1);
			ConflictRecord conflict = openBeforeResolve.getFirst();

			// Resolve with MARK_RESOLVED and resume agentB so both remain ACTIVE across restart
			resolutionService.resolve(conflict.conflictId(), new ResolveConflictRequest("MARK_RESOLVED"));
			jdbcTemplate.update("UPDATE agents SET status = 'ACTIVE' WHERE agent_id = ?", agentB.agentId());
			assertThat(leaseRegistry.listConflicts("OPEN", null)).isEmpty();

			// Simulate full server restart: fresh LeaseRegistry + SymbolLeaseRegistry + WorktreeWatcherService
			LeaseRegistry restartedLeaseRegistry = new LeaseRegistry(jdbcTemplate, 0);
			restartedLeaseRegistry.hydrateFromDatabase();

			SymbolLeaseRegistry restartedSymbolRegistry = new SymbolLeaseRegistry(jdbcTemplate);
			restartedSymbolRegistry.hydrateFromDatabase();

			SemanticConflictAnalyzer restartedAnalyzer = new SemanticConflictAnalyzer(
					extractorRegistry, signatureDiffDetector, restartedSymbolRegistry, gitWorktreeService
			);
			WorktreeWatcherService restartedWatcher = new WorktreeWatcherService(
					gitWorktreeService,
					restartedLeaseRegistry,
					restartedAnalyzer,
					eventPublisher,
					2000L,
					false
			);

			restartedWatcher.triggerScan();
			restartedWatcher.triggerScan();

			List<ConflictRecord> reopened = restartedLeaseRegistry.listConflicts("OPEN", null);
			assertThat(reopened)
					.withFailMessage("MARK_RESOLVED conflict reopened after simulated server restart: %s", reopened)
					.isEmpty();

			Integer suppressionCount = jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM resolved_suppressions WHERE owner_agent_id = 'mr-a' OR colliding_agent_id = 'mr-a'",
					Integer.class
			);
			assertThat(suppressionCount).isEqualTo(1);
		} finally {
			gitWorktreeService.deleteAgent("mr-a");
			gitWorktreeService.deleteAgent("mr-b");
		}
		Integer remainingSuppressions = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM resolved_suppressions WHERE owner_agent_id = 'mr-a' OR colliding_agent_id = 'mr-a'",
				Integer.class
		);
		assertThat(remainingSuppressions).isZero();
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("mr-repo");
		Files.createDirectories(repo);
		Files.writeString(repo.resolve("Service.java"),
				"public class Service {\n    int v() { return 1; }\n}\n", StandardCharsets.UTF_8);
		runGit(repo, "init");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "arbiter@example.com");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init");
		return repo;
	}

	private static void runGit(Path dir, String... args) throws Exception {
		List<String> cmd = new java.util.ArrayList<>();
		cmd.add("git");
		cmd.addAll(List.of(args));
		Process process = new ProcessBuilder(cmd)
				.directory(dir.toFile())
				.redirectErrorStream(true)
				.start();
		try (InputStream is = process.getInputStream()) {
			is.readAllBytes();
		}
		boolean finished = process.waitFor(10, TimeUnit.SECONDS);
		assertThat(finished).isTrue();
		assertThat(process.exitValue()).isZero();
	}
}

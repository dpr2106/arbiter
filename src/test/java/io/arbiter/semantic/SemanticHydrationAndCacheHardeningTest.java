package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.ConflictRecord;
import io.arbiter.lease.LeaseRegistry;
import io.arbiter.lease.WorktreeWatcherService;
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
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SemanticHydrationAndCacheHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-sem-hydrate.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private WorktreeWatcherService watcherService;

	@Autowired
	private SymbolExtractorRegistry extractorRegistry;

	@Autowired
	private SignatureDiffDetector signatureDiffDetector;

	@Autowired
	private ApplicationEventPublisher eventPublisher;

	@Test
	void consecutiveScansHitParseCacheAndRestartHydratesSignatureChangesAndDependencyEdges() throws Exception {
		Path repo = initRepo();
		AgentRecord alpha = gitWorktreeService.createAgent(new CreateAgentRequest("hyd-alpha", repo.toString(), null));
		AgentRecord beta = gitWorktreeService.createAgent(new CreateAgentRequest("hyd-beta", repo.toString(), null));
		try {
			Path alphaAuth = Path.of(alpha.worktreePath(), "AuthService.java");
			String modifiedAuth = Files.readString(alphaAuth, StandardCharsets.UTF_8)
					.replace(
							"    public boolean authenticate(String user, String pass) {",
							"    public boolean authenticate(String user, String pass, boolean mfaVerified) {")
					.replace(
							"        return user != null && !user.isBlank();",
							"        return mfaVerified && user != null && !user.isBlank();");
			Files.writeString(alphaAuth, modifiedAuth, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			// Second edit in another file of alpha forces re-scan: AuthService.java must hit parse cache!
			long hitsBefore = extractorRegistry.cacheHits();
			Files.writeString(Path.of(alpha.worktreePath(), "Notes.txt"), "unchanged source scan\n",
					StandardCharsets.UTF_8);
			watcherService.triggerScan();
			long hitsAfter = extractorRegistry.cacheHits();
			assertThat(hitsAfter).isGreaterThan(hitsBefore);

			// Simulate restart against the existing SQLite DB with active modified worktrees.
			LeaseRegistry restartedLeases = new LeaseRegistry(jdbcTemplate, 0);
			restartedLeases.hydrateFromDatabase();

			SymbolLeaseRegistry restartedSymbols = new SymbolLeaseRegistry(jdbcTemplate);
			restartedSymbols.hydrateFromDatabase();

			SemanticConflictAnalyzer restartedAnalyzer = new SemanticConflictAnalyzer(
					extractorRegistry, signatureDiffDetector, restartedSymbols, gitWorktreeService
			);
			WorktreeWatcherService restartedWatcher = new WorktreeWatcherService(
					gitWorktreeService, restartedLeases, restartedAnalyzer, eventPublisher, 2000L, false
			);
			restartedWatcher.run(new DefaultApplicationArguments());

			// Signature change and symbol state must be hydrated on startup before any new edit arrives.
			SymbolGraphSnapshot hydratedGraph = restartedSymbols.snapshotGraph(repo.toString(), extractorRegistry);
			assertThat(hydratedGraph.signatureChanges())
					.withFailMessage("Signature changes were lost across restart hydration!")
					.anyMatch(sc -> sc.qualifiedName().equals("AuthService.authenticate") && sc.previousParamCount() == 2);

			// Now beta (created after alpha) calls old 2-arg authenticate -> alpha must remain owner, beta colliding.
			Path betaOrder = Path.of(beta.worktreePath(), "OrderController.java");
			String modifiedOrder = Files.readString(betaOrder, StandardCharsets.UTF_8).replace(
					"        return \"created:\" + sku;",
					"        boolean ok = authService.authenticate(\"u\", \"p\");\n        return ok ? sku : \"denied\";");
			Files.writeString(betaOrder, modifiedOrder, StandardCharsets.UTF_8);
			restartedWatcher.triggerScan();

			List<ConflictRecord> drifts = restartedLeases.listConflicts("OPEN", "SIGNATURE_DRIFT");
			assertThat(drifts).hasSize(1);
			assertThat(drifts.getFirst().ownerAgentId()).isEqualTo("hyd-alpha");
			assertThat(drifts.getFirst().collidingAgentId()).isEqualTo("hyd-beta");
			assertThat(drifts.getFirst().ownerDiff()).isNotBlank();
			assertThat(drifts.getFirst().collidingDiff()).isNotBlank();
		} finally {
			gitWorktreeService.deleteAgent("hyd-alpha");
			gitWorktreeService.deleteAgent("hyd-beta");
		}

		Integer remainingSigChanges = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM signature_changes WHERE agent_id IN ('hyd-alpha', 'hyd-beta')",
				Integer.class
		);
		Integer remainingDepEdges = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM dependency_edges WHERE caller_agent_id IN ('hyd-alpha', 'hyd-beta')",
				Integer.class
		);
		assertThat(remainingSigChanges).isZero();
		assertThat(remainingDepEdges).isZero();
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("hyd-repo");
		Files.createDirectories(repo);
		Files.writeString(repo.resolve("AuthService.java"), String.join("\n",
				"public class AuthService {",
				"    public boolean authenticate(String user, String pass) {",
				"        return user != null && !user.isBlank();",
				"    }",
				"}") + "\n", StandardCharsets.UTF_8);
		Files.writeString(repo.resolve("OrderController.java"), String.join("\n",
				"public class OrderController {",
				"    private final AuthService authService = new AuthService();",
				"    public String createOrder(String sku) {",
				"        return \"created:\" + sku;",
				"    }",
				"}") + "\n", StandardCharsets.UTF_8);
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

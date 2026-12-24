package io.arbiter.worktree;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConcurrencyRaceHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-race.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@AfterEach
	void cleanup() throws Exception {
		post("/api/demo/reset", "");
	}

	@Test
	void eightConcurrentSameAgentCreatesReturnOne201AndSeven409WithoutLeftovers() throws Exception {
		Path repo = initRepo();
		String payload = objectMapper.writeValueAsString(new CreateAgentRequest("race-agent", repo.toString(), null));
		int threads = 8;
		CountDownLatch startGate = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>();

		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Callable<Integer>> tasks = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				tasks.add(() -> {
					startGate.await();
					return post("/api/agents", payload).statusCode();
				});
			}
			List<Future<Integer>> futures = tasks.stream().map(executor::submit).toList();
			startGate.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}
		}

		try {
			assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
			assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1);
			assertThat(statuses).doesNotContain(500);
		} finally {
			deleteAgent("race-agent");
		}

		assertThat(Files.exists(tempDir.resolve("worktrees").resolve("race-agent"))).isFalse();
		assertThat(branchExists(repo, "arbiter/race-agent")).isFalse();
	}

	@Test
	void fiveConcurrentDemoStartsReturnOne201AndFour409() throws Exception {
		int threads = 5;
		CountDownLatch startGate = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>();

		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Callable<Integer>> tasks = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				tasks.add(() -> {
					startGate.await();
					return post("/api/demo/start", "").statusCode();
				});
			}
			List<Future<Integer>> futures = tasks.stream().map(executor::submit).toList();
			startGate.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}
		}

		assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
		assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1);
		assertThat(statuses).doesNotContain(500);
	}

	@Test
	void rollsBackWorktreeAndBranchIfPersistenceThrowsUnexpectedRuntimeException() throws Exception {
		Path repo = initRepo();
		JdbcTemplate failingInsertTemplate = new JdbcTemplate(jdbcTemplate.getDataSource()) {
			@Override
			public int update(String sql, Object... args) {
				if (sql.contains("INSERT INTO agents")) {
					throw new IllegalStateException("simulated unexpected persistence failure");
				}
				return super.update(sql, args);
			}
		};
		GitWorktreeService serviceWithFailure = new GitWorktreeService(
				failingInsertTemplate,
				tempDir.resolve("worktrees").toString(),
				30000L
		);

		assertThatThrownBy(() -> serviceWithFailure.createAgent(
				new CreateAgentRequest("orphan-check", repo.toString(), null)))
				.isInstanceOf(RuntimeException.class);

		assertThat(Files.exists(tempDir.resolve("worktrees").resolve("orphan-check"))).isFalse();
		assertThat(branchExists(repo, "arbiter/orphan-check")).isFalse();
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("race-repo-" + System.nanoTime());
		Files.createDirectories(repo);
		Files.writeString(repo.resolve("README.md"), "# Race\n", StandardCharsets.UTF_8);
		runGit(repo, "init");
		runGit(repo, "config", "user.name", "Arbiter Test");
		runGit(repo, "config", "user.email", "arbiter@example.com");
		runGit(repo, "add", ".");
		runGit(repo, "commit", "-m", "init");
		return repo;
	}

	private boolean branchExists(Path repo, String branchName) throws Exception {
		Process process = new ProcessBuilder("git", "show-ref", "--verify", "--quiet", "refs/heads/" + branchName)
				.directory(repo.toFile())
				.redirectErrorStream(true)
				.start();
		try (InputStream is = process.getInputStream()) {
			is.readAllBytes();
		}
		assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
		return process.exitValue() == 0;
	}

	private void deleteAgent(String agentId) throws Exception {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + "/api/agents/" + agentId))
				.DELETE()
				.build();
		httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, String jsonBody) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(jsonBody))
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static void runGit(Path dir, String... args) throws Exception {
		List<String> cmd = new ArrayList<>();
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

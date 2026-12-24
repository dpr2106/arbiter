package io.arbiter.snapshot;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.LeaseRecord;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SnapshotRestoreHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-snap-restore.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private SnapshotService snapshotService;

	@Autowired
	private LeaseRegistry leaseRegistry;

	@Autowired
	private WorktreeWatcherService watcherService;

	@Test
	void restoringSnapshotRemovesPostSnapshotUntrackedFilesAndPhantomLeases() throws Exception {
		Path repo = initRepo();
		AgentRecord agent = gitWorktreeService.createAgent(new CreateAgentRequest("snap-agent", repo.toString(), null));
		try {
			Path wt = Path.of(agent.worktreePath());
			Path fileA = wt.resolve("A.java");
			String s1Content = "public class A {\n    int v() { return 10; }\n}\n";
			Files.writeString(fileA, s1Content, StandardCharsets.UTF_8);
			watcherService.triggerScan();

			SnapshotRecord s1 = snapshotService.createSnapshot(agent.agentId(), "checkpoint-s1");

			// Post-snapshot mutations: modify A.java and create brand-new untracked files
			Files.writeString(fileA, "public class A {\n    int v() { return 999; }\n}\n", StandardCharsets.UTF_8);
			Path extra = wt.resolve("Extra.java");
			Path nestedExtra = wt.resolve("tmp").resolve("NestedExtra.java");
			Files.createDirectories(nestedExtra.getParent());
			Files.writeString(extra, "public class Extra {}\n", StandardCharsets.UTF_8);
			Files.writeString(nestedExtra, "public class NestedExtra {}\n", StandardCharsets.UTF_8);
			watcherService.triggerScan();

			assertThat(leaseRegistry.listLeases())
					.extracting(LeaseRecord::filePath)
					.contains("A.java", "Extra.java", "tmp/NestedExtra.java");

			snapshotService.restoreSnapshot(agent.agentId(), s1.snapshotId());

			assertThat(Files.readString(fileA, StandardCharsets.UTF_8)).isEqualTo(s1Content);
			assertThat(Files.exists(extra))
					.withFailMessage("Post-snapshot untracked file Extra.java survived snapshot restore!")
					.isFalse();
			assertThat(Files.exists(nestedExtra))
					.withFailMessage("Post-snapshot nested untracked file tmp/NestedExtra.java survived snapshot restore!")
					.isFalse();
			assertThat(Files.exists(wt.resolve(".git"))).isTrue();
			assertThat(leaseRegistry.listLeases())
					.extracting(LeaseRecord::filePath)
					.containsExactly("A.java");

			watcherService.triggerScan();
			assertThat(leaseRegistry.listLeases())
					.extracting(LeaseRecord::filePath)
					.containsExactly("A.java");
		} finally {
			gitWorktreeService.deleteAgent(agent.agentId());
		}
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("snap-repo");
		Files.createDirectories(repo);
		Files.writeString(repo.resolve("A.java"), "public class A {\n    int v() { return 1; }\n}\n", StandardCharsets.UTF_8);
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

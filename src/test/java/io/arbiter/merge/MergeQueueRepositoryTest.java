package io.arbiter.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.arbiter.db.DatabaseInitializer;
import io.arbiter.policy.ArbiterPolicyConfig;
import io.arbiter.policy.ArbiterPolicyLoader;
import io.arbiter.worktree.WorktreeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class MergeQueueRepositoryTest {

	@Test
	void enqueueAssignsMonotonicPositionsRejectsActiveDuplicateAndPersistsRunsAcrossInstances(@TempDir Path tempDir)
			throws Exception {
		Path dbPath = tempDir.resolve("arbiter.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			ObjectMapper mapper = new ObjectMapper();
			MergeQueueRepository repo = new MergeQueueRepository(jdbc, mapper);

			Path repoDir = tempDir.resolve("sample-repo");
			Files.createDirectories(repoDir);

			MergeQueueEntry first = repo.enqueue(repoDir.toString(), "agent-1", "arbiter/agent-1", "main");
			MergeQueueEntry second = repo.enqueue(repoDir.toString(), "agent-2", "arbiter/agent-2", "main");

			assertThat(first.position()).isEqualTo(1);
			assertThat(first.status()).isEqualTo(MergeQueueStatus.QUEUED);
			assertThat(second.position()).isEqualTo(2);
			assertThat(repo.listQueuedBatch(repoDir.toString(), "main", 8)).hasSize(2);

			// Duplicate active branch rejected with 409 CONFLICT
			assertThatThrownBy(() -> repo.enqueue(repoDir.toString(), "agent-1", "arbiter/agent-1", "main"))
					.isInstanceOf(WorktreeException.class)
					.satisfies(ex -> assertThat(((WorktreeException) ex).getStatus()).isEqualTo(HttpStatus.CONFLICT));

			// Transition first to MERGED -> re-enqueueing same branch is now allowed
			MergeQueueEntry merged = repo.updateStatus(
					first.entryId(),
					MergeQueueStatus.MERGED,
					null,
					null,
					null
			);
			assertThat(merged.status()).isEqualTo(MergeQueueStatus.MERGED);

			MergeQueueEntry third = repo.enqueue(repoDir.toString(), "agent-1", "arbiter/agent-1", "main");
			assertThat(third.position()).isEqualTo(3);

			// Batch update
			repo.updateStatusesBatch(List.of(
					new MergeQueueRepository.StatusUpdate(
							second.entryId(),
							MergeQueueStatus.FAILED_VERIFICATION,
							"Build failed in bisection",
							null,
							"error: cannot find symbol"
					)
			));

			// Persist MergeRunRecord with bisect steps
			String now = Instant.now().toString();
			MergeRunRecord run = new MergeRunRecord(
					"run-1",
					first.repoKey(),
					"main",
					now,
					now,
					"javac -d out src/*.java",
					"refs/arbiter/snapshots/pre-merge-run-1",
					List.of("agent-1"),
					List.of("agent-2"),
					List.of(new BisectStepRecord(1, List.of("agent-1", "agent-2"), "BUILD_FAILED", 42L, "Batch failed")),
					"Merged 1, blamed 1"
			);
			repo.saveRun(run);

			// Re-instantiate repository against the same SQLite DB to verify persistence
			MergeQueueRepository reloaded = new MergeQueueRepository(jdbc, new ObjectMapper());
			List<MergeQueueEntry> filtered = reloaded.listEntries(
					repoDir.toString(),
					"main",
					MergeQueueStatus.FAILED_VERIFICATION
			);
			assertThat(filtered).hasSize(1);
			assertThat(filtered.getFirst().agentId()).isEqualTo("agent-2");
			assertThat(filtered.getFirst().blameReason()).isEqualTo("Build failed in bisection");
			assertThat(filtered.getFirst().errorTail()).isEqualTo("error: cannot find symbol");

			List<MergeRunRecord> runs = reloaded.listRuns(repoDir.toString(), 10);
			assertThat(runs).hasSize(1);
			assertThat(runs.getFirst().mergedAgentIds()).containsExactly("agent-1");
			assertThat(runs.getFirst().blamedAgentIds()).containsExactly("agent-2");
			assertThat(runs.getFirst().bisectSteps()).hasSize(1);
			assertThat(runs.getFirst().bisectSteps().getFirst().candidateAgentIds())
					.containsExactly("agent-1", "agent-2");
		} finally {
			ds.destroy();
		}
	}

	@Test
	void arbiterPolicyLoaderParsesOptionalMergeQueueAndPreservesBackwardCompatibility(@TempDir Path tempDir)
			throws Exception {
		ArbiterPolicyLoader loader = new ArbiterPolicyLoader();

		// Legacy YAML without mergeQueue section
		Path legacyRepo = tempDir.resolve("legacy-repo");
		Files.createDirectories(legacyRepo);
		Files.writeString(legacyRepo.resolve("arbiter.yml"), """
				diffBudget:
				  maxFilesPerAgent: 10
				""");
		ArbiterPolicyConfig legacyCfg = loader.load(legacyRepo);
		assertThat(legacyCfg.maxFilesPerAgent()).isEqualTo(10);
		assertThat(legacyCfg.mergeQueue().verifyCommand()).isNull();
		assertThat(legacyCfg.mergeQueue().verifyTimeoutSeconds()).isEqualTo(120);
		assertThat(legacyCfg.mergeQueue().maxBatchSize()).isEqualTo(8);
		assertThat(legacyCfg.mergeQueue().requireCleanPolicies()).isTrue();

		// YAML with custom mergeQueue section
		Path mqRepo = tempDir.resolve("mq-repo");
		Files.createDirectories(mqRepo);
		Files.writeString(mqRepo.resolve("arbiter.yml"), """
				mergeQueue:
				  verifyCommand: "mvnw.cmd test"
				  verifyTimeoutSeconds: 45
				  maxBatchSize: 4
				  requireCleanPolicies: false
				""");
		ArbiterPolicyConfig mqCfg = loader.load(mqRepo);
		assertThat(mqCfg.mergeQueue().verifyCommand()).isEqualTo("mvnw.cmd test");
		assertThat(mqCfg.mergeQueue().verifyTimeoutSeconds()).isEqualTo(45);
		assertThat(mqCfg.mergeQueue().maxBatchSize()).isEqualTo(4);
		assertThat(mqCfg.mergeQueue().requireCleanPolicies()).isFalse();

		// Invalid negative timeout rejected with 400
		assertThatThrownBy(() -> loader.parseYaml("""
				mergeQueue:
				  verifyTimeoutSeconds: 0
				""", "test"))
				.isInstanceOf(WorktreeException.class)
				.satisfies(ex -> assertThat(((WorktreeException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
	}

}

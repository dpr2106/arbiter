package io.arbiter.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.db.DatabaseInitializer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class AuditLedgerRepositoryTest {

	@Test
	void appendsChainVerifiesAcrossReconnectAndDetectsRowMutationOrDeletion(@TempDir Path tempDir)
			throws Exception {
		Path dbPath = tempDir.resolve("arbiter-audit.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			AuditLedgerRepository repo = new AuditLedgerRepository(jdbc);
			assertThat(repo.verifyChain().valid()).isTrue();
			assertThat(repo.verifyChain().headHash()).isEqualTo(AuditLedgerRepository.GENESIS_HASH);

			String repoPath = tempDir.resolve("sample-repo").toString();
			AuditEntry e1 = repo.append(repoPath, "agent-1", "system", AuditAction.AGENT_CREATED,
					"ACTIVE", "arbiter/agent-1", "{\"note\":\"first\"}");
			AuditEntry e2 = repo.append(repoPath, "agent-1", "policy-engine", AuditAction.POLICY_VIOLATION,
					"FROZEN", ".env", "{\"rule\":\"PROTECTED_PATH\"}");
			AuditEntry e3 = repo.append(repoPath, "agent-1", "operator", AuditAction.POLICY_DISMISSED,
					"DISMISSED", ".env", "{\"action\":\"DISMISS\"}");

			assertThat(e1.seqId()).isEqualTo(1L);
			assertThat(e1.prevHash()).isEqualTo(AuditLedgerRepository.GENESIS_HASH);
			assertThat(e2.prevHash()).isEqualTo(e1.entryHash());
			assertThat(e3.prevHash()).isEqualTo(e2.entryHash());

			// Re-instantiate repository (simulating DB reconnect / restart) and verify continuity
			AuditLedgerRepository reconnected = new AuditLedgerRepository(jdbc);
			AuditChainVerification validCheck = reconnected.verifyChain();
			assertThat(validCheck.valid()).isTrue();
			assertThat(validCheck.totalEntries()).isEqualTo(3L);
			assertThat(validCheck.verifiedEntries()).isEqualTo(3L);
			assertThat(validCheck.headHash()).isEqualTo(e3.entryHash());
			assertThat(reconnected.query(repoPath, "agent-1", AuditAction.POLICY_VIOLATION, 10)).hasSize(1);
			assertThat(reconnected.findLatest()).contains(e3);

			// Direct SQLite row mutation tampering on seq_id = 2 -> detected immediately
			jdbc.update("UPDATE audit_ledger SET outcome = 'ALLOW' WHERE seq_id = 2");
			AuditChainVerification mutatedCheck = reconnected.verifyChain();
			assertThat(mutatedCheck.valid()).isFalse();
			assertThat(mutatedCheck.firstBrokenSeqId()).isEqualTo(2L);
			assertThat(mutatedCheck.failureReason()).contains("SHA-256 hash mismatch");

			// Restore row 2's valid outcome, then delete row 2 -> broken prev_hash at seq_id = 3
			jdbc.update("UPDATE audit_ledger SET outcome = 'FROZEN' WHERE seq_id = 2");
			assertThat(reconnected.verifyChain().valid()).isTrue();

			jdbc.update("DELETE FROM audit_ledger WHERE seq_id = 2");
			AuditChainVerification deletedCheck = reconnected.verifyChain();
			assertThat(deletedCheck.valid()).isFalse();
			assertThat(deletedCheck.firstBrokenSeqId()).isEqualTo(3L);
			assertThat(deletedCheck.failureReason()).contains("Broken prevHash link");
		} finally {
			ds.destroy();
		}
	}

	@Test
	void concurrentVirtualThreadAppendsMaintainUnbrokenHashChain(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("arbiter-audit-concurrent.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());
			AuditLedgerRepository repo = new AuditLedgerRepository(jdbc);

			int threads = 20;
			CountDownLatch startGate = new CountDownLatch(1);
			List<Future<AuditEntry>> futures = new ArrayList<>(threads);
			try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
				for (int i = 0; i < threads; i++) {
					int idx = i;
					futures.add(executor.submit(() -> {
						startGate.await();
						return repo.append(
								tempDir.toString(),
								"agent-" + idx,
								"vt-" + idx,
								AuditAction.AGENT_CREATED,
								"ACTIVE",
								"branch-" + idx,
								"{\"worker\":" + idx + "}"
						);
					}));
				}
				startGate.countDown();
				for (Future<AuditEntry> f : futures) {
					assertThat(f.get().entryHash()).hasSize(64);
				}
			}

			assertThat(repo.count()).isEqualTo(threads);
			AuditChainVerification check = repo.verifyChain();
			assertThat(check.valid()).isTrue();
			assertThat(check.totalEntries()).isEqualTo(threads);
			assertThat(check.verifiedEntries()).isEqualTo(threads);
		} finally {
			ds.destroy();
		}
	}

}

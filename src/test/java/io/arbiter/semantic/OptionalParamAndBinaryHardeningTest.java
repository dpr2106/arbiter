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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OptionalParamAndBinaryHardeningTest {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("arbiter-opt-bin.db"));
		registry.add("arbiter.worktrees-dir", () -> tempDir.resolve("worktrees").toString());
		registry.add("arbiter.demo.sandbox-dir", () -> tempDir.resolve("demo-sandbox").toString());
		registry.add("arbiter.watcher.enabled", () -> "false");
	}

	@Autowired
	private GitWorktreeService gitWorktreeService;

	@Autowired
	private LeaseRegistry leaseRegistry;

	@Autowired
	private WorktreeWatcherService watcherService;

	private final PythonSymbolExtractor pyExtractor = new PythonSymbolExtractor();
	private final TypeScriptSymbolExtractor tsExtractor = new TypeScriptSymbolExtractor();
	private final CppSymbolExtractor cppExtractor = new CppSymbolExtractor();
	private final SignatureDiffDetector diffDetector = new SignatureDiffDetector();

	@Test
	void optionalOrDefaultParamAdditionDoesNotFlagDriftWhileRequiredAdditionOrRemovalDoes() {
		// Python: defaulted param is backward-compatible; required param breaks 2-arg callers
		assertThat(diffDetector.detect(
				pyExtractor.extract("auth.py", "def auth(user, pwd):\n    return True\n"),
				pyExtractor.extract("auth.py", "def auth(user, pwd, mfa=False):\n    return True\n")
		)).isEmpty();
		assertThat(diffDetector.detect(
				pyExtractor.extract("auth.py", "def auth(user, pwd):\n    return True\n"),
				pyExtractor.extract("auth.py", "def auth(user, pwd, mfa):\n    return True\n")
		)).isNotEmpty();

		// TypeScript: default (= false) and optional (?: boolean) are backward-compatible
		assertThat(diffDetector.detect(
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string) { return true; }\n"),
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string, mfa = false) { return true; }\n")
		)).isEmpty();
		assertThat(diffDetector.detect(
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string) { return true; }\n"),
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string, mfa?: boolean) { return true; }\n")
		)).isEmpty();
		assertThat(diffDetector.detect(
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string) { return true; }\n"),
				tsExtractor.extract("auth.ts", "export function auth(u: string, p: string, mfa: boolean) { return true; }\n")
		)).isNotEmpty();

		// C++: defaulted trailing param is backward-compatible; required param breaks 1-arg callers
		assertThat(diffDetector.detect(
				cppExtractor.extract("auth.cpp", "void auth(int a) {}\n"),
				cppExtractor.extract("auth.cpp", "void auth(int a, int b = 0) {}\n")
		)).isEmpty();
		assertThat(diffDetector.detect(
				cppExtractor.extract("auth.cpp", "void auth(int a) {}\n"),
				cppExtractor.extract("auth.cpp", "void auth(int a, int b) {}\n")
		)).isNotEmpty();
	}

	@Test
	void backwardCompatiblePythonDefaultDeletedJavaAndBinaryPngScanCleanlyWithoutDrift() throws Exception {
		Path repo = initRepo();
		AgentRecord agentA = gitWorktreeService.createAgent(new CreateAgentRequest("opt-a", repo.toString(), null));
		AgentRecord agentB = gitWorktreeService.createAgent(new CreateAgentRequest("opt-b", repo.toString(), null));
		try {
			// Agent A adds optional defaulted mfa=False
			Path authA = Path.of(agentA.worktreePath(), "auth.py");
			Files.writeString(authA, "def auth(user, pwd, mfa=False):\n    return bool(user and pwd)\n",
					StandardCharsets.UTF_8);
			watcherService.triggerScan();

			// Agent B calls old 2-arg auth, deletes Legacy.java, and adds binary PNG bytes
			Path workerB = Path.of(agentB.worktreePath(), "worker.py");
			Files.writeString(workerB, "def run(u, p):\n    return auth(u, p)\n", StandardCharsets.UTF_8);
			Files.deleteIfExists(Path.of(agentB.worktreePath(), "Legacy.java"));
			Files.write(Path.of(agentB.worktreePath(), "logo.png"),
					new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, (byte) 0xFF});

			watcherService.triggerScan();

			assertThat(leaseRegistry.listConflicts("OPEN", "SIGNATURE_DRIFT")).isEmpty();
			assertThat(gitWorktreeService.getAgent("opt-a").status()).isEqualTo("ACTIVE");
			assertThat(gitWorktreeService.getAgent("opt-b").status()).isEqualTo("ACTIVE");

			// Now Agent A changes mfa=False -> required mfa -> existing 2-arg caller breaks!
			Files.writeString(authA, "def auth(user, pwd, mfa):\n    return bool(user and pwd and mfa)\n",
					StandardCharsets.UTF_8);
			watcherService.triggerScan();

			List<ConflictRecord> drifts = leaseRegistry.listConflicts("OPEN", "SIGNATURE_DRIFT");
			assertThat(drifts).hasSize(1);
			assertThat(drifts.getFirst().symbolName()).isEqualTo("auth");
		} finally {
			gitWorktreeService.deleteAgent("opt-a");
			gitWorktreeService.deleteAgent("opt-b");
		}
	}

	private Path initRepo() throws Exception {
		Path repo = tempDir.resolve("opt-repo");
		Files.createDirectories(repo);
		Files.writeString(repo.resolve("auth.py"), "def auth(user, pwd):\n    return bool(user and pwd)\n",
				StandardCharsets.UTF_8);
		Files.writeString(repo.resolve("worker.py"), "def run(u, p):\n    return False\n",
				StandardCharsets.UTF_8);
		Files.writeString(repo.resolve("Legacy.java"), "public class Legacy {\n    void old() {}\n}\n",
				StandardCharsets.UTF_8);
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

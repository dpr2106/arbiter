package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class DoctorCommandTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private record CliResult(int exitCode, String stdout, String stderr) {
	}

	@Test
	void doctorPassesWithFullChecklistWarnOnlyAndFailsOnTamperedAuditOrOfflineDaemon(@TempDir Path tempDir)
			throws Exception {
		Path repo = initGitRepo(tempDir.resolve("doc-repo"));
		Files.writeString(repo.resolve("arbiter.yml"), "secretFirewall:\n  enabled: true\n");

		AtomicBoolean auditValid = new AtomicBoolean(true);
		AtomicBoolean hooksInstalled = new AtomicBoolean(true);
		HttpServer server = startStubServer(auditValid, hooksInstalled);
		String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
		try {
			// 1. All-pass -> exit code 0, [PASS] checklist, --json verified
			CliResult passHuman = execDoctor(baseUrl, false, "--repo", repo.toString());
			assertThat(passHuman.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(passHuman.stdout())
					.contains("Java Runtime")
					.contains("Git & merge-tree")
					.contains("Daemon Health")
					.contains("Audit Chain")
					.contains("Git Repository")
					.contains("Policy Config")
					.contains("Git Hooks")
					.contains("[PASS]");

			CliResult passJson = execDoctor(baseUrl, true, "--repo", repo.toString());
			assertThat(passJson.exitCode()).isEqualTo(CliExitCodes.OK);
			JsonNode jsonNode = MAPPER.readTree(passJson.stdout());
			assertThat(jsonNode.path("overallStatus").asText()).isEqualTo("PASS");
			assertThat(jsonNode.path("checks").size()).isEqualTo(7);

			// 2. Warning-only (missing arbiter.yml & uninstalled hooks) still returns exit code 0
			Files.deleteIfExists(repo.resolve("arbiter.yml"));
			hooksInstalled.set(false);
			CliResult warnRes = execDoctor(baseUrl, true, "--repo", repo.toString());
			assertThat(warnRes.exitCode()).isEqualTo(CliExitCodes.OK);
			assertThat(MAPPER.readTree(warnRes.stdout()).path("overallStatus").asText()).isEqualTo("WARN");

			// 3. Tampered audit chain -> overall FAIL, exit code 1, exact seqId reported
			auditValid.set(false);
			CliResult tamperedRes = execDoctor(baseUrl, false, "--repo", repo.toString());
			assertThat(tamperedRes.exitCode()).isEqualTo(CliExitCodes.ERROR);
			assertThat(tamperedRes.stdout()).contains("[FAIL]").contains("TAMPERED").contains("seqId=2");
		} finally {
			server.stop(0);
		}

		// 4. Unreachable daemon -> does not throw, prints full checklist, returns exit code 1
		int unusedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			unusedPort = socket.getLocalPort();
		}
		CliResult offline = execDoctor("http://127.0.0.1:" + unusedPort, false, "--repo", repo.toString());
		assertThat(offline.exitCode()).isEqualTo(CliExitCodes.ERROR);
		assertThat(offline.stdout())
				.contains("Daemon Health")
				.contains("[FAIL]")
				.contains("Audit Chain")
				.contains("Skipped (daemon unreachable)");
	}

	private static CliResult execDoctor(String baseUrl, boolean json, String... extraArgs) {
		int baseLen = json ? 5 : 4;
		String[] full = new String[baseLen + extraArgs.length];
		int idx = 0;
		full[idx++] = "--url";
		full[idx++] = baseUrl;
		full[idx++] = "--no-color";
		if (json) {
			full[idx++] = "--json";
		}
		full[idx++] = "doctor";
		System.arraycopy(extraArgs, 0, full, idx, extraArgs.length);

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int code = ArbiterCli.createDefault().run(
				full,
				new PrintStream(out, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8)
		);
		return new CliResult(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
	}

	private static Path initGitRepo(Path dir) throws Exception {
		Files.createDirectories(dir);
		runGit(dir, "init", "-b", "main");
		runGit(dir, "config", "user.name", "Doctor Test");
		runGit(dir, "config", "user.email", "doctor@arbiter.local");
		Files.writeString(dir.resolve("README.md"), "doc\n");
		runGit(dir, "add", "-A");
		runGit(dir, "commit", "-m", "init");
		return dir;
	}

	private static void runGit(Path dir, String... args) throws Exception {
		String[] cmd = new String[args.length + 1];
		cmd[0] = "git";
		System.arraycopy(args, 0, cmd, 1, args.length);
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.directory(dir.toFile());
		pb.redirectErrorStream(true);
		Process p = pb.start();
		p.getInputStream().readAllBytes();
		assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
		assertThat(p.exitValue()).isZero();
	}

	private static HttpServer startStubServer(AtomicBoolean auditValid, AtomicBoolean hooksInstalled)
			throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			String path = exchange.getRequestURI().getPath();
			String payload;
			if ("/api/health".equals(path)) {
				payload = "{\"status\":\"UP\",\"javaVersion\":\"25.0.2\",\"virtualThread\":true}";
			} else if ("/api/audit/verify".equals(path)) {
				payload = auditValid.get()
						? "{\"valid\":true,\"totalEntries\":3,\"verifiedEntries\":3,\"headHash\":\"abc123def456\",\"firstBrokenSeqId\":null,\"failureReason\":null}"
						: "{\"valid\":false,\"totalEntries\":3,\"verifiedEntries\":1,\"headHash\":\"abc123def456\",\"firstBrokenSeqId\":2,\"failureReason\":\"Hash mismatch\"}";
			} else if ("/api/hooks/status".equals(path)) {
				boolean inst = hooksInstalled.get();
				payload = """
						{"repoPath":"/repo","hooksDir":"/repo/.git/hooks","configuredDaemonUrl":"http://127.0.0.1:8080",
						"hooks":[
						  {"hook":"pre-commit","installed":%s,"managedByArbiter":%s,"hasBackup":false},
						  {"hook":"pre-push","installed":%s,"managedByArbiter":%s,"hasBackup":false}
						]}""".formatted(inst, inst, inst, inst);
			} else {
				payload = "{}";
			}
			byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		return server;
	}

}

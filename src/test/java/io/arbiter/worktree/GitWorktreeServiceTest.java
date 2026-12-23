package io.arbiter.worktree;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

class GitWorktreeServiceTest {

	@Test
	void gitTimeoutThrows504GatewayTimeout(@TempDir Path tempDir) {
		GitWorktreeService service = new GitWorktreeService(new JdbcTemplate(), tempDir.toString(), 50) {
			@Override
			protected ProcessBuilder createGitProcessBuilder(Path workingDir, List<String> args) {
				// Spawn a cross-platform sleeping Java process via Ping/cmd or java -version? Use Ping on Windows or sleep.
				String os = System.getProperty("os.name", "").toLowerCase();
				ProcessBuilder pb = os.contains("win")
						? new ProcessBuilder("cmd.exe", "/c", "ping -n 6 127.0.0.1 >nul")
						: new ProcessBuilder("sh", "-c", "sleep 5");
				pb.directory(workingDir.toFile());
				pb.redirectErrorStream(true);
				return pb;
			}
		};

		assertThatThrownBy(() -> service.runGit(tempDir, List.of("status")))
				.isInstanceOf(WorktreeException.class)
				.satisfies(ex -> {
					WorktreeException we = (WorktreeException) ex;
					if (we.getStatus() != HttpStatus.GATEWAY_TIMEOUT) {
						throw new AssertionError("Expected 504 GATEWAY_TIMEOUT, got " + we.getStatus());
					}
				});
	}

}

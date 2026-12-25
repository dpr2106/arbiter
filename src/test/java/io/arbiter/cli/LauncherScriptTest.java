package io.arbiter.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class LauncherScriptTest {

	@Test
	void launcherScriptsExistUseProperLineEndingsAndReportMissingJarCleanly() throws Exception {
		Path winScript = Path.of("scripts", "arbiter.cmd");
		Path posixScript = Path.of("scripts", "arbiter");

		assertThat(Files.isRegularFile(winScript)).isTrue();
		assertThat(Files.isRegularFile(posixScript)).isTrue();

		byte[] posixBytes = Files.readAllBytes(posixScript);
		String posixText = new String(posixBytes, StandardCharsets.UTF_8);
		assertThat(posixText).startsWith("#!/usr/bin/env sh\n");
		assertThat(posixText).doesNotContain("\r");

		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			ProcessBuilder pb = new ProcessBuilder("cmd", "/c", winScript.toAbsolutePath().toString(), "--version");
			pb.environment().put("ARBITER_JAR", Path.of("target", "nonexistent-arbiter.jar").toAbsolutePath().toString());
			pb.redirectErrorStream(true);
			Process p = pb.start();
			String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
			assertThat(p.exitValue()).isEqualTo(1);
			assertThat(output).contains("mvnw.cmd package -DskipTests");
		}
	}

}

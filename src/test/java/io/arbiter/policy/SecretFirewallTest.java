package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretFirewallTest {

	@TempDir
	Path tempDir;

	private final SecretFirewall firewall = new SecretFirewall();

	@Test
	void detectsCredentialsAndHighEntropyInAddedDiffLinesWithStrictRedaction() {
		String awsAccessKey = "AKIA9X7M2P4Q8R6T1W3Z";
		String awsSecretKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYz9AbCdEf12";
		String githubPat = "ghp_AbCdEf1234567890GhIjKlMnOpQrStUvWxYz";
		String fineGrainedPat = "github_pat_11ABCDEFG0123456789_ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210";
		String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
				+ "eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkFiaXRyZXIifQ."
				+ "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
		String pemHeader = "-----BEGIN RSA PRIVATE KEY-----";
		String apiSecret = "xK9#mP2$vL8@nQ4!zR7&wT5*cB3";

		String diff = """
				diff --git a/src/Config.java b/src/Config.java
				--- a/src/Config.java
				+++ b/src/Config.java
				@@ -10,0 +11,7 @@
				+String awsKey = "%s";
				+String aws_secret_access_key = "%s";
				+String gh = "%s";
				+String gh2 = "%s";
				+String auth = "Bearer %s";
				+String pem = "%s";
				+String API_SECRET = "%s";
				""".formatted(awsAccessKey, awsSecretKey, githubPat, fineGrainedPat, jwt, pemHeader, apiSecret);

		List<PolicyFinding> findings = firewall.evaluate(
				"agent-1",
				tempDir.toString(),
				tempDir,
				ArbiterPolicyConfig.defaults(),
				List.of(new ParsedFileChange("src/Config.java", List.of(new LineRange(11, 17)), diff))
		);

		assertThat(findings).hasSize(7);
		assertThat(findings).allSatisfy(finding -> {
			assertThat(finding.ruleType()).isEqualTo(PolicyRuleType.SECRET_DETECTED);
			assertThat(finding.action()).isEqualTo(PolicyAction.FREEZE);
			assertThat(finding.filePath()).isEqualTo("src/Config.java");
			assertThat(finding.detail()).doesNotContain(awsAccessKey)
					.doesNotContain(awsSecretKey)
					.doesNotContain(githubPat)
					.doesNotContain(fineGrainedPat)
					.doesNotContain(jwt)
					.doesNotContain(pemHeader)
					.doesNotContain(apiSecret);
			assertThat(finding.redactedSnippet()).doesNotContain(awsAccessKey)
					.doesNotContain(awsSecretKey)
					.doesNotContain(githubPat)
					.doesNotContain(fineGrainedPat)
					.doesNotContain(jwt)
					.doesNotContain(pemHeader)
					.doesNotContain(apiSecret);
		});
		assertThat(findings.stream().map(PolicyFinding::detail))
				.anyMatch(d -> d.contains("AWS Access Key ID"))
				.anyMatch(d -> d.contains("AWS Secret Access Key"))
				.anyMatch(d -> d.contains("GitHub token"))
				.anyMatch(d -> d.contains("JWT/Bearer token"))
				.anyMatch(d -> d.contains("Private key header"))
				.anyMatch(d -> d.contains("High-entropy secret assignment"));
	}

	@Test
	void scansUntrackedTextFilesAndSkipsBinaryFiles() throws Exception {
		Path envFile = tempDir.resolve("config/secrets.txt");
		Files.createDirectories(envFile.getParent());
		String rawSecret = "gho_QwErTyUiOpAsDfGhJkLzXcVbNm123456";
		String highEntropy = "Q8!zR7&wT5*cB3^nM6%kP9#vL2$dJ4";
		Files.writeString(envFile, """
				# new untracked file
				GH_OAUTH=%s
				CLIENT_SECRET="%s"
				""".formatted(rawSecret, highEntropy));

		Path binaryFile = tempDir.resolve("assets/logo.png");
		Files.createDirectories(binaryFile.getParent());
		byte[] pngWithText = new byte[] {
				(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
				'A', 'K', 'I', 'A', '9', 'X', '7', 'M', '2', 'P', '4', 'Q', '8', 'R', '6', 'T', '1', 'W', '3', 'Z'
		};
		Files.write(binaryFile, pngWithText);

		List<PolicyFinding> findings = firewall.evaluate(
				"agent-2",
				tempDir.toString(),
				tempDir,
				ArbiterPolicyConfig.defaults(),
				List.of(
						new ParsedFileChange("config/secrets.txt", List.of(LineRange.fullFile()), "?? config/secrets.txt"),
						new ParsedFileChange("assets/logo.png", List.of(LineRange.fullFile()), "?? assets/logo.png")
				)
		);

		assertThat(findings).hasSize(2);
		assertThat(findings).allSatisfy(f -> {
			assertThat(f.filePath()).isEqualTo("config/secrets.txt");
			assertThat(f.detail()).doesNotContain(rawSecret).doesNotContain(highEntropy);
			assertThat(f.redactedSnippet()).doesNotContain(rawSecret).doesNotContain(highEntropy);
		});
	}

	@Test
	void ignoresRemovedLinesPlaceholdersUuidsCommitShasAndAllowlistedPatterns() {
		String removedSecretDiff = """
				diff --git a/src/Cleanup.java b/src/Cleanup.java
				--- a/src/Cleanup.java
				+++ b/src/Cleanup.java
				@@ -5,1 +5,7 @@
				-String oldKey = "AKIA9X7M2P4Q8R6T1W3Z";
				+String docExample = "AKIAIOSFODNN7EXAMPLE";
				+String placeholder1 = "YOUR_API_KEY_1234567890";
				+String api_key = "changeme_dummy_test_token_123";
				+String repeated = "xxxxxxxxxxxxxxxxxxxxxxxxxxxx";
				+String token = "550e8400-e29b-41d4-a716-446655440000";
				+String commit = "4a7d1ed414474e4033ac29ccb8653d9b4a7d1ed4";
				+String client_secret = "ALLOWLISTED_DEV_9fK2mP8qR4vX7zL1";
				""";

		ArbiterPolicyConfig config = new ArbiterPolicyConfig(
				ArbiterPolicyConfig.DEFAULT_PROTECTED_PATHS,
				PolicyAction.FREEZE,
				25,
				800,
				400,
				PolicyAction.FREEZE,
				true,
				4.2,
				20,
				List.of("ALLOWLISTED_DEV_.*"),
				PolicyAction.FREEZE,
				true,
				120,
				2,
				8,
				PolicyAction.FREEZE
		);

		List<PolicyFinding> findings = firewall.evaluate(
				"agent-1",
				tempDir.toString(),
				tempDir,
				config,
				List.of(new ParsedFileChange("src/Cleanup.java", List.of(new LineRange(5, 11)), removedSecretDiff))
		);

		assertThat(findings).isEmpty();
	}

	@Test
	void respectsDisabledFlagAndWarnAction() {
		String diff = """
				diff --git a/a.txt b/a.txt
				--- a/a.txt
				+++ b/a.txt
				@@ -1,0 +1,1 @@
				+api_key = "ghp_AbCdEf1234567890GhIjKlMnOpQrStUvWxYz"
				""";

		ArbiterPolicyConfig disabled = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				false, 4.2, 20, List.of(), PolicyAction.WARN,
				true, 120, 2, 8, PolicyAction.FREEZE
		);
		assertThat(firewall.evaluate(
				"agent-1", tempDir.toString(), tempDir, disabled,
				List.of(new ParsedFileChange("a.txt", List.of(new LineRange(1, 1)), diff))
		)).isEmpty();

		ArbiterPolicyConfig warnOnly = new ArbiterPolicyConfig(
				List.of(), PolicyAction.FREEZE,
				25, 800, 400, PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.WARN,
				true, 120, 2, 8, PolicyAction.FREEZE
		);
		List<PolicyFinding> warnFindings = firewall.evaluate(
				"agent-1", tempDir.toString(), tempDir, warnOnly,
				List.of(new ParsedFileChange("a.txt", List.of(new LineRange(1, 1)), diff))
		);
		assertThat(warnFindings).hasSize(1);
		assertThat(warnFindings.getFirst().action()).isEqualTo(PolicyAction.WARN);
		assertThat(warnFindings.getFirst().severity()).isEqualTo("MEDIUM");
	}

}

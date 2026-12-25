package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretFirewallHardeningTest {

	@TempDir
	Path tempDir;

	private final SecretFirewall firewall = new SecretFirewall();

	@Test
	void redactsAllSecretsWhenMultipleAppearOnSameLine() {
		String awsKey = "AKIA" + "9X7M4K2P8Q5R3T6W";
		String ghPat = "ghp_" + "AbCdEf1234567890GhIjKlMnOpQrStUv";
		String tokA = "vR9#xK2$mP7!qL4@zT8&wN6*";
		String tokB = "cB3^yF5%nJ8!hM2$rD9&pQ4*";

		String diff = """
				diff --git a/src/Multi.java b/src/Multi.java
				--- a/src/Multi.java
				+++ b/src/Multi.java
				@@ -1,0 +1,2 @@
				+String combo1 = "%s" + ":" + "%s";
				+String api_key = "%s"; String client_secret = "%s";
				""".formatted(awsKey, ghPat, tokA, tokB);

		List<PolicyFinding> findings = firewall.evaluate(
				"agent-1",
				tempDir.toString(),
				tempDir,
				ArbiterPolicyConfig.defaults(),
				List.of(new ParsedFileChange("src/Multi.java", List.of(new LineRange(1, 2)), diff))
		);

		assertThat(findings).hasSize(4);
		assertThat(findings).allSatisfy(finding -> assertThat(finding.redactedSnippet())
				.doesNotContain(awsKey)
				.doesNotContain(ghPat)
				.doesNotContain(tokA)
				.doesNotContain(tokB));
		assertThat(findings).allSatisfy(finding -> assertThat(finding.detail())
				.doesNotContain(awsKey)
				.doesNotContain(ghPat)
				.doesNotContain(tokA)
				.doesNotContain(tokB));
	}

	@Test
	void detectsAndRedactsDatabaseConnectionUrlsAndProviderPrefixes() {
		String dbPassword = "Sup3rS3cr3tP4ss99";
		String dbUrl = "postgres://admin:" + dbPassword + "@db.prod.local:5432/app";
		String stripeKey = "sk_live_" + "51H9xK2mP7qL4zT8wN6cB3yF5nJ8hM2";
		String slackToken = "xoxb-" + "123456789012-987654321098-AbCdEfGhIjKlMnOpQrStUvWx";

		String diff = """
				diff --git a/config/app.properties b/config/app.properties
				--- a/config/app.properties
				+++ b/config/app.properties
				@@ -1,0 +1,3 @@
				+spring.datasource.url=%s
				+stripe.key=%s
				+slack.bot=%s
				""".formatted(dbUrl, stripeKey, slackToken);

		List<PolicyFinding> findings = firewall.evaluate(
				"agent-1",
				tempDir.toString(),
				tempDir,
				ArbiterPolicyConfig.defaults(),
				List.of(new ParsedFileChange("config/app.properties", List.of(new LineRange(1, 3)), diff))
		);

		assertThat(findings).hasSize(3);
		assertThat(findings).allSatisfy(finding -> assertThat(finding.redactedSnippet())
				.doesNotContain(dbPassword)
				.doesNotContain(stripeKey)
				.doesNotContain(slackToken));
		assertThat(findings).allSatisfy(finding -> assertThat(finding.detail())
				.doesNotContain(dbPassword)
				.doesNotContain(stripeKey)
				.doesNotContain(slackToken));
	}

	@Test
	void capsOversizedUntrackedFileWithoutScanningPastSizeLimit() throws Exception {
		Path huge = tempDir.resolve("huge.log");
		byte[] twoPointFiveMb = new byte[2_600_000];
		java.util.Arrays.fill(twoPointFiveMb, (byte) 'a');
		String tailSecret = "\naws_key=" + "AKIA" + "9X7M4K2P8Q5R3T6W\n";
		byte[] secretBytes = tailSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		System.arraycopy(secretBytes, 0, twoPointFiveMb, twoPointFiveMb.length - secretBytes.length, secretBytes.length);
		Files.write(huge, twoPointFiveMb);

		// Oversized untracked file (> 2 MB) must be capped/skipped safely rather than reading unboundedly.
		List<PolicyFinding> findings = firewall.evaluate(
				"agent-1",
				tempDir.toString(),
				tempDir,
				ArbiterPolicyConfig.defaults(),
				List.of(new ParsedFileChange("huge.log", List.of(LineRange.fullFile()), "?? huge.log"))
		);
		assertThat(findings).isEmpty();
	}

}

package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.arbiter.worktree.WorktreeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArbiterPolicyLoaderTest {

	private final ArbiterPolicyLoader loader = new ArbiterPolicyLoader();

	@Test
	void fallsBackToDefaultsWhenNoPolicyFileExists(@TempDir Path repo) {
		ArbiterPolicyConfig config = loader.load(repo);
		assertThat(config).isEqualTo(ArbiterPolicyConfig.defaults());
		assertThat(config.protectedPaths()).contains(".env", "**/*.pem", "pom.xml", "**/migrations/**");
		assertThat(config.maxFilesPerAgent()).isEqualTo(25);
		assertThat(config.minEntropyThreshold()).isEqualTo(4.2);
	}

	@Test
	void loadsCustomYamlAndHotReloadsWhenFileChanges(@TempDir Path repo) throws Exception {
		Path yml = repo.resolve("arbiter.yml");
		Files.writeString(yml, """
				protectedPaths:
				  - ".env*"
				  - "secrets/**"
				protectedPathAction: BLOCK
				maxFilesPerAgent: 10
				maxChangedLinesPerAgent: 200
				maxChangedLinesPerFile: 50
				diffBudgetAction: WARN
				secretFirewallEnabled: true
				minEntropyThreshold: 4.5
				minSecretTokenLength: 24
				secretAllowlistPatterns:
				  - "^EXAMPLE_.*"
				secretAction: BLOCK
				loopBreakerEnabled: false
				loopWindowSeconds: 60
				maxOscillations: 3
				maxRapidEditsSameFile: 12
				loopAction: WARN
				""", StandardCharsets.UTF_8);

		ArbiterPolicyConfig first = loader.load(repo);
		assertThat(first.protectedPaths()).containsExactly(".env*", "secrets/**");
		assertThat(first.protectedPathAction()).isEqualTo(PolicyAction.BLOCK);
		assertThat(first.maxFilesPerAgent()).isEqualTo(10);
		assertThat(first.maxChangedLinesPerAgent()).isEqualTo(200);
		assertThat(first.maxChangedLinesPerFile()).isEqualTo(50);
		assertThat(first.diffBudgetAction()).isEqualTo(PolicyAction.WARN);
		assertThat(first.minEntropyThreshold()).isEqualTo(4.5);
		assertThat(first.minSecretTokenLength()).isEqualTo(24);
		assertThat(first.secretAllowlistPatterns()).containsExactly("^EXAMPLE_.*");
		assertThat(first.secretAction()).isEqualTo(PolicyAction.BLOCK);
		assertThat(first.loopBreakerEnabled()).isFalse();
		assertThat(first.loopWindowSeconds()).isEqualTo(60);
		assertThat(first.maxOscillations()).isEqualTo(3);
		assertThat(first.maxRapidEditsSameFile()).isEqualTo(12);
		assertThat(first.loopAction()).isEqualTo(PolicyAction.WARN);

		// Modify arbiter.yml with bumped mtime & size to verify hot-reload without restarting.
		Files.writeString(yml, """
				maxFilesPerAgent: 42
				protectedPathAction: WARN
				""", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(yml, FileTime.from(Instant.now().plusSeconds(5)));

		ArbiterPolicyConfig reloaded = loader.load(repo);
		assertThat(reloaded.maxFilesPerAgent()).isEqualTo(42);
		assertThat(reloaded.protectedPathAction()).isEqualTo(PolicyAction.WARN);
		assertThat(reloaded.maxChangedLinesPerAgent()).isEqualTo(800);
	}

	@Test
	void rejectsUnsafeYamlTagsNegativeLimitsAndInvalidRegexes(@TempDir Path repo) throws Exception {
		Path yml = repo.resolve("arbiter.yml");

		Files.writeString(yml, "evil: !!java.lang.Runtime {}\n", StandardCharsets.UTF_8);
		assertThatThrownBy(() -> loader.load(repo))
				.isInstanceOf(WorktreeException.class)
				.hasMessageContaining("Invalid YAML");

		Files.writeString(yml, "maxFilesPerAgent: -1\n", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(yml, FileTime.from(Instant.now().plusSeconds(2)));
		assertThatThrownBy(() -> loader.load(repo))
				.isInstanceOf(WorktreeException.class)
				.hasMessageContaining("negative");

		Files.writeString(yml, "minEntropyThreshold: -0.5\n", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(yml, FileTime.from(Instant.now().plusSeconds(4)));
		assertThatThrownBy(() -> loader.load(repo))
				.isInstanceOf(WorktreeException.class)
				.hasMessageContaining("minEntropyThreshold");

		Files.writeString(yml, """
				secretAllowlistPatterns:
				  - "[unclosed"
				""", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(yml, FileTime.from(Instant.now().plusSeconds(6)));
		assertThatThrownBy(() -> loader.load(repo))
				.isInstanceOf(WorktreeException.class)
				.hasMessageContaining("Invalid regex");
	}
}

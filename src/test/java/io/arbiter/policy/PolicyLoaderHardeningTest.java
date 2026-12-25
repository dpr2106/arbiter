package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import io.arbiter.worktree.WorktreeException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class PolicyLoaderHardeningTest {

	private final ArbiterPolicyLoader loader = new ArbiterPolicyLoader();
	private final PathAndBudgetPolicyEvaluator evaluator = new PathAndBudgetPolicyEvaluator();

	@Test
	void rejectsYamlAliasBombAndRecursiveAnchorsFastWithBadRequest() {
		String billionLaughs = """
				a: &a ["lol", "lol", "lol", "lol", "lol", "lol", "lol", "lol", "lol"]
				b: &b [*a, *a, *a, *a, *a, *a, *a, *a, *a]
				c: &c [*b, *b, *b, *b, *b, *b, *b, *b, *b]
				d: &d [*c, *c, *c, *c, *c, *c, *c, *c, *c]
				protectedPaths: *d
				""";

		long start = System.nanoTime();
		assertThatThrownBy(() -> loader.parseYaml(billionLaughs, "billion-laughs"))
				.isInstanceOf(WorktreeException.class)
				.extracting(ex -> ((WorktreeException) ex).getStatus())
				.isEqualTo(HttpStatus.BAD_REQUEST);
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));

		String recursiveAnchor = """
				loop: &self
				  - *self
				protectedPaths: *self
				""";
		assertThatThrownBy(() -> loader.parseYaml(recursiveAnchor, "recursive"))
				.isInstanceOf(WorktreeException.class)
				.extracting(ex -> ((WorktreeException) ex).getStatus())
				.isEqualTo(HttpStatus.BAD_REQUEST);
	}

	@Test
	void rejectsOutOfRangeNumbersAndNullListElements() {
		List<String> invalidConfigs = List.of(
				"minEntropyThreshold: 0.0\n",
				"minEntropyThreshold: 8.5\n",
				"minSecretTokenLength: 0\n",
				"loopWindowSeconds: 0\n",
				"maxOscillations: 0\n",
				"protectedPaths:\n  - .env\n  - null\n",
				"secretAllowlistPatterns:\n  - null\n"
		);

		for (String yaml : invalidConfigs) {
			assertThatThrownBy(() -> loader.parseYaml(yaml, "bounds-test"))
					.as("Expected 400 BAD_REQUEST for: %s", yaml)
					.isInstanceOf(WorktreeException.class)
					.extracting(ex -> ((WorktreeException) ex).getStatus())
					.isEqualTo(HttpStatus.BAD_REQUEST);
		}
	}

	@Test
	void defaultPolicyProtectsArbiterYamlAgainstAgentTampering() {
		ArbiterPolicyConfig defaults = ArbiterPolicyConfig.defaults();
		assertThat(defaults.protectedPaths()).contains("arbiter.yml", ".arbiter.yml");

		List<PolicyFinding> findings = evaluator.evaluate(
				"agent-1",
				"c:/repo",
				defaults,
				List.of(
						new ParsedFileChange("arbiter.yml", List.of(new LineRange(1, 1)), "+secretFirewallEnabled: false"),
						new ParsedFileChange(".arbiter.yml", List.of(new LineRange(1, 1)), "+protectedPaths: []")
				)
		);

		assertThat(findings)
				.filteredOn(f -> f.ruleType() == PolicyRuleType.PROTECTED_PATH)
				.extracting(PolicyFinding::filePath)
				.containsExactlyInAnyOrder("arbiter.yml", ".arbiter.yml");
	}

}

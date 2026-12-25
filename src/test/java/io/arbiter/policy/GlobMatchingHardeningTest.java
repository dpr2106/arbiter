package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.util.List;
import org.junit.jupiter.api.Test;

class GlobMatchingHardeningTest {

	private final PathAndBudgetPolicyEvaluator evaluator = new PathAndBudgetPolicyEvaluator();

	@Test
	void matchesRootAndNestedDoubleStarMigrationsAndDotEnv() {
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/migrations/**", "migrations/001_init.sql", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/migrations/**", "db/migrations/001_init.sql", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/migrations/**", "db/sub/migrations/v2/init.sql", true)).isTrue();

		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/.env*", ".env", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/.env*", ".env.local", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/.env*", "services/api/.env.production", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/.env*", "services/api/notes.txt", true)).isFalse();
	}

	@Test
	void handlesRegexMetacharactersInPathsAndGlobsSafely() {
		String weirdPath = "src/app(v2)+[1]$test.java";
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("src/app(v2)+[1]$test.java", weirdPath, false)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("src/*(v2)+[1]$*.java", weirdPath, false)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("src/app(v2)+[1]$other.java", weirdPath, false)).isFalse();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("^foo[bar]+(baz)$", "^foo[bar]+(baz)$", false)).isTrue();
	}

	@Test
	void normalizesDotSegmentsBackslashesAndCaseToPreventProtectionBypass() {
		ArbiterPolicyConfig config = ArbiterPolicyConfig.defaults();

		List<ParsedFileChange> bypassAttempts = List.of(
				new ParsedFileChange("./.env", List.of(new LineRange(1, 1)), "+SECRET=1"),
				new ParsedFileChange("src/../.env", List.of(new LineRange(1, 1)), "+SECRET=2"),
				new ParsedFileChange("db\\sub\\..\\migrations\\001.sql", List.of(new LineRange(1, 1)), "+DROP TABLE x;"),
				new ParsedFileChange(".ENV", List.of(new LineRange(1, 1)), "+SECRET=3")
		);

		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob(".env", "src/../.env", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob(".env", "./.env", true)).isTrue();
		assertThat(PathAndBudgetPolicyEvaluator.matchesGlob("**/migrations/**", "db\\sub\\..\\migrations\\001.sql", true)).isTrue();

		List<PolicyFinding> findings = evaluator.evaluate("agent-1", "C:\\repo", config, bypassAttempts);
		assertThat(findings)
				.filteredOn(f -> f.ruleType() == PolicyRuleType.PROTECTED_PATH)
				.hasSize(4);
	}

}

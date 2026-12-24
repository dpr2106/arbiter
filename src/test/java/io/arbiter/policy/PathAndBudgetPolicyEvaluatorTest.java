package io.arbiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.util.List;
import org.junit.jupiter.api.Test;

class PathAndBudgetPolicyEvaluatorTest {

	private final PathAndBudgetPolicyEvaluator evaluator = new PathAndBudgetPolicyEvaluator();

	@Test
	void matchesNestedGlobsWindowsCasingBackslashesAndDotfilesWhilePreservingDisplayPath() {
		ArbiterPolicyConfig config = ArbiterPolicyConfig.defaults();

		List<ParsedFileChange> changes = List.of(
				change(".env", "+DB_PASS=secret"),
				change(".env.local", "+API_URL=http://localhost"),
				change("certs\\prod\\Server.PEM", "?? certs/prod/Server.PEM"),
				change("migrations/V1__init.sql", "+CREATE TABLE x(id INT);"),
				change("src\\db\\MIGRATIONS\\002_Users.sql", "+ALTER TABLE x ADD a INT;"),
				change("keys/id_rsa_deploy", "+ssh-rsa AAA"),
				change("pom.xml", "+<dependency/>"),
				change("src/main/App.java", "+System.out.println();")
		);

		List<PolicyFinding> findings = evaluator.evaluate("agent-1", "C:\\work\\Repo", config, changes);

		assertThat(findings)
				.filteredOn(f -> f.ruleType() == PolicyRuleType.PROTECTED_PATH)
				.extracting(PolicyFinding::filePath)
				.containsExactlyInAnyOrder(
						".env",
						".env.local",
						"certs/prod/Server.PEM",
						"migrations/V1__init.sql",
						"src/db/MIGRATIONS/002_Users.sql",
						"keys/id_rsa_deploy",
						"pom.xml"
				)
				.doesNotContain("src/main/App.java");
	}

	@Test
	void excludesDiffHeadersAndEnforcesExactFileAndAgentBoundaries() {
		ArbiterPolicyConfig strict = new ArbiterPolicyConfig(
				List.of(),
				PolicyAction.FREEZE,
				2,   // maxFilesPerAgent
				5,   // maxChangedLinesPerAgent
				3,   // maxChangedLinesPerFile
				PolicyAction.FREEZE,
				true, 4.2, 20, List.of(), PolicyAction.FREEZE,
				true, 120, 2, 8, PolicyAction.FREEZE
		);

		// Headers (diff --git, ---, +++, @@) must NOT be counted; exactly 3 changed lines == max (allowed).
		String threeLineDiff = String.join("\n",
				"diff --git a/src/A.java b/src/A.java",
				"index 111..222 100644",
				"--- a/src/A.java",
				"+++ b/src/A.java",
				"@@ -1,2 +1,3 @@",
				"-old1",
				"+new1",
				"+new2");
		String twoLineDiff = String.join("\n",
				"diff --git a/src/B.java b/src/B.java",
				"--- a/src/B.java",
				"+++ b/src/B.java",
				"@@ -1 +1 @@",
				"-x",
				"+y");

		assertThat(PathAndBudgetPolicyEvaluator.countChangedLines(change("src/A.java", threeLineDiff))).isEqualTo(3);
		assertThat(PathAndBudgetPolicyEvaluator.countChangedLines(change("src/B.java", twoLineDiff))).isEqualTo(2);

		// Exact boundary: 2 files == 2, max per file 3 == 3, total lines 5 == 5 -> ZERO violations.
		List<PolicyFinding> atBoundary = evaluator.evaluate(
				"agent-1", "c:/repo", strict,
				List.of(change("src/A.java", threeLineDiff), change("src/B.java", twoLineDiff))
		);
		assertThat(atBoundary).isEmpty();

		// Exceeding per-file (4 > 3), per-agent total lines (6 > 5), and file count (3 > 2).
		String fourLineDiff = String.join("\n",
				"diff --git a/src/A.java b/src/A.java",
				"--- a/src/A.java",
				"+++ b/src/A.java",
				"@@ -1,2 +1,2 @@",
				"-a", "-b", "+c", "+d");
		List<PolicyFinding> exceeded = evaluator.evaluate(
				"agent-1", "c:/repo", strict,
				List.of(
						change("src/A.java", fourLineDiff),
						change("src/B.java", twoLineDiff),
						change("src/C.java", "?? src/C.java")
				)
		);

		assertThat(exceeded).hasSize(3);
		assertThat(exceeded)
				.extracting(PolicyFinding::ruleType, PolicyFinding::filePath)
				.containsExactlyInAnyOrder(
						org.assertj.core.groups.Tuple.tuple(PolicyRuleType.DIFF_BUDGET, "src/A.java"),
						org.assertj.core.groups.Tuple.tuple(PolicyRuleType.DIFF_BUDGET, null),
						org.assertj.core.groups.Tuple.tuple(PolicyRuleType.DIFF_BUDGET, null)
				);
	}

	private static ParsedFileChange change(String path, String diff) {
		return new ParsedFileChange(path, List.of(new LineRange(1, 5)), diff);
	}
}

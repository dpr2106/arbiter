package io.arbiter.lease;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.lease.DiffHunkParser.LineRange;
import io.arbiter.lease.DiffHunkParser.ParsedFileChange;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiffHunkParserTest {

	@Test
	void parsesMultiHunkSingleLinePureInsertionDeletionAndCrlf() {
		String diff = String.join("\r\n",
				"diff --git a/src/Service.java b/src/Service.java",
				"index 1111111..2222222 100644",
				"--- a/src/Service.java",
				"+++ b/src/Service.java",
				"@@ -10 +10 @@ class Service {",
				"-oldSingle",
				"+newSingle",
				"@@ -20,0 +21,3 @@ class Service {",
				"+ins1",
				"+ins2",
				"+ins3",
				"@@ -35,2 +37,0 @@ class Service {",
				"-del1",
				"-del2",
				"@@ -50,3 +50,2 @@ class Service {",
				"-a",
				"-b",
				"-c",
				"+x",
				"+y"
		);

		List<ParsedFileChange> parsed = DiffHunkParser.parse(diff, "");
		assertThat(parsed).hasSize(1);
		ParsedFileChange change = parsed.getFirst();
		assertThat(change.filePath()).isEqualTo("src/Service.java");
		assertThat(change.ranges()).containsExactly(
				new LineRange(10, 10),
				new LineRange(21, 23),
				new LineRange(35, 36),
				new LineRange(50, 51)
		);
		assertThat(change.diffSnippet()).contains("@@ -10 +10 @@").doesNotContain("\r");
	}

	@Test
	void parsesWholeFileBinaryDiffAndUntrackedFilesAsFullRange() {
		String diff = """
				diff --git a/assets/logo.png b/assets/logo.png
				Binary files a/assets/logo.png and b/assets/logo.png differ
				""";
		String status = " M assets/logo.png\r\n?? src/NewClass.java\r\n?? \"docs/My Notes.md\"\r\n";

		List<ParsedFileChange> parsed = DiffHunkParser.parse(diff, status);
		assertThat(parsed).hasSize(3);
		assertThat(parsed.get(0).filePath()).isEqualTo("assets/logo.png");
		assertThat(parsed.get(0).ranges()).containsExactly(new LineRange(1, Integer.MAX_VALUE));

		assertThat(parsed.get(1).filePath()).isEqualTo("src/NewClass.java");
		assertThat(parsed.get(1).ranges()).containsExactly(new LineRange(1, Integer.MAX_VALUE));

		assertThat(parsed.get(2).filePath()).isEqualTo("docs/My Notes.md");
		assertThat(parsed.get(2).ranges()).containsExactly(new LineRange(1, Integer.MAX_VALUE));
	}

}

package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.semantic.SourceScanner.ScannedSource;
import org.junit.jupiter.api.Test;

class SourceScannerTest {

	@Test
	void ignoresCommentsInsideStringsAndStringsInsideComments() {
		String src = """
				String a = "// not a comment /* still string */";
				// "unclosed quote inside line comment void fake() {
				/* "also in block comment"
				   void alsoFake() { }
				*/
				# python style comment "not a string"
				String b = "escaped \\"quote\\" and \\\\";
				char c = '\\'';
				void realMethod() {}
				""";

		ScannedSource scanned = SourceScanner.scan(src);
		String sanitized = scanned.sanitized();

		assertThat(sanitized).doesNotContain("not a comment");
		assertThat(sanitized).doesNotContain("fake");
		assertThat(sanitized).doesNotContain("alsoFake");
		assertThat(sanitized).doesNotContain("python style");
		assertThat(sanitized).doesNotContain("escaped");
		assertThat(sanitized).contains("void realMethod() {}");
	}

	@Test
	void handlesPythonTripleQuotesTemplateLiteralsAndLanguageCommentStyles() {
		String py = """
				def floor_div(a, b):
				    \"\"\"docstring with # hash and (1, 2)
				    and '''nested''' quotes\"\"\"
				    s = '''single triple
				    line 2'''
				    # real comment
				    return a // b
				""";
		ScannedSource pyScanned = SourceScanner.scan(py, Language.PYTHON);
		assertThat(pyScanned.sanitized()).contains("return a // b");
		assertThat(pyScanned.sanitized()).doesNotContain("docstring");
		assertThat(pyScanned.sanitized()).doesNotContain("real comment");

		String ts = """
				class Box {
				  #count = 0; // private field + comment
				  msg = `line1
				  // not a comment`;
				}
				""";
		ScannedSource tsScanned = SourceScanner.scan(ts, Language.TYPESCRIPT);
		assertThat(tsScanned.sanitized()).contains("#count = 0;");
		assertThat(tsScanned.sanitized()).doesNotContain("private field");
		assertThat(tsScanned.sanitized()).doesNotContain("not a comment");
	}

	@Test
	void preservesExactOneBasedLineNumbersAcrossCrlfAndLf() {
		String crlf = "line1\r\n/* c1\r\n   c2 */\r\n\"multi\r\nline\"\r\nint target = 1;\r\n";
		ScannedSource scanned = SourceScanner.scan(crlf, Language.JAVA);

		int targetOffset = scanned.sanitized().indexOf("int target");
		assertThat(scanned.lineAt(0)).isEqualTo(1);
		assertThat(scanned.lineAt(targetOffset)).isEqualTo(6);
		assertThat(scanned.lineCount()).isEqualTo(7);
	}

	@Test
	void countsArgumentsForEmptyNestedLambdasGenericsAndComparisons() {
		String code = """
				foo();
				foo( /* empty */ );
				foo("");
				foo("a, b", "c(1, 2)");
				foo(bar(1, 2), baz(3, qux(4, 5)));
				exec((a, b) -> { return c(1, 2); }, 9);
				helper(new Pair<String, List<Integer>>(), 3);
				cmp(a < b, c > d);
				""";

		ScannedSource scanned = SourceScanner.scan(code, Language.JAVA);
		String n = scanned.normalized();

		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("foo();")))).isEqualTo(0);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("foo( /*")))).isEqualTo(0);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("foo(\"\")")))).isEqualTo(1);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("foo(\"a, b\"")))).isEqualTo(2);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("foo(bar")))).isEqualTo(2);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("exec(")))).isEqualTo(2);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("helper(")))).isEqualTo(2);
		assertThat(scanned.countArguments(n.indexOf("(", n.indexOf("cmp(")))).isEqualTo(2);
	}

	@Test
	void handlesUnclosedConstructsGracefullyWithoutThrowing() {
		String broken = """
				foo(1, 2
				/* unclosed block comment
				"unclosed string
				""";
		ScannedSource scanned = SourceScanner.scan(broken, Language.JAVA);
		int openParen = scanned.sanitized().indexOf('(');

		assertThat(scanned.countArguments(openParen)).isEqualTo(-1);
		assertThat(scanned.findMatchingParen(openParen)).isEqualTo(-1);
		assertThat(scanned.findMatchingBrace(0)).isEqualTo(-1);
	}

}

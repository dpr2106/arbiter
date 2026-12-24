package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JavaSyntaxEdgeCasesHardeningTest {

	private final JavaSymbolExtractor extractor = new JavaSymbolExtractor();

	@Test
	void textBlocksEmbeddedQuotesAndBracesPreserveLineNumbersAndProduceNoPhantomSymbols() {
		String java = String.join("\n",
				"package com.example;",
				"",
				"public class TextBlockService {",
				"    public String template() {",
				"        String sql = \"\"\"",
				"                SELECT \"hello\" {",
				"                    void fake() { badCall(1, 2); }",
				"                }",
				"                \"\"\";",
				"        return sql;",
				"    }",
				"",
				"    public int afterBlock(String a, int b) {",
				"        return realCall(a);",
				"    }",
				"}");

		FileSymbolSnapshot snap = extractor.extract("TextBlockService.java", java);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName)
				.containsExactlyInAnyOrder(
						"TextBlockService",
						"TextBlockService.template",
						"TextBlockService.afterBlock"
				)
				.doesNotContain("TextBlockService.fake");

		SymbolDefinition afterBlock = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("TextBlockService.afterBlock"))
				.findFirst()
				.orElseThrow();
		assertThat(afterBlock.startLine()).isEqualTo(13);
		assertThat(afterBlock.endLine()).isEqualTo(15);
		assertThat(afterBlock.paramCount()).isEqualTo(2);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount, CallSite::line)
				.containsExactly(org.assertj.core.groups.Tuple.tuple("realCall", 1, 14));
	}

	@Test
	void annotationsWithParensArrayInitializersRecordPatternsThrowsVarargsAndUnnamedVars() {
		String java = String.join("\n",
				"package com.example;",
				"",
				"public class ModernController {",
				"    record Point(int x, int y) {}",
				"",
				"    @RequestMapping(path = \"/a(b)\", method = {GET, POST})",
				"    public String handle(Point p, String... args) throws IOException, SQLException {",
				"        int _ = 42;",
				"        return switch (p) {",
				"            case Point(int x, int y) when x > 0 -> render(x, y);",
				"            case Point(int _, int y) -> fallback(y);",
				"            default -> \"none\";",
				"        };",
				"    }",
				"}");

		FileSymbolSnapshot snap = extractor.extract("ModernController.java", java);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName, SymbolDefinition::kind, SymbolDefinition::paramCount)
				.containsExactlyInAnyOrder(
						org.assertj.core.groups.Tuple.tuple("ModernController", SymbolKind.CLASS, 0),
						org.assertj.core.groups.Tuple.tuple("ModernController.Point", SymbolKind.RECORD, 0),
						org.assertj.core.groups.Tuple.tuple("ModernController.handle", SymbolKind.METHOD, 2)
				);

		SymbolDefinition handle = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("ModernController.handle"))
				.findFirst()
				.orElseThrow();
		assertThat(handle.startLine()).isEqualTo(6);
		assertThat(handle.endLine()).isEqualTo(14);
		assertThat(handle.signature()).isEqualTo("handle(Point, String...)");

		// Switch record patterns `case Point(...)` must NOT be reported as method call sites or declarations.
		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount)
				.containsExactlyInAnyOrder(
						org.assertj.core.groups.Tuple.tuple("render", 2),
						org.assertj.core.groups.Tuple.tuple("fallback", 1)
				)
				.doesNotContain(org.assertj.core.groups.Tuple.tuple("Point", 2));
	}
}

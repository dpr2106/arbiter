package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PythonSyntaxEdgeCasesHardeningTest {

	private final PythonSymbolExtractor extractor = new PythonSymbolExtractor();

	@Test
	void handlesPositionalKeywordSeparatorsContainerDefaultsRawStringsAndFStrings() {
		String py = String.join("\n",
				"class Builder:",
				"    def process(self, a, b, /, *, flag=False):",
				"        s1 = r\"foo\\\\\"",
				"        s2 = r'a\\'b'",
				"        return f\"res={compute(1, 2)}:{a}:{b}:{flag}\"",
				"",
				"    def build(self, items=[1, 2, 3], cfg={\"a\": 1, \"b\": 2},):",
				"        return finalize(items, cfg)");

		FileSymbolSnapshot snap = extractor.extract("builder.py", py);

		SymbolDefinition processFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("Builder.process"))
				.findFirst()
				.orElseThrow();
		assertThat(processFn.paramCount()).isEqualTo(3);

		SymbolDefinition buildFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("Builder.build"))
				.findFirst()
				.orElseThrow();
		assertThat(buildFn.paramCount()).isEqualTo(2);
		assertThat(buildFn.startLine()).isEqualTo(7);
		assertThat(buildFn.endLine()).isEqualTo(8);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount)
				.contains(
						org.assertj.core.groups.Tuple.tuple("compute", 2),
						org.assertj.core.groups.Tuple.tuple("finalize", 2)
				);
	}
}

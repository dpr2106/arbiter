package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TypeScriptSyntaxEdgeCasesHardeningTest {

	private final TypeScriptSymbolExtractor extractor = new TypeScriptSymbolExtractor();

	@Test
	void handlesDestructuredParamsGenericCallsRegexLiteralsAndTrailingCommas() {
		String ts = String.join("\n",
				"const urlRe = /^https?:\\/\\/[^\"]+$/g;",
				"",
				"export function create({ host, port }: Config, [first, second]: number[], retry = true) {",
				"    const lookup = new Map<string, number>();",
				"    const user = api.fetch<UserResponse>(host, { port, retry });",
				"    return helperFn(first, second,);",
				"}",
				"",
				"export const afterRegex = (x: string, y: number,): string => {",
				"    return `${x}:${y}`;",
				"};");

		FileSymbolSnapshot snap = extractor.extract("client.ts", ts);

		SymbolDefinition createFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("create"))
				.findFirst()
				.orElseThrow();
		assertThat(createFn.paramCount()).isEqualTo(3);

		SymbolDefinition afterRegexFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("afterRegex"))
				.findFirst()
				.orElseThrow();
		assertThat(afterRegexFn.paramCount()).isEqualTo(2);
		assertThat(afterRegexFn.startLine()).isEqualTo(9);
		assertThat(afterRegexFn.endLine()).isEqualTo(11);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount)
				.contains(
						org.assertj.core.groups.Tuple.tuple("fetch", 2),
						org.assertj.core.groups.Tuple.tuple("helperFn", 2)
				);
	}
}

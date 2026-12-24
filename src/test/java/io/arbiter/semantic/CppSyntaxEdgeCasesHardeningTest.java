package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CppSyntaxEdgeCasesHardeningTest {

	private final CppSymbolExtractor extractor = new CppSymbolExtractor();

	@Test
	void handlesRawStringsCustomDelimsMemberInitializersExplicitThisAndTrailingReturnTypes() {
		String cpp = String.join("\n",
				"class Server {",
				"public:",
				"    Server(int port);",
				"",
				"    template <typename Self>",
				"    auto& at(this Self&& self, size_t i) {",
				"        return store_[i];",
				"    }",
				"",
				"    auto compute(int a, int b) const noexcept override -> std::pair<int, int> {",
				"        const char* raw1 = R\"( \"unclosed quote { void fake() {} )\";",
				"        const char* raw2 = R\"delim( )\") void fake2() {} )delim\";",
				"        return {a, b};",
				"    }",
				"};",
				"",
				"Server::Server(int port) : port_(port), cache_(1, 2) {",
				"    start();",
				"}",
				"",
				"void invoke() {",
				"    Server s(8080);",
				"    auto& v = s.at(0);",
				"}");

		FileSymbolSnapshot snap = extractor.extract("server.cpp", cpp);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName)
				.doesNotContain("Server.fake", "Server.fake2", "fake", "fake2", "Server.cache_");

		SymbolDefinition atFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("Server::at"))
				.findFirst()
				.orElseThrow();
		assertThat(atFn.paramCount()).isEqualTo(1);

		SymbolDefinition computeFn = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("Server::compute"))
				.findFirst()
				.orElseThrow();
		assertThat(computeFn.paramCount()).isEqualTo(2);
		assertThat(computeFn.startLine()).isEqualTo(10);
		assertThat(computeFn.endLine()).isEqualTo(14);

		SymbolDefinition ctorDef = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("Server::Server") && s.endLine() > s.startLine())
				.findFirst()
				.orElseThrow();
		assertThat(ctorDef.paramCount()).isEqualTo(1);
		assertThat(ctorDef.startLine()).isEqualTo(17);
		assertThat(ctorDef.endLine()).isEqualTo(19);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount)
				.contains(
						org.assertj.core.groups.Tuple.tuple("start", 0),
						org.assertj.core.groups.Tuple.tuple("at", 1)
				);
	}
}

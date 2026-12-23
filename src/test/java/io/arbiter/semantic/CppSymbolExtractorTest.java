package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

class CppSymbolExtractorTest {

	private final CppSymbolExtractor extractor = new CppSymbolExtractor();

	@Test
	void supportsCppAndHeaderExtensions() {
		assertThat(extractor.supports("engine.cpp")).isTrue();
		assertThat(extractor.supports("engine.cc")).isTrue();
		assertThat(extractor.supports("engine.cxx")).isTrue();
		assertThat(extractor.supports("engine.hpp")).isTrue();
		assertThat(extractor.supports("engine.h")).isTrue();
		assertThat(extractor.supports("engine.hh")).isTrue();
		assertThat(extractor.supports("Engine.java")).isFalse();
	}

	@Test
	void extractsNamespacesStructsClassesOutOfLineMethodsTemplatesAndVoidParams() {
		String cpp = """
				#include <string>
				#include <utility>
				#include <vector>

				namespace acme {

				struct TokenInfo {
				    bool valid(void) const {
				        return checkState();
				    }
				};

				class AuthService {
				public:
				    AuthService(int ttl);
				    bool authenticate(const std::string& user, std::vector<std::pair<int, int>> pairs);
				};

				bool AuthService::authenticate(const std::string& user, std::vector<std::pair<int, int>> pairs) {
				    // logger->info("fake inside comment");
				    /* fakeBlocked(1, 2); */
				    auto* client = getClient();
				    if (pairs.size() > 0) {
				        client->verify(user, static_cast<int>(pairs.size()));
				        std::audit::record(user, 1);
				    }
				    return sizeof(user) > 0;
				}

				int freeHelper(int a, int b) {
				    TokenInfo info;
				    return info.valid() ? a + b : 0;
				}

				}
				""";

		FileSymbolSnapshot snap = extractor.extract("src/auth.cpp", cpp);
		assertThat(snap.language()).isEqualTo(Language.CPP);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName, SymbolDefinition::kind, SymbolDefinition::paramCount)
				.containsExactly(
						Tuple.tuple("acme::TokenInfo", SymbolKind.CLASS, 0),
						Tuple.tuple("acme::TokenInfo::valid", SymbolKind.METHOD, 0),
						Tuple.tuple("acme::AuthService", SymbolKind.CLASS, 0),
						Tuple.tuple("acme::AuthService::AuthService", SymbolKind.METHOD, 1),
						Tuple.tuple("acme::AuthService::authenticate", SymbolKind.METHOD, 2),
						Tuple.tuple("acme::AuthService::authenticate", SymbolKind.METHOD, 2),
						Tuple.tuple("acme::freeHelper", SymbolKind.FUNCTION, 2)
				);

		SymbolDefinition outOfLine = snap.symbols().get(5);
		assertThat(outOfLine.signature())
				.isEqualTo("authenticate(const std::string&, std::vector<std::pair<int, int>>)");
		assertThat(outOfLine.startLine()).isEqualTo(19);
		assertThat(outOfLine.endLine()).isEqualTo(28);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::receiver, CallSite::argCount, CallSite::line)
				.containsExactly(
						Tuple.tuple("checkState", null, 0, 9),
						Tuple.tuple("getClient", null, 0, 22),
						Tuple.tuple("size", "pairs", 0, 23),
						Tuple.tuple("verify", "client", 2, 24),
						Tuple.tuple("size", "pairs", 0, 24),
						Tuple.tuple("record", "std::audit", 2, 25),
						Tuple.tuple("valid", "info", 0, 32)
				);
	}

}

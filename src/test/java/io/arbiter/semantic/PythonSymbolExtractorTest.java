package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

class PythonSymbolExtractorTest {

	private final PythonSymbolExtractor extractor = new PythonSymbolExtractor();

	@Test
	void supportsPythonFilesOnly() {
		assertThat(extractor.supports("service.py")).isTrue();
		assertThat(extractor.supports("pkg/worker.PY")).isTrue();
		assertThat(extractor.supports("app.ts")).isFalse();
	}

	@Test
	void handlesSelfClsStaticmethodMultilineParamsNestedClassesAndDocstrings() {
		String py = """
				class AuthService:
				    \"\"\"
				    def fake_in_docstring(self, x):
				        fake_call(1, 2)
				    \"\"\"

				    def __init__(self, ttl: int = 60):
				        self.ttl = ttl

				    async def authenticate(
				        self,
				        user: str,
				        secret: str,
				        strict: bool = False,
				    ) -> bool:
				        # def fake_commented(self): pass
				        return self.verify_secret(user, secret, strict)

				    @classmethod
				    def from_config(cls, path: str):
				        return cls(load_ttl(path))

				    @staticmethod
				    def hash_token(raw: str, salt: str) -> str:
				        return sha256(raw, salt)

				    class NestedHelper:
				        def ping(self):
				            return emit("ok")

				def top_level_worker(order_id: str, retries: int = 3):
				    if retries > 0:
				        return dispatch(order_id, build_payload(order_id, 1))
				    return None
				""";

		FileSymbolSnapshot snap = extractor.extract("auth_service.py", py);
		assertThat(snap.language()).isEqualTo(Language.PYTHON);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName, SymbolDefinition::kind, SymbolDefinition::paramCount)
				.containsExactly(
						Tuple.tuple("AuthService", SymbolKind.CLASS, 0),
						Tuple.tuple("AuthService.__init__", SymbolKind.METHOD, 1),
						Tuple.tuple("AuthService.authenticate", SymbolKind.METHOD, 3),
						Tuple.tuple("AuthService.from_config", SymbolKind.METHOD, 1),
						Tuple.tuple("AuthService.hash_token", SymbolKind.METHOD, 2),
						Tuple.tuple("AuthService.NestedHelper", SymbolKind.CLASS, 0),
						Tuple.tuple("AuthService.NestedHelper.ping", SymbolKind.METHOD, 0),
						Tuple.tuple("top_level_worker", SymbolKind.FUNCTION, 2)
				);

		SymbolDefinition auth = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("AuthService.authenticate"))
				.findFirst().orElseThrow();
		assertThat(auth.signature()).isEqualTo("authenticate(str, str, bool)");
		assertThat(auth.startLine()).isEqualTo(10);
		assertThat(auth.endLine()).isEqualTo(17);

		SymbolDefinition staticMethod = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("AuthService.hash_token"))
				.findFirst().orElseThrow();
		assertThat(staticMethod.signature()).isEqualTo("hash_token(str, str)");
		assertThat(staticMethod.paramCount()).isEqualTo(2);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::receiver, CallSite::argCount, CallSite::line)
				.containsExactly(
						Tuple.tuple("verify_secret", "self", 3, 17),
						Tuple.tuple("cls", null, 1, 21),
						Tuple.tuple("load_ttl", null, 1, 21),
						Tuple.tuple("sha256", null, 2, 25),
						Tuple.tuple("emit", null, 1, 29),
						Tuple.tuple("dispatch", null, 2, 33),
						Tuple.tuple("build_payload", null, 2, 33)
				);
	}

	@Test
	void excludesTrailingBlankAndCommentLinesFromSpan() {
		String py = """
				@route("/health")
				def health():
				    return ok()

				# trailing comment outside function

				x = compute(1, 2)
				""";

		FileSymbolSnapshot snap = extractor.extract("health.py", py);
		assertThat(snap.symbols()).hasSize(1);
		SymbolDefinition health = snap.symbols().getFirst();
		assertThat(health.startLine()).isEqualTo(2);
		assertThat(health.endLine()).isEqualTo(3);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::argCount, CallSite::line)
				.containsExactly(
						Tuple.tuple("ok", 0, 3),
						Tuple.tuple("compute", 2, 7)
				);
	}

}

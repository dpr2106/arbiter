package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

class TypeScriptSymbolExtractorTest {

	private final TypeScriptSymbolExtractor extractor = new TypeScriptSymbolExtractor();

	@Test
	void supportsTypeScriptAndJavaScriptExtensions() {
		assertThat(extractor.supports("app.ts")).isTrue();
		assertThat(extractor.supports("component.tsx")).isTrue();
		assertThat(extractor.supports("index.js")).isTrue();
		assertThat(extractor.supports("widget.jsx")).isTrue();
		assertThat(extractor.supports("mod.mjs")).isTrue();
		assertThat(extractor.supports("legacy.cjs")).isTrue();
		assertThat(extractor.supports("Service.java")).isFalse();
		assertThat(extractor.supports("worker.py")).isFalse();
	}

	@Test
	void extractsExportedAsyncFunctionsClassMethodsAndTypedArrowFunctions() {
		String ts = """
				export interface AuthResult {
				  ok: boolean;
				}

				export class SessionManager {
				  constructor(private readonly ttl: number) {}

				  async authenticate(user: string, secret: string, strict = false): Promise<AuthResult> {
				    const ok = await verifySecret(user, secret, strict);
				    return { ok };
				  }

				  audit(event: string, ...tags: string[]): void {
				    this.logger?.info(event, tags);
				  }
				}

				export async function refreshToken(token: string, force?: boolean): Promise<string> {
				  return issueToken(token, force);
				}

				export const formatUser = (id: number, label = "user"): string => {
				  return normalizeLabel(label, id);
				};

				const doubleScore = x => x * 2;
				""";

		FileSymbolSnapshot snap = extractor.extract("src/auth.ts", ts);
		assertThat(snap.language()).isEqualTo(Language.TYPESCRIPT);

		assertThat(snap.symbols())
				.extracting(SymbolDefinition::qualifiedName, SymbolDefinition::kind, SymbolDefinition::paramCount)
				.containsExactly(
						Tuple.tuple("AuthResult", SymbolKind.INTERFACE, 0),
						Tuple.tuple("SessionManager", SymbolKind.CLASS, 0),
						Tuple.tuple("SessionManager.constructor", SymbolKind.METHOD, 1),
						Tuple.tuple("SessionManager.authenticate", SymbolKind.METHOD, 3),
						Tuple.tuple("SessionManager.audit", SymbolKind.METHOD, 2),
						Tuple.tuple("refreshToken", SymbolKind.FUNCTION, 2),
						Tuple.tuple("formatUser", SymbolKind.FUNCTION, 2),
						Tuple.tuple("doubleScore", SymbolKind.FUNCTION, 1)
				);

		SymbolDefinition auth = snap.symbols().stream()
				.filter(s -> s.qualifiedName().equals("SessionManager.authenticate"))
				.findFirst().orElseThrow();
		assertThat(auth.signature()).isEqualTo("authenticate(string, string, any)");
		assertThat(auth.startLine()).isEqualTo(8);
		assertThat(auth.endLine()).isEqualTo(11);

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::receiver, CallSite::argCount, CallSite::line)
				.containsExactly(
						Tuple.tuple("verifySecret", null, 3, 9),
						Tuple.tuple("info", "this.logger", 2, 14),
						Tuple.tuple("issueToken", null, 2, 19),
						Tuple.tuple("normalizeLabel", null, 2, 23)
				);
	}

	@Test
	void ignoresCommentsTemplateStringsAndKeywordsInJavaScript() {
		String js = """
				// function fakeCommented(a, b) { fakeCall(1, 2); }
				/* const fakeBlock = (x) => { otherFake(x); }; */
				function processOrder(order, client) {
				  const msg = `function fakeTemplate(a) {} callInString(1, 2, 3)`;
				  if (typeof order === 'object') {
				    for (let i = 0; i < 1; i++) {
				      client.submit(order, computeFee(order, 10));
				    }
				  }
				  return new Promise(() => {});
				}
				""";

		FileSymbolSnapshot snap = extractor.extract("orders.js", js);
		assertThat(snap.language()).isEqualTo(Language.JAVASCRIPT);
		assertThat(snap.symbols()).extracting(SymbolDefinition::qualifiedName)
				.containsExactly("processOrder");

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::receiver, CallSite::argCount, CallSite::line)
				.containsExactly(
						Tuple.tuple("submit", "client", 2, 7),
						Tuple.tuple("computeFee", null, 2, 7)
				);
	}

}

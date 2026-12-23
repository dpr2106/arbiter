package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class JavaSymbolExtractorTest {

	private final JavaSymbolExtractor extractor = new JavaSymbolExtractor();

	@Test
	void supportsOnlyJavaFiles() {
		assertThat(extractor.supports("src/AuthService.java")).isTrue();
		assertThat(extractor.supports("src/AUTH.JAVA")).isTrue();
		assertThat(extractor.supports("src/app.ts")).isFalse();
		assertThat(extractor.supports("src/app.py")).isFalse();
	}

	@Test
	void extractsMultiClassRecordInterfaceConstructorsOverloadsAndGenerics() {
		String java = """
				package com.acme;

				import java.util.List;
				import java.util.Map;

				public interface Authenticator {
				    boolean verify(String token);
				}

				public record SessionInfo(String userId, int ttlSeconds) {
				    public boolean isExpired() {
				        return checkExpiry(ttlSeconds);
				    }
				}

				public class AuthService implements Authenticator {
				    private final List<String> audit = List.of("init", "ready");

				    public AuthService(String seed, int retries) {
				        initAudit(seed);
				    }

				    @Override
				    public boolean verify(String token) {
				        return authenticate(token, "default");
				    }

				    public boolean authenticate(String user, String password) {
				        return authenticate(user, password, false);
				    }

				    public boolean authenticate(
				            @Deprecated final String user,
				            Map<String, List<Integer>> claims,
				            boolean strict
				    ) {
				        if (claims != null && !claims.isEmpty()) {
				            for (String key : claims.keySet()) {
				                recordMetric(key, claims.get(key));
				            }
				        }
				        return true;
				    }

				    private static class Helper {
				        void ping(String... tags) {
				            emit("pong");
				        }
				    }
				}
				""";

		FileSymbolSnapshot snap = extractor.extract("src/AuthService.java", java);
		assertThat(snap.language()).isEqualTo(Language.JAVA);

		List<SymbolDefinition> symbols = snap.symbols();
		assertThat(symbols).extracting(SymbolDefinition::qualifiedName, SymbolDefinition::kind)
				.containsExactly(
						org.assertj.core.groups.Tuple.tuple("Authenticator", SymbolKind.INTERFACE),
						org.assertj.core.groups.Tuple.tuple("Authenticator.verify", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("SessionInfo", SymbolKind.RECORD),
						org.assertj.core.groups.Tuple.tuple("SessionInfo.isExpired", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("AuthService", SymbolKind.CLASS),
						org.assertj.core.groups.Tuple.tuple("AuthService.AuthService", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("AuthService.verify", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("AuthService.authenticate", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("AuthService.authenticate", SymbolKind.METHOD),
						org.assertj.core.groups.Tuple.tuple("AuthService.Helper", SymbolKind.CLASS),
						org.assertj.core.groups.Tuple.tuple("AuthService.Helper.ping", SymbolKind.METHOD)
				);

		SymbolDefinition ctor = symbols.stream()
				.filter(s -> s.qualifiedName().equals("AuthService.AuthService"))
				.findFirst().orElseThrow();
		assertThat(ctor.signature()).isEqualTo("AuthService(String, int)");
		assertThat(ctor.paramCount()).isEqualTo(2);
		assertThat(ctor.startLine()).isEqualTo(19);
		assertThat(ctor.endLine()).isEqualTo(21);

		List<SymbolDefinition> authOverloads = symbols.stream()
				.filter(s -> s.qualifiedName().equals("AuthService.authenticate"))
				.toList();
		assertThat(authOverloads).hasSize(2);
		assertThat(authOverloads.get(0).signature()).isEqualTo("authenticate(String, String)");
		assertThat(authOverloads.get(0).paramCount()).isEqualTo(2);
		assertThat(authOverloads.get(1).signature())
				.isEqualTo("authenticate(String, Map<String, List<Integer>>, boolean)");
		assertThat(authOverloads.get(1).paramCount()).isEqualTo(3);

		SymbolDefinition ping = symbols.stream()
				.filter(s -> s.qualifiedName().equals("AuthService.Helper.ping"))
				.findFirst().orElseThrow();
		assertThat(ping.signature()).isEqualTo("ping(String...)");
		assertThat(ping.paramCount()).isEqualTo(1);
	}

	@Test
	void extractsNestedCallSitesAndIgnoresCommentsStringsAndControlKeywords() {
		String java = """
				public class OrderController {
				    // void fakeMethod(String a) { fakeCall(1, 2); }
				    private final Object lock = new Object();

				    public void handle(AuthService auth, String id) {
				        /* anotherFakeCall(1, 2, 3); */
				        String msg = "notACall(1, 2) void fakeInString() {}";
				        if (id != null) {
				            for (int i = 0; i < 1; i++) {
				                synchronized (lock) {
				                    try {
				                        auth.authenticate(id, "secret");
				                    } catch (RuntimeException ex) {
				                        logError(ex, id, 500);
				                    }
				                }
				            }
				        }
				        while (false) {
				            switch (id) {
				                default -> fallback();
				            }
				        }
				        getAudit().record(id);
				    }
				}
				""";

		FileSymbolSnapshot snap = extractor.extract("OrderController.java", java);
		assertThat(snap.symbols()).extracting(SymbolDefinition::qualifiedName)
				.containsExactly("OrderController", "OrderController.handle");

		assertThat(snap.callSites())
				.extracting(CallSite::calleeName, CallSite::receiver, CallSite::argCount, CallSite::line)
				.containsExactly(
						org.assertj.core.groups.Tuple.tuple("authenticate", "auth", 2, 12),
						org.assertj.core.groups.Tuple.tuple("logError", null, 3, 14),
						org.assertj.core.groups.Tuple.tuple("fallback", null, 0, 21),
						org.assertj.core.groups.Tuple.tuple("getAudit", null, 0, 24),
						org.assertj.core.groups.Tuple.tuple("record", "getAudit()", 1, 24)
				);
	}

}

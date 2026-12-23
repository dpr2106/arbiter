package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class SymbolExtractorRegistryTest {

	@Test
	void routesSupportedExtensionsAndSkipsUnsupportedFiles() {
		SymbolExtractorRegistry registry = new SymbolExtractorRegistry();

		assertThat(registry.extract("src/AuthService.java", "class AuthService { void ping() {} }"))
				.isPresent()
				.get()
				.satisfies(s -> assertThat(s.language()).isEqualTo(Language.JAVA));

		assertThat(registry.extract("src/app.ts", "export function run(x: number) { return x; }"))
				.isPresent()
				.get()
				.satisfies(s -> assertThat(s.language()).isEqualTo(Language.TYPESCRIPT));

		assertThat(registry.extract("src/index.jsx", "function App() { return render(); }"))
				.isPresent()
				.get()
				.satisfies(s -> assertThat(s.language()).isEqualTo(Language.JAVASCRIPT));

		assertThat(registry.extract("worker.py", "def run(x):\n    return x\n"))
				.isPresent()
				.get()
				.satisfies(s -> assertThat(s.language()).isEqualTo(Language.PYTHON));

		assertThat(registry.extract("engine.cpp", "int main(void) { return 0; }"))
				.isPresent()
				.get()
				.satisfies(s -> assertThat(s.language()).isEqualTo(Language.CPP));

		assertThat(registry.extract("README.md", "# Title")).isEmpty();
		assertThat(registry.extract("package.json", "{}")).isEmpty();
		assertThat(registry.extract(null, "code")).isEmpty();
	}

	@Test
	void cachesIdenticalContentAndInvalidatesOnContentChange() {
		SymbolExtractorRegistry registry = new SymbolExtractorRegistry();
		String v1 = "class Auth { void login(String u) {} }";
		String v2 = "class Auth { void login(String u, String p) {} }";

		Optional<FileSymbolSnapshot> first = registry.extract("src/Auth.java", v1);
		assertThat(first).isPresent();
		assertThat(registry.cacheMisses()).isEqualTo(1);
		assertThat(registry.cacheHits()).isEqualTo(0);

		// Normalized path variant with identical content must hit cache.
		Optional<FileSymbolSnapshot> second = registry.extract("./src\\Auth.java", v1);
		assertThat(second).isPresent();
		assertThat(registry.cacheHits()).isEqualTo(1);
		assertThat(registry.cacheMisses()).isEqualTo(1);

		// Modified content must miss cache and return new signature.
		Optional<FileSymbolSnapshot> third = registry.extract("src/Auth.java", v2);
		assertThat(third).isPresent();
		assertThat(registry.cacheMisses()).isEqualTo(2);
		assertThat(third.get().symbols().get(1).paramCount()).isEqualTo(2);
	}

	@Test
	void enforcesBoundedLruEviction() {
		SymbolParseCache boundedCache = new SymbolParseCache(2);
		SymbolExtractorRegistry registry = new SymbolExtractorRegistry(boundedCache);

		registry.extract("A.java", "class A {}");
		registry.extract("B.java", "class B {}");
		// Touch A.java so B.java becomes LRU.
		registry.extract("A.java", "class A {}");
		// Adding C.java evicts B.java.
		registry.extract("C.java", "class C {}");

		assertThat(registry.cacheSize()).isEqualTo(2);
		assertThat(registry.cacheHits()).isEqualTo(1);
		assertThat(registry.cacheMisses()).isEqualTo(3);

		// B.java was evicted so extracting it again should miss.
		registry.extract("B.java", "class B {}");
		assertThat(registry.cacheMisses()).isEqualTo(4);
	}

}

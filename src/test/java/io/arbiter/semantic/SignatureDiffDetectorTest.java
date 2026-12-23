package io.arbiter.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import io.arbiter.semantic.SignatureChange.ChangeKind;
import java.util.List;
import org.junit.jupiter.api.Test;

class SignatureDiffDetectorTest {

	private final JavaSymbolExtractor javaExtractor = new JavaSymbolExtractor();
	private final SignatureDiffDetector detector = new SignatureDiffDetector();

	@Test
	void flagsBreakingArityChangeFromTwoToThreeParams() {
		String head = """
				public class AuthService {
				    public boolean authenticate(String user, String password) {
				        return true;
				    }
				}
				""";
		String modified = """
				public class AuthService {
				    public boolean authenticate(String user, String password, String tenantId) {
				        return tenantId != null;
				    }
				}
				""";

		FileSymbolSnapshot baseSnap = javaExtractor.extract("AuthService.java", head);
		FileSymbolSnapshot modSnap = javaExtractor.extract("AuthService.java", modified);

		List<SignatureChange> changes = detector.detect(baseSnap, modSnap);
		assertThat(changes).hasSize(1);
		SignatureChange change = changes.getFirst();
		assertThat(change.symbolName()).isEqualTo("authenticate");
		assertThat(change.qualifiedName()).isEqualTo("AuthService.authenticate");
		assertThat(change.previousParamCount()).isEqualTo(2);
		assertThat(change.currentParamCount()).isEqualTo(3);
		assertThat(change.previousSignature()).isEqualTo("authenticate(String, String)");
		assertThat(change.currentSignature()).isEqualTo("authenticate(String, String, String)");
		assertThat(change.changeKind()).isEqualTo(ChangeKind.MODIFIED);
	}

	@Test
	void doesNotFlagOverloadAdditionWhenOriginalArityIsPreserved() {
		String head = """
				public class AuthService {
				    public boolean authenticate(String user, String password) {
				        return authenticate(user, password, "default");
				    }
				}
				""";
		String withOverload = """
				public class AuthService {
				    public boolean authenticate(String user, String password) {
				        return authenticate(user, password, "default");
				    }

				    public boolean authenticate(String user, String password, String tenantId) {
				        return tenantId != null;
				    }
				}
				""";

		FileSymbolSnapshot baseSnap = javaExtractor.extract("AuthService.java", head);
		FileSymbolSnapshot modSnap = javaExtractor.extract("AuthService.java", withOverload);

		assertThat(detector.detect(baseSnap, modSnap)).isEmpty();
	}

	@Test
	void doesNotFlagBodyOnlyEdit() {
		String head = """
				public class PaymentService {
				    public void charge(String orderId, int cents) {
				        int a = 1;
				    }
				}
				""";
		String bodyEdited = """
				public class PaymentService {
				    public void charge(String orderId, int cents) {
				        int a = 2;
				        int b = 3;
				    }
				}
				""";

		FileSymbolSnapshot baseSnap = javaExtractor.extract("PaymentService.java", head);
		FileSymbolSnapshot modSnap = javaExtractor.extract("PaymentService.java", bodyEdited);

		assertThat(detector.detect(baseSnap, modSnap)).isEmpty();
	}

	@Test
	void flagsDeletedSymbolAsRemoved() {
		String head = """
				public class AuthService {
				    public boolean authenticate(String user, String password) {
				        return true;
				    }
				    public void legacyLogout(String user) {
				    }
				}
				""";
		String removed = """
				public class AuthService {
				    public boolean authenticate(String user, String password) {
				        return true;
				    }
				}
				""";

		FileSymbolSnapshot baseSnap = javaExtractor.extract("AuthService.java", head);
		FileSymbolSnapshot modSnap = javaExtractor.extract("AuthService.java", removed);

		List<SignatureChange> changes = detector.detect(baseSnap, modSnap);
		assertThat(changes).hasSize(1);
		SignatureChange change = changes.getFirst();
		assertThat(change.symbolName()).isEqualTo("legacyLogout");
		assertThat(change.changeKind()).isEqualTo(ChangeKind.REMOVED);
		assertThat(change.previousParamCount()).isEqualTo(1);
		assertThat(change.currentParamCount()).isEqualTo(-1);
		assertThat(change.currentSignature()).isNull();
	}

}

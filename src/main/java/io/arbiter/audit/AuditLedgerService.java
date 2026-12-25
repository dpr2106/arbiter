package io.arbiter.audit;

import io.arbiter.policy.SecretFirewall;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Records tamper-evident SHA-256 hash-chained audit receipts across Arbiter lifecycle,
 * policy, hook, snapshot, and merge queue operations, redacting any secret material
 * before hashing and persisting to {@code audit_ledger}.
 */
@Service
public class AuditLedgerService {

	private final AuditLedgerRepository repository;
	private final ObjectMapper objectMapper;

	public AuditLedgerService(AuditLedgerRepository repository, ObjectMapper objectMapper) {
		this.repository = repository;
		this.objectMapper = objectMapper;
	}

	public AuditEntry record(
			String repoPath,
			String agentId,
			String actor,
			AuditAction action,
			String outcome,
			String resourceRef,
			Map<String, Object> details
	) {
		String safeResource = resourceRef == null ? null : SecretFirewall.redactText(resourceRef);
		Map<String, Object> sanitized = sanitizeMap(details);
		String detailsJson = objectMapper.writeValueAsString(sanitized);
		String safeDetailsJson = SecretFirewall.redactText(detailsJson);
		return repository.append(repoPath, agentId, actor, action, outcome, safeResource, safeDetailsJson);
	}

	public List<AuditEntry> query(String repoPath, String agentId, AuditAction action, int limit) {
		return repository.query(repoPath, agentId, action, limit);
	}

	public AuditChainVerification verifyChain() {
		return repository.verifyChain();
	}

	public long count() {
		return repository.count();
	}

	private Map<String, Object> sanitizeMap(Map<String, Object> input) {
		if (input == null || input.isEmpty()) {
			return Map.of();
		}
		Map<String, Object> result = new LinkedHashMap<>();
		for (Map.Entry<String, Object> entry : input.entrySet()) {
			if (entry.getKey() == null) {
				continue;
			}
			result.put(entry.getKey(), sanitizeValue(entry.getValue()));
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private Object sanitizeValue(Object value) {
		if (value == null) {
			return null;
		}
		if (value instanceof String str) {
			return SecretFirewall.redactText(str);
		}
		if (value instanceof Map<?, ?> rawMap) {
			Map<String, Object> nested = new LinkedHashMap<>();
			for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
				if (entry.getKey() != null) {
					nested.put(String.valueOf(entry.getKey()), sanitizeValue(entry.getValue()));
				}
			}
			return nested;
		}
		if (value instanceof Collection<?> col) {
			List<Object> list = new ArrayList<>(col.size());
			for (Object item : col) {
				list.add(sanitizeValue(item));
			}
			return list;
		}
		if (value instanceof Enum<?> e) {
			return e.name();
		}
		return value;
	}

}

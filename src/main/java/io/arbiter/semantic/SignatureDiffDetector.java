package io.arbiter.semantic;

import io.arbiter.semantic.SignatureChange.ChangeKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Overload-aware detector comparing baseline (HEAD) and modified {@link FileSymbolSnapshot}s
 * to emit breaking signature arity changes and symbol removals.
 */
@Component
public class SignatureDiffDetector {

	public List<SignatureChange> detect(FileSymbolSnapshot baseline, FileSymbolSnapshot current) {
		if (baseline == null) {
			return List.of();
		}

		List<SymbolDefinition> baseCallables = baseline.symbols().stream()
				.filter(SymbolDefinition::isCallable)
				.toList();
		if (baseCallables.isEmpty()) {
			return List.of();
		}

		if (current == null) {
			List<SignatureChange> allRemoved = new ArrayList<>(baseCallables.size());
			for (SymbolDefinition baseSym : baseCallables) {
				allRemoved.add(new SignatureChange(
						baseline.filePath(),
						baseSym.name(),
						baseSym.qualifiedName(),
						baseSym.signature(),
						null,
						baseSym.paramCount(),
						-1,
						ChangeKind.REMOVED,
						baseSym.startLine(),
						baseSym.endLine(),
						baseSym.minRequiredParams(),
						-1
				));
			}
			return List.copyOf(allRemoved);
		}

		Map<CallableKey, List<SymbolDefinition>> baseByName = groupCallables(baseCallables);
		Map<CallableKey, List<SymbolDefinition>> currentByName = groupCallables(
				current.symbols().stream().filter(SymbolDefinition::isCallable).toList()
		);

		List<SignatureChange> changes = new ArrayList<>();
		for (SymbolDefinition baseSym : baseCallables) {
			CallableKey key = new CallableKey(Objects.toString(baseSym.enclosingType(), ""), baseSym.name());
			List<SymbolDefinition> currentMatches = currentByName.getOrDefault(key, List.of());

			if (currentMatches.isEmpty()) {
				changes.add(new SignatureChange(
						current.filePath(),
						baseSym.name(),
						baseSym.qualifiedName(),
						baseSym.signature(),
						null,
						baseSym.paramCount(),
						-1,
						ChangeKind.REMOVED,
						baseSym.startLine(),
						baseSym.endLine(),
						baseSym.minRequiredParams(),
						-1
				));
				continue;
			}

			boolean arityPreserved = currentMatches.stream()
					.anyMatch(cur -> cur.coversArityRangeOf(baseSym));
			if (arityPreserved) {
				continue;
			}

			List<SymbolDefinition> baseMatches = baseByName.getOrDefault(key, List.of());
			SymbolDefinition replacement = pickReplacementCandidate(baseMatches, currentMatches);
			changes.add(new SignatureChange(
					current.filePath(),
					baseSym.name(),
					baseSym.qualifiedName(),
					baseSym.signature(),
					replacement.signature(),
					baseSym.paramCount(),
					replacement.paramCount(),
					ChangeKind.MODIFIED,
					replacement.startLine(),
					replacement.endLine(),
					baseSym.minRequiredParams(),
					replacement.minRequiredParams()
			));
		}

		return List.copyOf(changes);
	}

	private static SymbolDefinition pickReplacementCandidate(
			List<SymbolDefinition> baseMatches,
			List<SymbolDefinition> currentMatches
	) {
		for (SymbolDefinition cur : currentMatches) {
			boolean existedWithSameArity = baseMatches.stream()
					.anyMatch(b -> b.paramCount() == cur.paramCount());
			if (!existedWithSameArity) {
				return cur;
			}
		}
		return currentMatches.getFirst();
	}

	private static Map<CallableKey, List<SymbolDefinition>> groupCallables(List<SymbolDefinition> symbols) {
		Map<CallableKey, List<SymbolDefinition>> grouped = new LinkedHashMap<>();
		for (SymbolDefinition sym : symbols) {
			CallableKey key = new CallableKey(Objects.toString(sym.enclosingType(), ""), sym.name());
			grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sym);
		}
		return grouped;
	}

	private record CallableKey(String enclosingType, String name) {
	}

}

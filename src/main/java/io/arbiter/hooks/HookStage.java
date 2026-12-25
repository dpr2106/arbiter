package io.arbiter.hooks;

import io.arbiter.worktree.WorktreeException;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/**
 * Supported Git hook lifecycle stages evaluated by Arbiter.
 */
public enum HookStage {
	PRE_COMMIT("pre-commit"),
	PRE_PUSH("pre-push");

	private final String hookName;

	HookStage(String hookName) {
		this.hookName = hookName;
	}

	public String hookName() {
		return hookName;
	}

	public static HookStage fromString(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"stage is required (allowed: PRE_COMMIT, PRE_PUSH)"
			);
		}
		String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
		return switch (normalized) {
			case "PRE_COMMIT" -> PRE_COMMIT;
			case "PRE_PUSH" -> PRE_PUSH;
			default -> throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Invalid hook stage '" + raw + "'. Allowed: PRE_COMMIT, PRE_PUSH"
			);
		};
	}

}

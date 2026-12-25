package io.arbiter.hooks;

import io.arbiter.worktree.GitWorktreeService;
import io.arbiter.worktree.GitWorktreeService.GitResult;
import io.arbiter.worktree.WorktreeException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Installs, inspects, chains, and uninstalls Arbiter-managed POSIX Git hooks ({@code pre-commit},
 * {@code pre-push}) using {@code git rev-parse --path-format=absolute --git-path hooks} so
 * main repositories, linked worktrees, and custom {@code core.hooksPath} configs work seamlessly.
 */
@Service
public class GitHookInstallerService {

	public static final String MANAGED_MARKER = "# ARBITER-MANAGED-HOOK";
	public static final String DAEMON_URL_PREFIX = "# ARBITER-DAEMON-URL=";
	public static final String DEFAULT_DAEMON_URL = "http://127.0.0.1:8080";
	private static final List<String> DEFAULT_HOOKS = List.of("pre-commit", "pre-push");
	private static final Set<String> SUPPORTED_HOOKS = Set.of("pre-commit", "pre-push");
	private static final Pattern UNSAFE_URL_CHARS = Pattern.compile("[\\s;|&$`'\"<>\\\\(){}\\[\\]]");

	private final GitWorktreeService gitWorktreeService;

	public GitHookInstallerService(GitWorktreeService gitWorktreeService) {
		this.gitWorktreeService = gitWorktreeService;
	}

	public record HookInstallRequest(
			String repoPath,
			String daemonUrl,
			List<String> hooks,
			Boolean failOpen
	) {
	}

	public record HookUninstallRequest(
			String repoPath,
			List<String> hooks
	) {
	}

	public record InstalledHookInfo(
			String hook,
			String path,
			boolean installed,
			boolean managedByArbiter,
			boolean hasBackup,
			String daemonUrl
	) {
	}

	public record HookInstallResult(
			String repoPath,
			String hooksDir,
			String daemonUrl,
			boolean failOpen,
			List<InstalledHookInfo> hooks
	) {
	}

	public record HookUninstallResult(
			String repoPath,
			String hooksDir,
			List<String> removedHooks,
			List<String> restoredBackups
	) {
	}

	public record HookStatusResponse(
			String repoPath,
			String hooksDir,
			String configuredDaemonUrl,
			List<InstalledHookInfo> hooks
	) {
	}

	public HookInstallResult installHooks(HookInstallRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Hook install request body is required");
		}
		return installHooks(
				request.repoPath(),
				request.daemonUrl(),
				request.hooks(),
				Boolean.TRUE.equals(request.failOpen())
		);
	}

	public HookInstallResult installHooks(
			String rawRepoPath,
			String rawDaemonUrl,
			List<String> rawHooks,
			boolean failOpen
	) {
		Path repoDir = resolveGitTopLevel(rawRepoPath);
		String daemonUrl = validateDaemonUrl(rawDaemonUrl);
		List<String> hooks = validateHookNames(rawHooks);
		Path hooksDir = resolveHooksDirectory(repoDir);

		try {
			Files.createDirectories(hooksDir);
		} catch (IOException ex) {
			throw new WorktreeException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to create hooks directory " + hooksDir + ": " + ex.getMessage(),
					ex
			);
		}

		List<InstalledHookInfo> installed = new ArrayList<>(hooks.size());
		for (String hook : hooks) {
			Path hookFile = hooksDir.resolve(hook);
			Path backupFile = hooksDir.resolve(hook + ".arbiter-backup");

			try {
				if (Files.exists(hookFile) && !isManagedHook(hookFile) && !Files.exists(backupFile)) {
					Files.move(hookFile, backupFile, StandardCopyOption.REPLACE_EXISTING);
				}
				String script = buildHookScript(hook, daemonUrl, failOpen);
				Files.writeString(hookFile, script, StandardCharsets.UTF_8);
				makeExecutable(hookFile);
			} catch (IOException ex) {
				throw new WorktreeException(
						HttpStatus.INTERNAL_SERVER_ERROR,
						"Failed to write Git hook " + hookFile + ": " + ex.getMessage(),
						ex
				);
			}

			installed.add(inspectHook(hook, hooksDir));
		}

		return new HookInstallResult(
				repoDir.toString().replace('\\', '/'),
				hooksDir.toString().replace('\\', '/'),
				daemonUrl,
				failOpen,
				List.copyOf(installed)
		);
	}

	public HookUninstallResult uninstallHooks(HookUninstallRequest request) {
		if (request == null) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Hook uninstall request body is required");
		}
		return uninstallHooks(request.repoPath(), request.hooks());
	}

	public HookUninstallResult uninstallHooks(String rawRepoPath, List<String> rawHooks) {
		Path repoDir = resolveGitTopLevel(rawRepoPath);
		List<String> hooks = validateHookNames(rawHooks);
		Path hooksDir = resolveHooksDirectory(repoDir);

		List<String> removed = new ArrayList<>();
		List<String> restored = new ArrayList<>();

		for (String hook : hooks) {
			Path hookFile = hooksDir.resolve(hook);
			Path backupFile = hooksDir.resolve(hook + ".arbiter-backup");

			if (Files.exists(hookFile)) {
				if (!isManagedHook(hookFile)) {
					throw new WorktreeException(
							HttpStatus.CONFLICT,
							"Refusing to remove non-Arbiter hook at " + hookFile
					);
				}
				try {
					Files.delete(hookFile);
					removed.add(hook);
					if (Files.exists(backupFile)) {
						Files.move(backupFile, hookFile, StandardCopyOption.REPLACE_EXISTING);
						makeExecutable(hookFile);
						restored.add(hook);
					}
				} catch (IOException ex) {
					throw new WorktreeException(
							HttpStatus.INTERNAL_SERVER_ERROR,
							"Failed to uninstall Git hook " + hookFile + ": " + ex.getMessage(),
							ex
					);
				}
			} else if (Files.exists(backupFile)) {
				try {
					Files.move(backupFile, hookFile, StandardCopyOption.REPLACE_EXISTING);
					makeExecutable(hookFile);
					restored.add(hook);
				} catch (IOException ex) {
					throw new WorktreeException(
							HttpStatus.INTERNAL_SERVER_ERROR,
							"Failed to restore backup hook " + backupFile + ": " + ex.getMessage(),
							ex
					);
				}
			}
		}

		return new HookUninstallResult(
				repoDir.toString().replace('\\', '/'),
				hooksDir.toString().replace('\\', '/'),
				List.copyOf(removed),
				List.copyOf(restored)
		);
	}

	public HookStatusResponse getHookStatus(String rawRepoPath) {
		Path repoDir = resolveGitTopLevel(rawRepoPath);
		Path hooksDir = resolveHooksDirectory(repoDir);

		List<InstalledHookInfo> infos = new ArrayList<>(DEFAULT_HOOKS.size());
		String configuredDaemonUrl = null;
		for (String hook : DEFAULT_HOOKS) {
			InstalledHookInfo info = inspectHook(hook, hooksDir);
			infos.add(info);
			if (configuredDaemonUrl == null && info.daemonUrl() != null) {
				configuredDaemonUrl = info.daemonUrl();
			}
		}

		return new HookStatusResponse(
				repoDir.toString().replace('\\', '/'),
				hooksDir.toString().replace('\\', '/'),
				configuredDaemonUrl,
				List.copyOf(infos)
		);
	}

	public Path resolveHooksDirectory(Path repoDir) {
		GitResult result = gitWorktreeService.runGitCommand(
				repoDir,
				List.of("rev-parse", "--path-format=absolute", "--git-path", "hooks")
		);
		if (result.exitCode() != 0 || result.output().isBlank()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"Failed to resolve Git hooks directory for " + repoDir + ": " + result.output()
			);
		}
		String rawLine = result.output().strip().split("\\r?\\n")[0].trim();
		return Path.of(rawLine).toAbsolutePath().normalize();
	}

	private Path resolveGitTopLevel(String rawRepoPath) {
		if (rawRepoPath == null || rawRepoPath.isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath is required");
		}
		Path requested;
		try {
			requested = Path.of(rawRepoPath.trim()).toAbsolutePath().normalize();
		} catch (InvalidPathException ex) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid repoPath: " + rawRepoPath, ex);
		}
		if (!Files.isDirectory(requested)) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "repoPath is not an existing directory: " + rawRepoPath);
		}

		GitResult top = gitWorktreeService.runGitCommand(requested, List.of("rev-parse", "--show-toplevel"));
		if (top.exitCode() != 0 || top.output().isBlank()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"repoPath is not inside a Git repository: " + rawRepoPath
			);
		}
		return Path.of(top.output().strip()).toAbsolutePath().normalize();
	}

	static String validateDaemonUrl(String rawDaemonUrl) {
		String candidate = (rawDaemonUrl == null || rawDaemonUrl.isBlank())
				? DEFAULT_DAEMON_URL
				: rawDaemonUrl.trim();
		if (UNSAFE_URL_CHARS.matcher(candidate).find()) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"daemonUrl contains disallowed whitespace or shell metacharacters"
			);
		}
		URI uri;
		try {
			uri = URI.create(candidate);
		} catch (IllegalArgumentException ex) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "Invalid daemonUrl: " + candidate, ex);
		}
		String scheme = uri.getScheme();
		if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
			throw new WorktreeException(
					HttpStatus.BAD_REQUEST,
					"daemonUrl must use http:// or https:// scheme"
			);
		}
		if (uri.getHost() == null || uri.getHost().isBlank()) {
			throw new WorktreeException(HttpStatus.BAD_REQUEST, "daemonUrl must specify a valid host");
		}
		String normalized = uri.toString();
		while (normalized.endsWith("/")) {
			normalized = normalized.substring(0, normalized.length() - 1);
		}
		return normalized;
	}

	private static List<String> validateHookNames(List<String> rawHooks) {
		if (rawHooks == null || rawHooks.isEmpty()) {
			return DEFAULT_HOOKS;
		}
		Set<String> validated = new LinkedHashSet<>();
		for (String raw : rawHooks) {
			if (raw == null || raw.isBlank()) {
				throw new WorktreeException(HttpStatus.BAD_REQUEST, "Hook name must not be blank");
			}
			String clean = raw.trim().toLowerCase(Locale.ROOT);
			if (!SUPPORTED_HOOKS.contains(clean)) {
				throw new WorktreeException(
						HttpStatus.BAD_REQUEST,
						"Unsupported Git hook '" + raw + "'. Supported: pre-commit, pre-push"
				);
			}
			validated.add(clean);
		}
		return List.copyOf(validated);
	}

	private InstalledHookInfo inspectHook(String hook, Path hooksDir) {
		Path hookFile = hooksDir.resolve(hook);
		Path backupFile = hooksDir.resolve(hook + ".arbiter-backup");
		boolean installed = Files.exists(hookFile);
		boolean managed = installed && isManagedHook(hookFile);
		boolean hasBackup = Files.exists(backupFile);
		String daemonUrl = managed ? extractDaemonUrl(hookFile) : null;
		return new InstalledHookInfo(
				hook,
				hookFile.toString().replace('\\', '/'),
				installed,
				managed,
				hasBackup,
				daemonUrl
		);
	}

	private static boolean isManagedHook(Path hookFile) {
		try {
			return Files.readString(hookFile, StandardCharsets.UTF_8).contains(MANAGED_MARKER);
		} catch (IOException ex) {
			return false;
		}
	}

	private static String extractDaemonUrl(Path hookFile) {
		try {
			for (String line : Files.readAllLines(hookFile, StandardCharsets.UTF_8)) {
				if (line.startsWith(DAEMON_URL_PREFIX)) {
					return line.substring(DAEMON_URL_PREFIX.length()).trim();
				}
			}
		} catch (IOException ignored) {
		}
		return null;
	}

	private static void makeExecutable(Path hookFile) throws IOException {
		hookFile.toFile().setExecutable(true, false);
		try {
			Set<PosixFilePermission> perms = new LinkedHashSet<>(Files.getPosixFilePermissions(hookFile));
			perms.add(PosixFilePermission.OWNER_EXECUTE);
			perms.add(PosixFilePermission.GROUP_EXECUTE);
			perms.add(PosixFilePermission.OTHERS_EXECUTE);
			Files.setPosixFilePermissions(hookFile, perms);
		} catch (UnsupportedOperationException ignored) {
			// Windows default filesystem uses NTFS ACLs; File.setExecutable suffices.
		}
	}

	private static String buildHookScript(String hookName, String daemonUrl, boolean failOpen) {
		HookStage stage = HookStage.fromString(hookName);
		String failOpenVal = failOpen ? "1" : "0";
		String template = """
				#!/bin/sh
				# ARBITER-MANAGED-HOOK
				# ARBITER-DAEMON-URL=__DAEMON_URL__
				# ARBITER-HOOK-NAME=__HOOK_NAME__

				HOOK_NAME="__HOOK_NAME__"
				STAGE="__STAGE__"
				DAEMON_URL="${ARBITER_DAEMON_URL:-__DAEMON_URL__}"
				FAIL_OPEN="${ARBITER_HOOK_FAIL_OPEN:-__FAIL_OPEN__}"

				json_escape() {
				  printf '%s' "$1" | sed 's/\\\\/\\\\\\\\/g; s/"/\\\\"/g'
				}

				TOP_LEVEL="$(git rev-parse --show-toplevel 2>/dev/null || pwd)"
				BRANCH="$(git rev-parse --abbrev-ref HEAD 2>/dev/null || printf 'HEAD')"

				ESC_REPO="$(json_escape "$TOP_LEVEL")"
				ESC_WORKTREE="$(json_escape "$TOP_LEVEL")"
				ESC_BRANCH="$(json_escape "$BRANCH")"

				PAYLOAD=$(printf '{"stage":"%s","repoPath":"%s","worktreePath":"%s","branch":"%s"}' "$STAGE" "$ESC_REPO" "$ESC_WORKTREE" "$ESC_BRANCH")

				RESPONSE=$(curl -sS -m 10 -H "Content-Type: application/json" -d "$PAYLOAD" -w "\\n%{http_code}" "$DAEMON_URL/api/hooks/evaluate" 2>&1)
				CURL_RC=$?

				run_backup_hook() {
				  BACKUP_HOOK="$(dirname "$0")/$HOOK_NAME.arbiter-backup"
				  if [ -f "$BACKUP_HOOK" ]; then
				    if [ -x "$BACKUP_HOOK" ]; then
				      "$BACKUP_HOOK" "$@"
				    else
				      sh "$BACKUP_HOOK" "$@"
				    fi
				    return $?
				  fi
				  return 0
				}

				if [ "$CURL_RC" -ne 0 ]; then
				  if [ "$FAIL_OPEN" = "1" ]; then
				    printf '[arbiter] Warning: daemon unreachable at %s (fail-open enabled); continuing %s\\n' "$DAEMON_URL" "$HOOK_NAME" >&2
				    run_backup_hook "$@"
				    exit $?
				  fi
				  printf '[arbiter] Blocked %s: daemon unreachable at %s (%s)\\n' "$HOOK_NAME" "$DAEMON_URL" "$RESPONSE" >&2
				  exit 1
				fi

				HTTP_CODE=$(printf '%s\\n' "$RESPONSE" | tail -n 1)
				BODY=$(printf '%s\\n' "$RESPONSE" | sed '$d')

				if [ "$HTTP_CODE" = "200" ] && printf '%s' "$BODY" | grep -q '"allowed"[[:space:]]*:[[:space:]]*true'; then
				  run_backup_hook "$@"
				  exit $?
				fi

				printf '[arbiter] Blocked %s by Arbiter policy (HTTP %s):\\n%s\\n' "$HOOK_NAME" "$HTTP_CODE" "$BODY" >&2
				exit 1
				""";

		return template
				.replace("__DAEMON_URL__", daemonUrl)
				.replace("__HOOK_NAME__", hookName)
				.replace("__STAGE__", stage.name())
				.replace("__FAIL_OPEN__", failOpenVal)
				.replace("\r\n", "\n")
				.replace('\r', '\n');
	}

}

package io.arbiter.cli;

import io.arbiter.policy.SecretFirewall;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.ObjectMapper;

/**
 * Formats CLI tables, key-value sections, status badges, and JSON responses.
 */
public final class CliOutput {

	private static final String ANSI_RESET = "\u001B[0m";
	private static final String ANSI_BOLD = "\u001B[1m";
	private static final String ANSI_DIM = "\u001B[2m";
	private static final String ANSI_RED = "\u001B[31m";
	private static final String ANSI_GREEN = "\u001B[32m";
	private static final String ANSI_YELLOW = "\u001B[33m";
	private static final String ANSI_CYAN = "\u001B[36m";

	private static final Set<String> GREEN_STATUSES = Set.of(
			"OK", "UP", "ACTIVE", "MERGED", "VALID", "ALLOWED", "PASS", "COMPLETED", "RESOLVED", "TRUE"
	);
	private static final Set<String> YELLOW_STATUSES = Set.of(
			"WARN", "QUEUED", "VERIFYING", "DISMISSED", "PARTIAL", "CANCELLED", "OPEN"
	);
	private static final Set<String> RED_STATUSES = Set.of(
			"BLOCKED", "FROZEN", "TAMPERED", "FAIL", "FAILED", "FAILED_VERIFICATION",
			"INTERACTION_FAILURE", "CONFLICT", "CRITICAL", "HIGH", "FALSE"
	);

	private final boolean colorEnabled;
	private final PrintStream out;
	private final PrintStream err;
	private final ObjectMapper objectMapper;

	public CliOutput(boolean colorEnabled, PrintStream out, PrintStream err, ObjectMapper objectMapper) {
		this.colorEnabled = colorEnabled;
		this.out = out;
		this.err = err;
		this.objectMapper = objectMapper;
	}

	public String badge(String rawStatus) {
		String safe = safeText(rawStatus);
		if (!colorEnabled) {
			return "[" + safe + "]";
		}
		String upper = safe.toUpperCase(Locale.ROOT);
		if (GREEN_STATUSES.contains(upper)) {
			return ANSI_GREEN + "[" + safe + "]" + ANSI_RESET;
		}
		if (YELLOW_STATUSES.contains(upper)) {
			return ANSI_YELLOW + "[" + safe + "]" + ANSI_RESET;
		}
		if (RED_STATUSES.contains(upper)) {
			return ANSI_RED + "[" + safe + "]" + ANSI_RESET;
		}
		return ANSI_CYAN + "[" + safe + "]" + ANSI_RESET;
	}

	public void section(String title) {
		String clean = safeText(title);
		out.println(colorEnabled ? ANSI_BOLD + clean + ANSI_RESET : clean);
	}

	public void kv(String key, Object value) {
		String valStr = value == null ? "-" : safeText(String.valueOf(value));
		String keyStr = safeText(key);
		if (colorEnabled) {
			out.printf("  %s%-22s%s %s%n", ANSI_DIM, keyStr + ":", ANSI_RESET, valStr);
		} else {
			out.printf("  %-22s %s%n", keyStr + ":", valStr);
		}
	}

	public void table(List<String> headers, List<List<String>> rows) {
		int cols = headers.size();
		int[] widths = new int[cols];
		for (int c = 0; c < cols; c++) {
			widths[c] = safeText(headers.get(c)).length();
		}

		List<List<String>> cleanRows = new ArrayList<>(rows.size());
		for (List<String> row : rows) {
			List<String> cleaned = new ArrayList<>(cols);
			for (int c = 0; c < cols; c++) {
				String cell = c < row.size() && row.get(c) != null ? safeText(row.get(c)) : "-";
				cleaned.add(cell);
				widths[c] = Math.max(widths[c], visibleLength(cell));
			}
			cleanRows.add(cleaned);
		}

		StringBuilder headerLine = new StringBuilder();
		StringBuilder sepLine = new StringBuilder();
		for (int c = 0; c < cols; c++) {
			if (c > 0) {
				headerLine.append("  ");
				sepLine.append("  ");
			}
			String h = safeText(headers.get(c));
			headerLine.append(padRight(h, widths[c]));
			sepLine.append("-".repeat(widths[c]));
		}
		out.println(colorEnabled ? ANSI_BOLD + headerLine + ANSI_RESET : headerLine);
		out.println(colorEnabled ? ANSI_DIM + sepLine + ANSI_RESET : sepLine);

		for (List<String> row : cleanRows) {
			StringBuilder rowLine = new StringBuilder();
			for (int c = 0; c < cols; c++) {
				if (c > 0) {
					rowLine.append("  ");
				}
				rowLine.append(padRight(row.get(c), widths[c]));
			}
			out.println(rowLine);
		}
	}

	public void printJson(Object value) {
		String serialized = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
		out.println(SecretFirewall.redactText(serialized));
	}

	public void printRawJson(String rawJson) {
		try {
			Object parsed = objectMapper.readValue(rawJson, Object.class);
			printJson(parsed);
		} catch (Exception ex) {
			out.println(SecretFirewall.redactText(rawJson));
		}
	}

	public void info(String message) {
		out.println(safeText(message));
	}

	public void error(String message) {
		String clean = safeText(message);
		err.println(colorEnabled ? ANSI_RED + "Error: " + clean + ANSI_RESET : "Error: " + clean);
	}

	public static String safeText(String raw) {
		if (raw == null) {
			return "-";
		}
		return SecretFirewall.redactText(raw);
	}

	public static String truncate(String raw, int maxLen) {
		String safe = safeText(raw);
		if (safe.length() <= maxLen || maxLen < 4) {
			return safe;
		}
		return safe.substring(0, maxLen - 3) + "...";
	}

	private static String padRight(String text, int width) {
		int pad = width - visibleLength(text);
		return pad > 0 ? text + " ".repeat(pad) : text;
	}

	private static int visibleLength(String text) {
		if (text == null) {
			return 0;
		}
		return text.replaceAll("\u001B\\[[;\\d]*m", "").length();
	}

}

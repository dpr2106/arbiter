package io.arbiter.semantic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Thread-safe bounded LRU cache of parsed {@link FileSymbolSnapshot}s keyed by
 * normalized file path and content SHA-256 digest.
 */
public class SymbolParseCache {

	public static final int DEFAULT_MAX_ENTRIES = 2048;
	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final int maxEntries;
	private final Map<CacheKey, FileSymbolSnapshot> lru;
	private final AtomicLong hits = new AtomicLong(0);
	private final AtomicLong misses = new AtomicLong(0);

	public SymbolParseCache() {
		this(DEFAULT_MAX_ENTRIES);
	}

	public SymbolParseCache(int maxEntries) {
		this.maxEntries = Math.max(1, maxEntries);
		this.lru = new LinkedHashMap<>(16, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<CacheKey, FileSymbolSnapshot> eldest) {
				return size() > SymbolParseCache.this.maxEntries;
			}
		};
	}

	public FileSymbolSnapshot getOrParse(
			String filePath,
			String content,
			Supplier<FileSymbolSnapshot> parser
	) {
		String normalizedPath = normalizePath(filePath);
		String safeContent = content == null ? "" : content;
		CacheKey key = new CacheKey(normalizedPath, sha256Hex(safeContent));

		synchronized (lru) {
			FileSymbolSnapshot cached = lru.get(key);
			if (cached != null) {
				hits.incrementAndGet();
				return cached;
			}
		}

		misses.incrementAndGet();
		FileSymbolSnapshot parsed = parser.get();
		synchronized (lru) {
			lru.put(key, parsed);
		}
		return parsed;
	}

	public long hits() {
		return hits.get();
	}

	public long misses() {
		return misses.get();
	}

	public int size() {
		synchronized (lru) {
			return lru.size();
		}
	}

	public void clear() {
		synchronized (lru) {
			lru.clear();
		}
	}

	static String normalizePath(String filePath) {
		if (filePath == null) {
			return "";
		}
		String norm = filePath.trim().replace('\\', '/');
		while (norm.startsWith("./")) {
			norm = norm.substring(2);
		}
		if (IS_WINDOWS || (norm.length() >= 2 && norm.charAt(1) == ':')) {
			norm = norm.toLowerCase(Locale.ROOT);
		}
		return norm;
	}

	private static String sha256Hex(String input) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
		}
	}

	private record CacheKey(String normalizedPath, String contentSha256) {
	}

}

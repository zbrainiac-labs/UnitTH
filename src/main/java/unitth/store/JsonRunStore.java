/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Run store kept in one JSON file per project (the format before the SQLite
 * store; still readable and writable with <code>--store-type json</code>).
 */
public final class JsonRunStore extends RunStore {

	/** First member of every store file; also used to keep it out of the report input. */
	public static final String HEADER = "{\"format\":\"unitth-store\"";
	static final long SCHEMA_VERSION = 1;

	private final Path file;

	private JsonRunStore(Path file) {
		this.file = file;
	}

	/** Loads the store, or returns an empty one if the file does not exist yet. */
	@SuppressWarnings("unchecked")
	public static JsonRunStore load(Path file) throws IOException {
		JsonRunStore store = new JsonRunStore(file);
		if (!Files.exists(file)) {
			return store;
		}
		Object doc;
		try {
			doc = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
		} catch (IllegalArgumentException e) {
			throw new IOException("Run store '" + file + "' is not valid JSON: " + e.getMessage(), e);
		}
		if (!(doc instanceof Map<?, ?> m) || !FORMAT.equals(m.get("format"))) {
			throw new IOException("'" + file + "' is not a UnitTH run store");
		}
		Object version = m.get("schemaVersion");
		if (!(version instanceof Long v) || v != SCHEMA_VERSION) {
			throw new IOException("Run store '" + file + "' has schema version " + version
					+ ", this UnitTH supports " + SCHEMA_VERSION);
		}
		for (Object id : (List<Object>) m.get("seen")) {
			store.seen.add((String) id);
		}
		for (Object run : (List<Object>) m.get("runs")) {
			store.runs.add((Map<String, Object>) run);
		}
		return store;
	}

	/** True if the file starts with the store header (cheap check, no parsing). */
	public static boolean isStoreFile(Path f) {
		byte[] head = new byte[HEADER.length()];
		try (InputStream in = Files.newInputStream(f)) {
			return in.readNBytes(head, 0, head.length) == head.length
					&& HEADER.equals(new String(head, StandardCharsets.UTF_8));
		} catch (IOException e) {
			return false;
		}
	}

	/** The run store files directly in <code>dir</code>, sorted by file name. */
	public static List<Path> storeFiles(Path dir) throws IOException {
		try (Stream<Path> s = Files.list(dir)) {
			return s.filter(p -> p.getFileName().toString().endsWith(".json") && Files.isRegularFile(p) && isStoreFile(p))
					.sorted().toList();
		}
	}

	/**
	 * Loads every run store directly in <code>dir</code> (other files are
	 * ignored), sorted by file name.
	 */
	public static List<JsonRunStore> loadAll(Path dir) throws IOException {
		try {
			return storeFiles(dir).stream().map(p -> {
				try {
					return load(p);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}).toList();
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	public Path getFile() {
		return file;
	}

	@Override
	public String describe() {
		return file.toString();
	}

	/** Writes the store atomically (temporary file, then rename). */
	@Override
	public void save() throws IOException {
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("format", FORMAT);
		doc.put("schemaVersion", SCHEMA_VERSION);
		doc.put("seen", new ArrayList<>(seen));
		doc.put("runs", runs);
		Path dir = file.toAbsolutePath().getParent();
		Files.createDirectories(dir);
		// A unique sibling created like any other file (umask), not via createTempFile,
		// which is owner-only; the store is shared with other users (CI runners).
		Path tmp = dir.resolve(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
		try {
			Files.writeString(tmp, Json.write(doc), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
					StandardOpenOption.WRITE);
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
	}
}

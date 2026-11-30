/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Moves JSON run stores into the SQLite store: each file becomes one project
 * (by default the file name without <code>.json</code>). The written
 * database is compared with the JSON store before it replaces the old one,
 * and the JSON file is only deleted after that.
 */
public final class JsonMigration {

	/** Outcome of migrating one JSON store. */
	public enum Status {
		/** Dry run: would be migrated. */
		PLANNED,
		/** Copied, verified and the JSON file deleted. */
		MIGRATED,
		/** The project already exists and --merge was not given; nothing changed. */
		EXISTS,
		/** Could not be read, written or verified; the JSON file is kept. */
		FAILED;

		public boolean ok() {
			return this == PLANNED || this == MIGRATED;
		}
	}

	/** Result line of one JSON store. */
	public record Result(Path file, String project, int runs, int seen, boolean projectExists, Status status,
			String detail) {
		@Override
		public String toString() {
			return "Migrate '" + file + "' -> project '" + project + "': runs=" + runs + " seen=" + seen
					+ " existing=" + projectExists + " status=" + status.name().toLowerCase(java.util.Locale.ROOT)
					+ (detail == null ? "" : " (" + detail + ")");
		}
	}

	private JsonMigration() {
	}

	/** The JSON run stores to migrate: the file itself, or the store files in a directory. */
	public static List<Path> sources(Path fileOrDir) throws IOException {
		if (Files.isDirectory(fileOrDir)) {
			return JsonRunStore.storeFiles(fileOrDir);
		}
		if (!Files.isRegularFile(fileOrDir) || !JsonRunStore.isStoreFile(fileOrDir)) {
			throw new IOException("'" + fileOrDir + "' is not a JSON run store");
		}
		return List.of(fileOrDir);
	}

	/** Project id of a JSON store file: its name without <code>.json</code>. */
	public static String projectOf(Path json) {
		String name = json.getFileName().toString();
		return name.endsWith(".json") ? name.substring(0, name.length() - ".json".length()) : name;
	}

	/**
	 * Migrates one JSON store into <code>db</code>, holding the locks of both
	 * files.
	 *
	 * @param project
	 *            Target project, or null for {@link #projectOf(Path)}.
	 * @param apply
	 *            false for a dry run that changes nothing.
	 * @param merge
	 *            Adds to an existing project instead of refusing it.
	 */
	public static Result migrate(Path json, Path db, String project, boolean apply, boolean merge, Duration timeout) {
		String id = project != null ? project : projectOf(json);
		try {
			SqliteRunStore.checkProject(id);
			return StoreLock.locked(json, timeout,
					() -> StoreLock.locked(db, timeout, () -> migrateLocked(json, db, id, apply, merge)));
		} catch (IOException | IllegalArgumentException e) {
			return new Result(json, id, 0, 0, false, Status.FAILED, e.getMessage());
		}
	}

	private static Result migrateLocked(Path json, Path db, String project, boolean apply, boolean merge)
			throws IOException {
		JsonRunStore source = JsonRunStore.load(json);
		SqliteRunStore target = SqliteRunStore.load(db, project);
		boolean existed = target.exists();
		int runs = source.size();
		int seen = source.seenIds().size();
		if (existed && !merge) {
			return new Result(json, project, runs, seen, true, Status.EXISTS, "use --merge to add to it");
		}
		if (!apply) {
			return new Result(json, project, runs, seen, existed, Status.PLANNED, null);
		}
		target.addAll(source);
		target.save(written -> verify(source, written));
		Files.delete(json);
		return new Result(json, project, runs, seen, existed, Status.MIGRATED, null);
	}

	/* Every seen id and every run of the JSON store must be in the written project, unchanged. */
	static void verify(RunStore source, RunStore written) throws IOException {
		if (!written.seenIds().containsAll(source.seenIds())) {
			throw new IOException("verification failed: seen ids are missing in the database");
		}
		Map<String, String> expected = source.canonicalRuns();
		Map<String, String> actual = written.canonicalRuns();
		for (Map.Entry<String, String> e : expected.entrySet()) {
			if (!e.getValue().equals(actual.get(e.getKey()))) {
				throw new IOException("verification failed: run " + e.getKey() + " differs in the database");
			}
		}
	}
}

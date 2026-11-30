/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.sqlite.SQLiteConfig;

/**
 * Run store of one project in a SQLite database shared by all projects;
 * every row carries the <code>project_id</code>, and <code>seen</code> ids
 * and retention are per project.
 * <p>
 * Writes are copy-on-write: the database is copied to a sibling file, changed
 * in one transaction, optionally verified, and renamed over the original. So
 * readers never see a partial write and nothing relies on OS file locks,
 * which other containers on a bind mount may not see. Writers must hold the
 * {@link StoreLock} of the database file.
 */
public final class SqliteRunStore extends RunStore {

	static final int SCHEMA_VERSION = 1;
	private static final Pattern PROJECT_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");
	private static final String WHERE_PROJECT = " WHERE project_id = ?";
	private static final String[] SCHEMA = {
			"CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
			"CREATE TABLE IF NOT EXISTS project (project_id TEXT PRIMARY KEY, created TEXT NOT NULL)",
			"CREATE TABLE IF NOT EXISTS seen (project_id TEXT NOT NULL REFERENCES project ON DELETE CASCADE,"
					+ " run_id TEXT NOT NULL, PRIMARY KEY (project_id, run_id))",
			"CREATE TABLE IF NOT EXISTS run (project_id TEXT NOT NULL REFERENCES project ON DELETE CASCADE,"
					+ " run_id TEXT NOT NULL, seq INTEGER NOT NULL, source_path TEXT, date TEXT,"
					+ " PRIMARY KEY (project_id, run_id))",
			"CREATE INDEX IF NOT EXISTS run_by_date ON run (project_id, date, run_id)",
			"CREATE TABLE IF NOT EXISTS module (project_id TEXT NOT NULL, run_id TEXT NOT NULL, ord INTEGER NOT NULL,"
					+ " name TEXT, date TEXT, time REAL, tests INTEGER, failures INTEGER, errors INTEGER,"
					+ " ignored INTEGER, class_ignored INTEGER NOT NULL, PRIMARY KEY (project_id, run_id, ord),"
					+ " FOREIGN KEY (project_id, run_id) REFERENCES run (project_id, run_id) ON DELETE CASCADE)",
			"CREATE TABLE IF NOT EXISTS test_case (project_id TEXT NOT NULL, run_id TEXT NOT NULL, module_ord INTEGER NOT NULL,"
					+ " ord INTEGER NOT NULL, name TEXT, class_name TEXT, module_name TEXT, verdict TEXT NOT NULL,"
					+ " time REAL, PRIMARY KEY (project_id, run_id, module_ord, ord),"
					+ " FOREIGN KEY (project_id, run_id, module_ord) REFERENCES module (project_id, run_id, ord)"
					+ " ON DELETE CASCADE)",
			"INSERT INTO meta (key, value) VALUES ('format', '" + FORMAT + "')",
			"PRAGMA user_version = " + SCHEMA_VERSION };

	/** Check run on the written copy before it replaces the database. */
	@FunctionalInterface
	public interface Check {
		void verify(SqliteRunStore written) throws IOException;
	}

	private final Path db;
	private final String project;
	private boolean projectExists;
	/* Content of the database file as loaded or last saved, to write only the changes. */
	private final Set<String> storedRuns = new HashSet<>();
	private final Set<String> storedSeen = new HashSet<>();

	private SqliteRunStore(Path db, String project) {
		this.db = db;
		this.project = project;
	}

	/** Validates a project id: letters, digits, '.', '_' and '-'. */
	public static String checkProject(String project) {
		if (project == null || !PROJECT_ID.matcher(project).matches()) {
			throw new IllegalArgumentException("Invalid project id '" + project
					+ "': use letters, digits, '.', '_' and '-' (e.g. <owner>_<repo>)");
		}
		return project;
	}

	/** Loads the runs of <code>project</code>; empty if the database or the project does not exist yet. */
	public static SqliteRunStore load(Path db, String project) throws IOException {
		SqliteRunStore store = new SqliteRunStore(db, checkProject(project));
		if (!Files.exists(db)) {
			return store;
		}
		try (Connection c = open(db, true)) {
			checkSchema(c, db);
			store.read(c);
		} catch (SQLException e) {
			throw failure(db, e);
		}
		return store;
	}

	/** The projects in the database, sorted; empty if it does not exist. */
	public static List<String> projects(Path db) throws IOException {
		List<String> ids = new ArrayList<>();
		if (!Files.exists(db)) {
			return ids;
		}
		try (Connection c = open(db, true)) {
			checkSchema(c, db);
			try (Statement s = c.createStatement();
					ResultSet rs = s.executeQuery("SELECT project_id FROM project ORDER BY project_id")) {
				while (rs.next()) {
					ids.add(rs.getString(1));
				}
			}
		} catch (SQLException e) {
			throw failure(db, e);
		}
		return ids;
	}

	/** Loads the given projects, or all projects if <code>projects</code> is empty. */
	public static List<SqliteRunStore> loadAll(Path db, Collection<String> projects) throws IOException {
		List<SqliteRunStore> stores = new ArrayList<>();
		for (String p : projects.isEmpty() ? projects(db) : projects) {
			stores.add(load(db, p));
		}
		return stores;
	}

	public Path getFile() {
		return db;
	}

	public String getProject() {
		return project;
	}

	/** True if the project was in the database when loaded (or has been saved). */
	public boolean exists() {
		return projectExists;
	}

	@Override
	public String describe() {
		return db + "#" + project;
	}

	@Override
	public void save() throws IOException {
		save(null);
	}

	/**
	 * Writes the changes since load to a copy of the database, runs
	 * <code>check</code> (if any) on the copy and then replaces the database
	 * atomically; on any error the database is left unchanged.
	 */
	public void save(Check check) throws IOException {
		Path abs = db.toAbsolutePath();
		Path dir = abs.getParent();
		Files.createDirectories(dir);
		// Created like any other file (umask), not owner-only: the database is shared with CI runners.
		Path tmp = dir.resolve(abs.getFileName() + "." + UUID.randomUUID() + ".tmp");
		try {
			if (Files.exists(abs)) {
				Files.copy(abs, tmp);
			}
			try (Connection c = open(tmp, false)) {
				createSchemaIfNew(c, abs);
				checkSchema(c, abs);
				c.setAutoCommit(false);
				write(c);
				c.commit();
			}
			if (check != null) {
				check.verify(load(tmp, project));
			}
			replace(tmp, abs);
		} catch (SQLException e) {
			throw failure(abs, e);
		} finally {
			Files.deleteIfExists(tmp);
			Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + "-journal"));
		}
		projectExists = true;
		storedRuns.clear();
		runs.forEach(r -> storedRuns.add((String) r.get("id")));
		storedSeen.clear();
		storedSeen.addAll(seen);
	}

	private static void replace(Path tmp, Path target) throws IOException {
		try {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static Connection open(Path file, boolean readOnly) throws SQLException {
		SQLiteConfig cfg = new SQLiteConfig();
		cfg.setReadOnly(readOnly);
		cfg.enforceForeignKeys(true);
		if (!readOnly) {
			// No WAL: it needs shared memory, which is not safe on bind mounts / network file systems.
			cfg.setJournalMode(SQLiteConfig.JournalMode.DELETE);
		}
		return DriverManager.getConnection("jdbc:sqlite:" + file, cfg.toProperties());
	}

	private static int userVersion(Connection c) throws SQLException {
		try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("PRAGMA user_version")) {
			return rs.next() ? rs.getInt(1) : 0;
		}
	}

	private static boolean hasTables(Connection c) throws SQLException {
		try (Statement s = c.createStatement();
				ResultSet rs = s.executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table'")) {
			return rs.next() && rs.getInt(1) > 0;
		}
	}

	private static void createSchemaIfNew(Connection c, Path file) throws SQLException, IOException {
		if (userVersion(c) != 0) {
			return;
		}
		if (hasTables(c)) {
			throw new IOException("'" + file + "' is not a UnitTH run store");
		}
		try (Statement s = c.createStatement()) {
			for (String sql : SCHEMA) {
				s.addBatch(sql);
			}
			s.executeBatch();
		}
	}

	private static void checkSchema(Connection c, Path file) throws SQLException, IOException {
		int version = userVersion(c);
		if (version == 0) {
			throw new IOException("'" + file + "' is not a UnitTH run store");
		}
		if (version != SCHEMA_VERSION) {
			throw new IOException("Run store '" + file + "' has schema version " + version
					+ ", this UnitTH supports " + SCHEMA_VERSION);
		}
		try (Statement s = c.createStatement();
				ResultSet rs = s.executeQuery("SELECT value FROM meta WHERE key = 'format'")) {
			if (!rs.next() || !FORMAT.equals(rs.getString(1))) {
				throw new IOException("'" + file + "' is not a UnitTH run store");
			}
		}
	}

	private static IOException failure(Path file, SQLException e) {
		return new IOException("Run store '" + file + "' could not be used: " + e.getMessage(), e);
	}

	private PreparedStatement query(Connection c, String sql) throws SQLException {
		PreparedStatement ps = c.prepareStatement(sql);
		ps.setString(1, project);
		return ps;
	}

	private void read(Connection c) throws SQLException {
		try (PreparedStatement ps = query(c, "SELECT 1 FROM project" + WHERE_PROJECT); ResultSet rs = ps.executeQuery()) {
			projectExists = rs.next();
		}
		try (PreparedStatement ps = query(c, "SELECT run_id FROM seen" + WHERE_PROJECT + " ORDER BY rowid");
				ResultSet rs = ps.executeQuery()) {
			while (rs.next()) {
				seen.add(rs.getString(1));
			}
		}
		Map<String, List<Object>> modules = new HashMap<>();
		Map<String, List<Object>> cases = new HashMap<>();
		try (PreparedStatement ps = query(c, "SELECT run_id, module_ord, name, class_name, module_name, verdict, time"
				+ " FROM test_case" + WHERE_PROJECT + " ORDER BY run_id, module_ord, ord"); ResultSet rs = ps.executeQuery()) {
			while (rs.next()) {
				cases.computeIfAbsent(rs.getString(1) + "#" + rs.getInt(2), k -> new ArrayList<>())
						.add(testCase(rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), real(rs, 7)));
			}
		}
		try (PreparedStatement ps = query(c, "SELECT run_id, ord, name, date, time, tests, failures, errors, ignored,"
				+ " class_ignored FROM module" + WHERE_PROJECT + " ORDER BY run_id, ord"); ResultSet rs = ps.executeQuery()) {
			while (rs.next()) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("name", rs.getString(3));
				m.put("date", rs.getString(4));
				m.put("time", real(rs, 5));
				m.put("tests", rs.getLong(6));
				m.put("failures", rs.getLong(7));
				m.put("errors", rs.getLong(8));
				m.put("ignored", rs.getLong(9));
				m.put("classIgnored", rs.getInt(10) != 0);
				m.put("cases", cases.getOrDefault(rs.getString(1) + "#" + rs.getInt(2), new ArrayList<>()));
				modules.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(m);
			}
		}
		try (PreparedStatement ps = query(c, "SELECT run_id, source_path, date FROM run" + WHERE_PROJECT + " ORDER BY seq");
				ResultSet rs = ps.executeQuery()) {
			while (rs.next()) {
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("id", rs.getString(1));
				r.put("sourcePath", rs.getString(2));
				r.put("date", rs.getString(3));
				r.put("modules", modules.getOrDefault(rs.getString(1), new ArrayList<>()));
				runs.add(r);
				storedRuns.add(rs.getString(1));
			}
		}
		storedSeen.addAll(seen);
	}

	private static Double real(ResultSet rs, int col) throws SQLException {
		double v = rs.getDouble(col);
		return rs.wasNull() ? null : v;
	}

	private void write(Connection c) throws SQLException {
		try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO project (project_id, created) VALUES (?, ?)")) {
			ps.setString(1, project);
			ps.setString(2, Instant.now().toString());
			ps.executeUpdate();
		}
		try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO seen (project_id, run_id) VALUES (?, ?)")) {
			ps.setString(1, project);
			for (String id : seen) {
				if (!storedSeen.contains(id)) {
					ps.setString(2, id);
					ps.addBatch();
				}
			}
			ps.executeBatch();
		}
		Set<String> current = new HashSet<>();
		runs.forEach(r -> current.add((String) r.get("id")));
		try (PreparedStatement ps = c.prepareStatement("DELETE FROM run WHERE project_id = ? AND run_id = ?")) {
			ps.setString(1, project);
			for (String id : storedRuns) {
				if (!current.contains(id)) {
					ps.setString(2, id);
					ps.addBatch();
				}
			}
			ps.executeBatch();
		}
		long seq = nextSeq(c);
		for (Map<String, Object> r : runs) {
			if (!storedRuns.contains(r.get("id"))) {
				insertRun(c, r, seq++);
			}
		}
	}

	private long nextSeq(Connection c) throws SQLException {
		try (PreparedStatement ps = query(c, "SELECT coalesce(max(seq), 0) + 1 FROM run" + WHERE_PROJECT);
				ResultSet rs = ps.executeQuery()) {
			return rs.next() ? rs.getLong(1) : 1;
		}
	}

	@SuppressWarnings("unchecked")
	private void insertRun(Connection c, Map<String, Object> r, long seq) throws SQLException {
		String id = (String) r.get("id");
		try (PreparedStatement run = c.prepareStatement(
				"INSERT INTO run (project_id, run_id, seq, source_path, date) VALUES (?, ?, ?, ?, ?)");
				PreparedStatement mod = c.prepareStatement("INSERT INTO module (project_id, run_id, ord, name, date,"
						+ " time, tests, failures, errors, ignored, class_ignored) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
				PreparedStatement tc = c.prepareStatement("INSERT INTO test_case (project_id, run_id, module_ord, ord,"
						+ " name, class_name, module_name, verdict, time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
			run.setString(1, project);
			run.setString(2, id);
			run.setLong(3, seq);
			run.setString(4, (String) r.get("sourcePath"));
			run.setString(5, (String) r.get("date"));
			run.executeUpdate();
			mod.setString(1, project);
			mod.setString(2, id);
			tc.setString(1, project);
			tc.setString(2, id);
			int mOrd = 0;
			for (Object o : (List<Object>) r.get("modules")) {
				Map<String, Object> m = (Map<String, Object>) o;
				mod.setInt(3, mOrd);
				mod.setString(4, (String) m.get("name"));
				mod.setString(5, (String) m.get("date"));
				setNumber(mod, 6, m.get("time"));
				setNumber(mod, 7, m.get("tests"));
				setNumber(mod, 8, m.get("failures"));
				setNumber(mod, 9, m.get("errors"));
				setNumber(mod, 10, m.get("ignored"));
				mod.setInt(11, Boolean.TRUE.equals(m.get("classIgnored")) ? 1 : 0);
				mod.addBatch();
				addCases(tc, mOrd++, (List<Object>) m.get("cases"));
			}
			// Modules first: the test cases reference them.
			mod.executeBatch();
			tc.executeBatch();
		}
	}

	/* Adds the cases of one module to the batch; project and run id are already set. */
	@SuppressWarnings("unchecked")
	private static void addCases(PreparedStatement tc, int moduleOrd, List<Object> cases) throws SQLException {
		tc.setInt(3, moduleOrd);
		int cOrd = 0;
		for (Object co : cases) {
			Map<String, Object> tcase = (Map<String, Object>) co;
			tc.setInt(4, cOrd++);
			tc.setString(5, (String) tcase.get("name"));
			tc.setString(6, (String) tcase.get("class"));
			tc.setString(7, (String) tcase.get("module"));
			tc.setString(8, (String) tcase.get("verdict"));
			setNumber(tc, 9, tcase.get("time"));
			tc.addBatch();
		}
	}

	private static void setNumber(PreparedStatement ps, int col, Object v) throws SQLException {
		if (v instanceof Number n) {
			if (v instanceof Double || v instanceof Float) {
				ps.setDouble(col, n.doubleValue());
			} else {
				ps.setLong(col, n.longValue());
			}
		} else {
			ps.setObject(col, null);
		}
	}
}

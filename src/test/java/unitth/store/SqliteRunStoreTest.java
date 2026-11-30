/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import unitth.core.ReportParser;
import unitth.core.UnitTHConfig;
import unitth.junit.TestCase;
import unitth.junit.TestCaseVerdict;
import unitth.junit.TestModule;
import unitth.junit.TestPackage;
import unitth.junit.TestRun;

class SqliteRunStoreTest {

	private static final UnitTHConfig CONFIG = UnitTHConfig.defaults();

	private static TestRun run(String date, String... caseNames) {
		TestModule tm = new TestModule();
		tm.setName("org_repo.Suite");
		tm.setDate(date);
		tm.setExecutionTime("1.5");
		tm.setNoTestCases(String.valueOf(caseNames.length));
		tm.setNoFailures("1");
		tm.setNoErrors("0");
		tm.setNoIgnored("0");
		for (String n : caseNames) {
			TestCase tc = new TestCase();
			tc.setName(n);
			tc.setClassName("org_repo.Suite");
			tc.setModuleName("org_repo.Suite");
			tc.setVerdict(n.startsWith("f") ? TestCaseVerdict.e_FAIL : TestCaseVerdict.e_PASS);
			tc.setExecutionTime("0.25");
			tm.addTestCase(tc);
		}
		TestRun run = new TestRun(CONFIG);
		HashMap<String, TestPackage> packages = new HashMap<>();
		ReportParser.addToPackage(packages, tm);
		run.addTestPackages(packages);
		return run;
	}

	@Test
	void missingDatabaseIsEmptyStore(@TempDir Path tmp) throws IOException {
		SqliteRunStore store = SqliteRunStore.load(tmp.resolve("none.db"), "p");
		assertThat(store.size()).isZero();
		assertThat(store.exists()).isFalse();
		assertThat(SqliteRunStore.projects(tmp.resolve("none.db"))).isEmpty();
		assertThat(tmp.resolve("none.db")).doesNotExist();
	}

	@Test
	void roundTripsRunsLikeTheJsonStore(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("sub/store.db");
		SqliteRunStore store = SqliteRunStore.load(db, "org_repo");
		store.add("id1", "runs/r1", run("2026-01-02 03:04:05", "ok", "fail"));
		store.save();

		SqliteRunStore loaded = SqliteRunStore.load(db, "org_repo");
		assertThat(loaded.exists()).isTrue();
		assertThat(loaded.isKnown("id1")).isTrue();
		TestRun r = loaded.toRuns(CONFIG).get(0);
		r.calcStats();
		assertThat(r.getRunPath()).endsWith("runs/r1");
		assertThat(r.getExecutionDate()).isEqualTo("2026-01-02&nbsp;03:04:05");
		assertThat(r.getNoTestCases()).isEqualTo(2);
		assertThat(r.getNoFailures()).isEqualTo(1);
		TestModule tm = r.getTestModule("org_repo", "org_repo.Suite");
		assertThat(tm.getTestCaseByName("fail").getVerdict()).isEqualTo(TestCaseVerdict.e_FAIL);
		assertThat(tm.getTestCaseByName("ok").getExecutionTimeDouble()).isEqualTo(0.25);
		assertThat(tm.getExecutionTimeDouble()).isEqualTo(1.5);

		JsonRunStore json = JsonRunStore.load(tmp.resolve("same.json"));
		json.add("id1", "runs/r1", run("2026-01-02 03:04:05", "ok", "fail"));
		assertThat(loaded.canonicalRuns()).isEqualTo(json.canonicalRuns());
	}

	@Test
	void restoresClassIgnoredModulesAndCaseOrder(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		TestRun run = run("2026-01-02 03:04:05", "c", "a", "b");
		run.getTestModules().values().forEach(TestModule::setAsIgnored);
		SqliteRunStore store = SqliteRunStore.load(db, "p");
		store.add("id", "r", run);
		store.save();
		TestModule tm = SqliteRunStore.load(db, "p").toRuns(CONFIG).get(0).getTestModule("org_repo", "org_repo.Suite");
		assertThat(tm.getIsIgnored()).isTrue();
		assertThat(SqliteRunStore.load(db, "p").canonicalRuns()).isEqualTo(store.canonicalRuns());
	}

	@Test
	void projectsAreIsolated(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		for (String p : List.of("b_repo", "a_repo")) {
			SqliteRunStore s = SqliteRunStore.load(db, p);
			// Same content hash in both projects: two independent runs.
			s.add("sha256:same", "r-" + p, run("2026-01-01 00:00:00", "ok"));
			s.save();
		}
		assertThat(SqliteRunStore.projects(db)).containsExactly("a_repo", "b_repo");
		SqliteRunStore a = SqliteRunStore.load(db, "a_repo");
		a.add("sha256:new", "r2", run("2026-01-02 00:00:00", "ok"));
		assertThat(a.trim(1)).isEqualTo(1);
		a.save();

		assertThat(SqliteRunStore.load(db, "a_repo").toRuns(CONFIG)).extracting(TestRun::getRunPath).singleElement()
				.asString().endsWith("r2");
		SqliteRunStore b = SqliteRunStore.load(db, "b_repo");
		assertThat(b.toRuns(CONFIG)).extracting(TestRun::getRunPath).singleElement().asString().endsWith("r-b_repo");
		assertThat(b.isKnown("sha256:new")).isFalse();
		assertThat(SqliteRunStore.loadAll(db, List.of())).extracting(SqliteRunStore::getProject)
				.containsExactly("a_repo", "b_repo");
		assertThat(SqliteRunStore.loadAll(db, List.of("b_repo"))).extracting(SqliteRunStore::getProject)
				.containsExactly("b_repo");
	}

	@Test
	void trimKeepsNewestAndRemembersDroppedIds(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		SqliteRunStore store = SqliteRunStore.load(db, "p");
		for (int i = 1; i <= 101; i++) {
			store.add("id" + i, "r" + i, run(String.format("2026-01-01 00:%02d:%02d", i / 60, i % 60), "ok"));
		}
		store.save();
		SqliteRunStore again = SqliteRunStore.load(db, "p");
		assertThat(again.trim(100)).isEqualTo(1);
		again.save();

		SqliteRunStore loaded = SqliteRunStore.load(db, "p");
		assertThat(loaded.size()).isEqualTo(100);
		assertThat(loaded.isKnown("id1")).as("dropped run stays known").isTrue();
		assertThat(loaded.toRuns(CONFIG)).extracting(TestRun::getRunPath).noneMatch(p -> p.endsWith("/r1"));
		assertThat(count(db, "SELECT count(*) FROM test_case")).as("cases of dropped runs are deleted").isEqualTo(100);
	}

	@Test
	void saveLeavesNoTemporaryFilesAndIsReadableByOthers(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		SqliteRunStore store = SqliteRunStore.load(db, "p");
		store.add("id", "r", run("2026-01-02 03:04:05", "ok"));
		store.save();
		store.save();
		try (Stream<Path> s = Files.list(tmp)) {
			assertThat(s.map(p -> p.getFileName().toString())).containsExactly("store.db");
		}
		org.junit.jupiter.api.Assumptions.assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"));
		assertThat(Files.getPosixFilePermissions(db)).contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ);
	}

	@Test
	void failedCheckLeavesDatabaseUnchanged(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		SqliteRunStore store = SqliteRunStore.load(db, "p");
		store.add("id1", "r1", run("2026-01-01 00:00:00", "ok"));
		store.save();
		byte[] before = Files.readAllBytes(db);
		SqliteRunStore next = SqliteRunStore.load(db, "p");
		next.add("id2", "r2", run("2026-01-02 00:00:00", "ok"));
		assertThatThrownBy(() -> next.save(written -> {
			throw new IOException("nope");
		})).hasMessage("nope");
		assertThat(Files.readAllBytes(db)).isEqualTo(before);
		try (Stream<Path> s = Files.list(tmp)) {
			assertThat(s.map(p -> p.getFileName().toString())).containsExactly("store.db");
		}
	}

	@Test
	void rejectsForeignNewerAndInvalidInput(@TempDir Path tmp) throws Exception {
		Path text = Files.writeString(tmp.resolve("text.db"), "not a database");
		assertThatThrownBy(() -> SqliteRunStore.load(text, "p")).isInstanceOf(IOException.class);

		Path foreign = tmp.resolve("foreign.db");
		sql(foreign, "CREATE TABLE x (a INTEGER)");
		assertThatThrownBy(() -> SqliteRunStore.load(foreign, "p")).hasMessageContaining("not a UnitTH run store");
		SqliteRunStore s = SqliteRunStore.load(tmp.resolve("other.db"), "p");
		Files.copy(foreign, tmp.resolve("other.db"));
		assertThatThrownBy(s::save).hasMessageContaining("not a UnitTH run store");

		Path newer = tmp.resolve("newer.db");
		SqliteRunStore.load(newer, "p").save();
		sql(newer, "PRAGMA user_version = 2");
		assertThatThrownBy(() -> SqliteRunStore.load(newer, "p")).hasMessageContaining("schema version 2");

		assertThatThrownBy(() -> SqliteRunStore.load(newer, "a b")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> SqliteRunStore.load(newer, "../x")).isInstanceOf(IllegalArgumentException.class);
		assertThat(SqliteRunStore.checkProject("zbrainiac-labs_UnitTH.v2")).isEqualTo("zbrainiac-labs_UnitTH.v2");
	}

	@Test
	void concurrentLockedUpdatesKeepAllRuns(@TempDir Path tmp) throws Exception {
		Path db = tmp.resolve("store.db");
		int n = 8;
		ExecutorService ex = Executors.newFixedThreadPool(n);
		try {
			List<Future<Object>> all = new ArrayList<>();
			for (int i = 0; i < n; i++) {
				String id = "sha256:" + i;
				String project = i % 2 == 0 ? "even" : "odd";
				String date = "2026-01-0" + (i + 1) + " 00:00:00";
				all.add(ex.submit(() -> StoreLock.locked(db, Duration.ofSeconds(30), () -> {
					SqliteRunStore s = SqliteRunStore.load(db, project);
					s.add(id, "r" + id, run(date, "t"));
					s.save();
					return null;
				})));
			}
			for (Future<Object> f : all) {
				f.get(30, TimeUnit.SECONDS);
			}
		} finally {
			ex.shutdownNow();
		}
		assertThat(SqliteRunStore.load(db, "even").size()).isEqualTo(n / 2);
		assertThat(SqliteRunStore.load(db, "odd").size()).isEqualTo(n / 2);
	}

	@Test
	void lockIsExclusiveAcrossProcesses(@TempDir Path tmp) throws Exception {
		Path db = tmp.resolve("store.db");
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
				LockHolder.class.getName(), db.toString()).redirectErrorStream(true).start();
		try (BufferedReader out = new BufferedReader(
				new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
			assertThat(out.readLine()).isEqualTo("locked");
			assertThatThrownBy(() -> StoreLock.locked(db, Duration.ofMillis(300), () -> "x"))
					.isInstanceOf(StoreLock.LockTimeoutException.class);
			child.getOutputStream().close();
			assertThat(StoreLock.locked(db, Duration.ofSeconds(10), () -> "x")).isEqualTo("x");
		} finally {
			assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
		}
	}

	private static void sql(Path db, String statement) throws Exception {
		try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement s = c.createStatement()) {
			s.execute(statement);
		}
	}

	private static long count(Path db, String query) throws IOException {
		try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement s = c.createStatement();
				java.sql.ResultSet rs = s.executeQuery(query)) {
			rs.next();
			return rs.getLong(1);
		} catch (java.sql.SQLException e) {
			throw new IOException(e);
		}
	}
}

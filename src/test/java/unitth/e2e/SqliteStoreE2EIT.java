/*
 * MIT License - see LICENSE.txt
 */
package unitth.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import unitth.core.UnitTH;
import unitth.core.UnitTHConfig;
import unitth.junit.TestRun;
import unitth.store.SqliteRunStore;

/**
 * End-to-end tests of the default SQLite run store: the same reports as
 * parsing the raw folders, projects isolated in one database, and the
 * migration of JSON stores into it.
 */
class SqliteStoreE2EIT {

	private static int run(Path out, String format, int maxRuns, String storeType, List<String> args) {
		return new UnitTH(ReportE2EIT.config(out, format, maxRuns).withStoreType(storeType))
				.run(args.toArray(new String[0]));
	}

	private static int sqlite(Path out, List<String> args) {
		return run(out, "json", 100, UnitTHConfig.STORE_SQLITE, args);
	}

	private static List<String> args(Path db, String project, boolean ctrf, List<String> folders) {
		List<String> a = new ArrayList<>(List.of("--store", db.toString()));
		if (project != null) {
			a.add("--project");
			a.add(project);
		}
		if (ctrf) {
			a.add("--ctrf");
		}
		a.addAll(folders);
		return a;
	}

	private static List<String> even(List<String> l, boolean even) {
		List<String> r = new ArrayList<>();
		for (int i = 0; i < l.size(); i++) {
			if ((i % 2 == 0) == even) {
				r.add(l.get(i));
			}
		}
		return r;
	}

	/* The sample folders with CTRF reports (the others hold JUnit XML). */
	private static List<String> ctrfFolders() throws IOException {
		List<String> r = new ArrayList<>();
		for (String f : StoreModeTest.sampleFolders()) {
			try (Stream<Path> s = Files.list(Path.of(f))) {
				if (s.anyMatch(p -> p.toString().endsWith(".json"))) {
					r.add(f);
				}
			}
		}
		assertThat(r).hasSize(3);
		return r;
	}

	@Test
	void sqliteIsTheDefaultStore() {
		assertThat(UnitTHConfig.defaults().storeType()).isEqualTo(UnitTHConfig.STORE_SQLITE);
		assertThat(UnitTHConfig.defaults().jsonStore()).isFalse();
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource({ "xml,xml,false", "json,json,false", "both,both,false", "ctrf,json,true" })
	void storeReportEqualsPlainReport(String scenario, String format, boolean ctrf, @TempDir Path tmp) throws IOException {
		List<String> folders = StoreModeTest.sampleFolders();
		Path plain = tmp.resolve("plain");
		assertThat(run(plain, format, 100, UnitTHConfig.STORE_SQLITE, ctrf ? prepend("--ctrf", folders) : folders))
				.isEqualTo(UnitTH.OK);
		assertThat(ReportE2EIT.metrics(plain)).as("plain report matches the golden file")
				.isEqualTo(ReportE2EIT.read(ReportE2EIT.GOLDEN.resolve(scenario + ".txt")));

		Path db = tmp.resolve("store.db");
		Path once = tmp.resolve("once");
		assertThat(run(once, format, 100, UnitTHConfig.STORE_SQLITE, args(db, "p", ctrf, folders))).isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plain, once);

		Path db2 = tmp.resolve("store2.db");
		Path incremental = tmp.resolve("incremental");
		for (String f : folders) {
			run(incremental, format, 100, UnitTHConfig.STORE_SQLITE, args(db2, "p", ctrf, List.of(f)));
		}
		assertThat(run(incremental, format, 100, UnitTHConfig.STORE_SQLITE, args(db2, "p", ctrf, List.of())))
				.isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plain, incremental);

		Path regenerated = tmp.resolve("regenerated");
		assertThat(run(regenerated, format, 100, UnitTHConfig.STORE_SQLITE, args(db, null, ctrf, List.of())))
				.isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plain, regenerated);
	}

	private static List<String> prepend(String first, List<String> rest) {
		List<String> a = new ArrayList<>(List.of(first));
		a.addAll(rest);
		return a;
	}

	@Test
	void projectsShareOneDatabaseAndReportAloneOrTogether(@TempDir Path tmp) throws IOException {
		List<String> folders = ctrfFolders();
		Path db = tmp.resolve("unitth.db");
		assertThat(sqlite(tmp.resolve("x"), args(db, "o_a", true, even(folders, true)))).isEqualTo(UnitTH.OK);
		assertThat(sqlite(tmp.resolve("x"), args(db, "o_b", true, even(folders, false)))).isEqualTo(UnitTH.OK);
		assertThat(SqliteRunStore.projects(db)).containsExactly("o_a", "o_b");

		Path plainAll = tmp.resolve("plainAll");
		sqlite(plainAll, prepend("--ctrf", folders));
		Path all = tmp.resolve("all");
		assertThat(sqlite(all, args(db, null, true, List.of()))).isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plainAll, all);

		Path plainA = tmp.resolve("plainA");
		sqlite(plainA, prepend("--ctrf", even(folders, true)));
		Path onlyA = tmp.resolve("onlyA");
		assertThat(sqlite(onlyA, args(db, "o_a", true, List.of()))).isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plainA, onlyA);

		Path both = tmp.resolve("both");
		assertThat(sqlite(both, args(db, "o_a,o_b", true, List.of()))).isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(plainAll, both);
	}

	@Test
	void secondIngestAddsNothing(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		List<String> a = args(db, "p", true, StoreModeTest.sampleFolders());
		sqlite(tmp.resolve("out"), a);
		SqliteRunStore first = SqliteRunStore.load(db, "p");
		sqlite(tmp.resolve("out"), a);
		SqliteRunStore second = SqliteRunStore.load(db, "p");
		assertThat(second.canonicalRuns()).isEqualTo(first.canonicalRuns());
		assertThat(second.seenIds()).isEqualTo(first.seenIds());
	}

	@Test
	void retentionIsPerProjectAndTrimmedRunsAreNotReadded(@TempDir Path tmp) throws IOException {
		List<String> folders = ctrfFolders();
		Path db = tmp.resolve("store.db");
		for (String f : folders) {
			run(tmp.resolve("out"), "json", 2, UnitTHConfig.STORE_SQLITE, args(db, "small", true, List.of(f)));
		}
		run(tmp.resolve("out"), "json", 100, UnitTHConfig.STORE_SQLITE, args(db, "big", true, folders));
		assertThat(SqliteRunStore.load(db, "small").size()).isEqualTo(2);
		assertThat(SqliteRunStore.load(db, "big").size()).isEqualTo(folders.size());

		run(tmp.resolve("out"), "json", 2, UnitTHConfig.STORE_SQLITE, args(db, "small", true, List.of(folders.get(0))));
		SqliteRunStore small = SqliteRunStore.load(db, "small");
		assertThat(small.size()).isEqualTo(2);
		String oldest = Path.of(folders.get(0)).getFileName().toString();
		assertThat(small.toRuns(UnitTHConfig.defaults())).extracting(TestRun::getRunPath).noneMatch(p -> p.contains(oldest));
		assertThat(SqliteRunStore.load(db, "big").size()).isEqualTo(folders.size());
	}

	@Test
	void ingestOnlyWritesDatabaseButNoReport(@TempDir Path tmp) throws IOException {
		Path db = tmp.resolve("store.db");
		Path out = tmp.resolve("out");
		assertThat(sqlite(out, prepend("--ingest-only", args(db, "p", true, StoreModeTest.sampleFolders()))))
				.isEqualTo(UnitTH.OK);
		assertThat(SqliteRunStore.load(db, "p").size()).isPositive();
		assertThat(out.resolve("index.html")).doesNotExist();
	}

	@Test
	void invalidStoreOptionsFail(@TempDir Path tmp) throws IOException {
		List<String> folders = StoreModeTest.sampleFolders();
		Path out = tmp.resolve("out");
		Path db = tmp.resolve("store.db");
		assertThat(sqlite(out, args(db, null, true, folders))).as("ingest needs a project").isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, args(db, "a,b", true, folders))).as("ingest needs one project").isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, args(db, "../evil", true, folders))).as("invalid project").isEqualTo(UnitTH.FAILED);
		assertThat(db).doesNotExist();
		assertThat(sqlite(out, args(tmp.resolve("old.json"), "p", true, folders))).as("json path").isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, List.of("--store-dir", tmp.toString(), "--ctrf"))).as("store-dir").isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, List.of("--store-type", "csv", "--store", db.toString()))).isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, List.of("--apply", "--store", db.toString()))).isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, List.of("--project"))).isEqualTo(UnitTH.FAILED);
		assertThat(sqlite(out, args(db, null, true, List.of()))).as("empty store").isEqualTo(UnitTH.FAILED);
		Path text = Files.writeString(tmp.resolve("text.db"), "x");
		assertThat(sqlite(out, args(text, "p", true, folders))).as("unusable database").isEqualTo(UnitTH.FAILED);
	}

	@Test
	void storeTypeComesFromProperties() {
		java.util.Properties p = new java.util.Properties();
		p.setProperty(UnitTHConfig.PROP_STORE_TYPE, " JSON ");
		p.setProperty(UnitTHConfig.PROP_STORE_PROJECT, "o_r");
		UnitTHConfig c = UnitTHConfig.load(null, null, p);
		assertThat(c.jsonStore()).isTrue();
		assertThat(c.project()).isEqualTo("o_r");
	}

	// --- migration -------------------------------------------------------

	/* Two JSON stores like DataOps (one per project) and the report over both. */
	private static Path jsonStores(Path tmp, Path report) throws IOException {
		List<String> folders = ctrfFolders();
		Path dir = Files.createDirectories(tmp.resolve("unitth-store"));
		List<String> a = new ArrayList<>(List.of("--store", dir.resolve("o_a.json").toString(), "--ctrf"));
		a.addAll(even(folders, true));
		run(tmp.resolve("x"), "json", 100, UnitTHConfig.STORE_JSON, a);
		List<String> b = new ArrayList<>(List.of("--store", dir.resolve("o_b.json").toString(), "--ctrf"));
		b.addAll(even(folders, false));
		run(tmp.resolve("x"), "json", 100, UnitTHConfig.STORE_JSON, b);
		assertThat(run(report, "json", 100, UnitTHConfig.STORE_JSON, List.of("--store-dir", dir.toString(), "--ctrf")))
				.isEqualTo(UnitTH.OK);
		return dir;
	}

	private static List<String> names(Path dir) throws IOException {
		try (Stream<Path> s = Files.list(dir)) {
			return s.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	@Test
	void migrationMovesJsonStoresIntoTheDatabase(@TempDir Path tmp) throws IOException {
		Path baseline = tmp.resolve("baseline");
		Path dir = jsonStores(tmp, baseline);
		Path db = dir.resolve("unitth.db");

		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", dir.toString())))
				.as("dry run").isEqualTo(UnitTH.OK);
		assertThat(names(dir)).containsExactly("o_a.json", "o_b.json");

		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", dir.toString(), "--apply")))
				.isEqualTo(UnitTH.OK);
		assertThat(names(dir)).as("JSON files deleted, no leftovers").containsExactly("unitth.db");
		assertThat(SqliteRunStore.projects(db)).containsExactly("o_a", "o_b");

		Path migrated = tmp.resolve("migrated");
		assertThat(sqlite(migrated, args(db, null, true, List.of()))).isEqualTo(UnitTH.OK);
		StoreModeTest.assertSameReport(baseline, migrated);

		// Runs ingested before the migration stay known afterwards.
		List<String> folders = ctrfFolders();
		int before = SqliteRunStore.load(db, "o_b").size();
		sqlite(tmp.resolve("x"), args(db, "o_b", true, even(folders, false)));
		assertThat(SqliteRunStore.load(db, "o_b").size()).isEqualTo(before);
	}

	@Test
	void migrationRefusesExistingProjectUnlessMerged(@TempDir Path tmp) throws IOException {
		Path dir = jsonStores(tmp, tmp.resolve("baseline"));
		Path db = tmp.resolve("unitth.db");
		List<String> folders = ctrfFolders();
		// A JUnit XML run that is in neither JSON store.
		run(tmp.resolve("x"), "xml", 100, UnitTHConfig.STORE_SQLITE,
				args(db, "o_a", false, List.of(StoreModeTest.sampleFolders().get(0))));
		int existing = SqliteRunStore.load(db, "o_a").size();
		assertThat(existing).isEqualTo(1);
		String a = dir.resolve("o_a.json").toString();

		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", a, "--apply")))
				.isEqualTo(UnitTH.FAILED);
		assertThat(dir.resolve("o_a.json")).exists();
		assertThat(SqliteRunStore.load(db, "o_a").size()).isEqualTo(existing);

		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", a, "--apply", "--merge")))
				.isEqualTo(UnitTH.OK);
		assertThat(dir.resolve("o_a.json")).doesNotExist();
		assertThat(SqliteRunStore.load(db, "o_a").size()).isEqualTo(existing + 2);

		// --project names the target of a single file, e.g. to merge two spellings of one repo.
		String b = dir.resolve("o_b.json").toString();
		assertThat(sqlite(tmp.resolve("x"),
				List.of("--store", db.toString(), "--project", "o_a", "--migrate-json", b, "--apply", "--merge")))
				.isEqualTo(UnitTH.OK);
		assertThat(SqliteRunStore.projects(db)).containsExactly("o_a");
		assertThat(SqliteRunStore.load(db, "o_a").size()).isEqualTo(existing + folders.size());
	}

	@Test
	void brokenJsonStoreIsKeptAndFailsTheMigration(@TempDir Path tmp) throws IOException {
		Path dir = jsonStores(tmp, tmp.resolve("baseline"));
		Path broken = dir.resolve("o_c.json");
		Files.writeString(broken, "{\"format\":\"unitth-store\",\"schemaVersion\":1,\"seen\":[", StandardCharsets.UTF_8);
		Path db = tmp.resolve("unitth.db");

		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", dir.toString(), "--apply")))
				.isEqualTo(UnitTH.FAILED);
		assertThat(names(dir)).containsExactly("o_c.json");
		assertThat(SqliteRunStore.projects(db)).containsExactly("o_a", "o_b");
		assertThat(sqlite(tmp.resolve("x"), List.of("--store", db.toString(), "--migrate-json", tmp.resolve("none").toString())))
				.isEqualTo(UnitTH.FAILED);
	}

	// --- concurrency -----------------------------------------------------

	@Test
	void parallelProcessesIngestWithoutLosingRuns(@TempDir Path tmp) throws Exception {
		List<String> folders = StoreModeTest.sampleFolders();
		Path db = tmp.resolve("unitth.db");
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		List<Process> procs = new ArrayList<>();
		for (int i = 0; i < folders.size(); i++) {
			// Every run folder in its own JVM, two projects, all at once.
			List<String> cmd = new ArrayList<>(List.of(java, "-cp", System.getProperty("java.class.path"),
					"-Dunitth.report.dir=" + tmp.resolve("out" + i), "-Dunitth.report.format=both",
					"-Dunitth.xml.report.filter=TEST_", "-Dunitth.json.report.filter=TEST_",
					UnitTH.class.getName(), "--ingest-only"));
			cmd.addAll(args(db, i % 2 == 0 ? "even" : "odd", false, List.of(folders.get(i))));
			procs.add(new ProcessBuilder(cmd).redirectErrorStream(true)
					.redirectOutput(tmp.resolve("p" + i + ".log").toFile()).start());
		}
		for (Process p : procs) {
			assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
		}
		for (int i = 0; i < procs.size(); i++) {
			assertThat(Files.readString(tmp.resolve("p" + i + ".log"))).as("process " + i).contains("ingest=ok");
		}
		assertThat(SqliteRunStore.load(db, "even").size() + SqliteRunStore.load(db, "odd").size())
				.isEqualTo(folders.size());
	}
}

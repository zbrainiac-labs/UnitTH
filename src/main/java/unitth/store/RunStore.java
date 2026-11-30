/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import unitth.core.ReportParser;
import unitth.core.UnitTHConfig;
import unitth.junit.TestCase;
import unitth.junit.TestCaseVerdict;
import unitth.junit.TestModule;
import unitth.junit.TestPackage;
import unitth.junit.TestRun;

/**
 * Parsed runs, so reports can be regenerated and new runs ingested without
 * re-parsing (or keeping) the raw report files. Subclasses only load and
 * save; the run model is shared, so every backend rebuilds identical runs.
 * <p>
 * Each run stores the parsed module and test case state; packages and all
 * statistics are rebuilt from it exactly as after parsing. Run ids are content
 * hashes ({@link RunId}); every id ever stored is kept in <code>seen</code> so
 * trimmed runs are not ingested again.
 */
public abstract class RunStore {

	static final String FORMAT = "unitth-store";

	protected final Set<String> seen = new LinkedHashSet<>();
	protected final List<Map<String, Object>> runs = new ArrayList<>();

	/** Writes the store; callers hold the {@link StoreLock} of its file. */
	public abstract void save() throws IOException;

	/** Where the store lives, for messages. */
	public abstract String describe();

	/** True if the run was ever stored, even if it has been trimmed since. */
	public boolean isKnown(String id) {
		return seen.contains(id);
	}

	public int size() {
		return runs.size();
	}

	/** Every run id ever stored, in insertion order. */
	public Set<String> seenIds() {
		return Collections.unmodifiableSet(seen);
	}

	/**
	 * Adds a freshly parsed run (before <code>calcStats</code>).
	 *
	 * @param id
	 *            The content hash of the run's report files.
	 * @param sourcePath
	 *            The run folder as given on the command line.
	 */
	public void add(String id, String sourcePath, TestRun run) {
		List<Object> modules = new ArrayList<>();
		String date = "";
		for (TestPackage tp : run.getTestPackages().values()) {
			for (TestModule tm : tp.getTestModules().values()) {
				modules.add(module(tm));
				String d = tm.getExecutionDate();
				if (d != null && (date.isEmpty() || d.compareTo(date) < 0)) {
					date = d;
				}
			}
		}
		Map<String, Object> r = new LinkedHashMap<>();
		r.put("id", id);
		r.put("sourcePath", sourcePath);
		r.put("date", date);
		r.put("modules", modules);
		runs.add(r);
		seen.add(id);
	}

	/**
	 * Copies the runs and seen ids of <code>other</code> that this store does
	 * not have yet.
	 *
	 * @return The number of copied runs.
	 */
	public int addAll(RunStore other) {
		Set<String> have = new LinkedHashSet<>();
		runs.forEach(r -> have.add((String) r.get("id")));
		int added = 0;
		for (Map<String, Object> r : other.runs) {
			if (have.add((String) r.get("id"))) {
				runs.add(r);
				added++;
			}
		}
		seen.addAll(other.seen);
		return added;
	}

	/**
	 * Keeps the newest <code>keep</code> runs by run date; 0 or less keeps
	 * all.
	 *
	 * @return The number of dropped runs.
	 */
	public int trim(int keep) {
		if (keep <= 0 || runs.size() <= keep) {
			return 0;
		}
		runs.sort(Comparator.comparing((Map<String, Object> r) -> (String) r.get("date"))
				.thenComparing(r -> (String) r.get("id")));
		int dropped = runs.size() - keep;
		runs.subList(0, dropped).clear();
		return dropped;
	}

	/** Rebuilds all stored runs as freshly parsed <code>TestRun</code> objects. */
	@SuppressWarnings("unchecked")
	public List<TestRun> toRuns(UnitTHConfig config) {
		List<TestRun> result = new ArrayList<>();
		for (Map<String, Object> r : runs) {
			Map<String, TestPackage> packages = new HashMap<>();
			for (Object m : (List<Object>) r.get("modules")) {
				TestModule tm = module((Map<String, Object>) m);
				if (config.skipCommentTests()) {
					tm.removeCommentTests();
				}
				ReportParser.addToPackage(packages, tm);
			}
			TestRun run = new TestRun(config);
			run.setRunPath((String) r.get("sourcePath"));
			run.addTestPackages(new HashMap<>(packages));
			result.add(run);
		}
		return result;
	}

	/**
	 * Backend-independent content of every run, by run id: numbers as
	 * doubles, so a JSON and a SQLite copy of the same runs compare equal.
	 */
	public Map<String, String> canonicalRuns() {
		Map<String, String> result = new LinkedHashMap<>();
		for (Map<String, Object> r : runs) {
			result.put((String) r.get("id"), canonical(r));
		}
		return result;
	}

	private static String canonical(Object v) {
		if (v instanceof Map<?, ?> m) {
			StringBuilder sb = new StringBuilder("{");
			m.forEach((k, x) -> sb.append(k).append('=').append(canonical(x)).append(';'));
			return sb.append('}').toString();
		}
		if (v instanceof List<?> l) {
			StringBuilder sb = new StringBuilder("[");
			l.forEach(x -> sb.append(canonical(x)).append(','));
			return sb.append(']').toString();
		}
		if (v instanceof Number n) {
			return Double.toString(n.doubleValue());
		}
		return String.valueOf(v);
	}

	static Map<String, Object> module(TestModule tm) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("name", tm.getName());
		m.put("date", tm.getExecutionDate());
		m.put("time", tm.getExecutionTimeDouble());
		m.put("tests", (long) tm.getNoTestCases());
		m.put("failures", (long) tm.getNoFailures());
		m.put("errors", (long) tm.getNoErrors());
		m.put("ignored", (long) tm.getNoIgnored());
		m.put("classIgnored", tm.getIsIgnored());
		List<Object> cases = new ArrayList<>();
		for (TestCase tc : tm.getTestCases().values()) {
			cases.add(testCase(tc.getName(), tc.getClassName(), tc.getModuleName(), tc.getVerdict().name(),
					tc.getExecutionTimeDouble()));
		}
		m.put("cases", cases);
		return m;
	}

	static Map<String, Object> testCase(String name, String className, String moduleName, String verdict,
			Object time) {
		Map<String, Object> c = new LinkedHashMap<>();
		c.put("name", name);
		c.put("class", className);
		c.put("module", moduleName);
		c.put("verdict", verdict);
		c.put("time", time);
		return c;
	}

	@SuppressWarnings("unchecked")
	static TestModule module(Map<String, Object> m) {
		TestModule tm = new TestModule();
		tm.setName((String) m.get("name"));
		tm.setFormattedDate((String) m.get("date"));
		tm.setExecutionTime(String.valueOf(m.get("time")));
		tm.setNoTestCases(String.valueOf(m.get("tests")));
		tm.setNoFailures(String.valueOf(m.get("failures")));
		tm.setNoErrors(String.valueOf(m.get("errors")));
		tm.setNoIgnored(String.valueOf(m.get("ignored")));
		if (Boolean.TRUE.equals(m.get("classIgnored"))) {
			tm.setAsIgnored();
		}
		for (Object o : (List<Object>) m.get("cases")) {
			Map<String, Object> c = (Map<String, Object>) o;
			TestCase tc = new TestCase();
			tc.setName((String) c.get("name"));
			tc.setClassName((String) c.get("class"));
			tc.setModuleName((String) c.get("module"));
			tc.setVerdict(TestCaseVerdict.valueOf((String) c.get("verdict")));
			tc.setExecutionTime(String.valueOf(c.get("time")));
			tm.addTestCase(tc);
		}
		return tm;
	}
}

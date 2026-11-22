/*
 * MIT License - see LICENSE.txt
 */
package unitth.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import unitth.html.junit.HtmlMainGen;
import unitth.html.junit.HtmlModuleGen;
import unitth.html.junit.HtmlPackageGen;
import unitth.jenkins.JenkinsReportParser;
import unitth.junit.CTRFReportParser;
import unitth.junit.JUnitReportParser;
import unitth.junit.TestHistory;
import unitth.store.JsonMigration;
import unitth.store.JsonRunStore;
import unitth.store.RunId;
import unitth.store.RunStore;
import unitth.store.SqliteRunStore;
import unitth.store.StoreLock;

public class UnitTH {
	public static final String VERSION_NUMBER = "4.0";

	private static final String HELP_TEXT = "\n"
			+ " UnitTH - Unit Test History\n"
			+ " MIT License\n\n"
			+ " Unit Test (report) history generator - UnitTH v"
			+ VERSION_NUMBER
			+ "\n"
			+ "------------------------------------------------------\n"
			+ "This program is to be used for multiple generated\n"
			+ "test runs and test reports. The folders where\n"
			+ "the test results and generated reports are\n"
			+ "placed counts as input to this test history\n"
			+ "generator.\n"
			+ "\n"
			+ "Input and output properties shall be set using any of these three\n"
			+ "methods (given in the priority order understood by the application,\n"
			+ "ie. system parameters overrides local properties).\n\n"
			+ " 1) as system parameters in build scripts\n"
			+ " 2) as D flags in Ant or Maven invocation\n"
			+ " 3) in unitth.properties in the working folder\n"
			+ " 4) in unitth.properties in the $HOME folder\n"
			+ "\n"
			+ "Example:\n"
			+ "\n"
			+ "> java -jar unitth.jar report_1 report_2 report_3\n"
			+ "\n"
			+ "> java -jar unitth.jar report_2009-*\n" + "\n"
			+ "\n"
			+ "> java -jar unitth.jar -j jenkinsInstallation/builds/unitth-job/builds\n" + "\n"
			+ "\n"
			+ "> java -jar unitth.jar --store history.db --project owner_repo --ctrf reports/*\n"
			+ "  Keeps parsed runs in the SQLite database history.db (one database for\n"
			+ "  all projects); later invocations only parse new run folders and the\n"
			+ "  raw reports of stored runs may be deleted.\n"
			+ "\n"
			+ "> java -jar unitth.jar --store history.db --migrate-json stores/ --apply\n"
			+ "  Moves the JSON run stores of UnitTH 3 into the database, one project\n"
			+ "  per file, and deletes each JSON file after verifying the copy.\n"
			;

	private static final String USAGE_TEXT = "\n"
			+ "UnitTH - Unit Test History\n"
			+ "MIT License\n\n"
			+ "   Test (report) history generator - UnitTH v"
			+ VERSION_NUMBER
			+ "\n"
			+ "-----------------------------------------------------\n"
			+ "This program parses test results and test reports\n"
			+ "to generate a historical summary of results.\n"
			+ "\n"
			+ "Usage: java -jar unitth.jar --help\n"
			+ "\n"
			+ "Usage: java -jar unitth.jar <folder including generated XML and HTML results and report files> * N\n"
			+ "Example: java -jar unitth.jar report.th/report-0*\n"
			+ "\n"
			+ "Integration with Jenkins and Hudson can be done by using the -j or --jenkins flags. Note that the XML report file filter needs to be set to match junitResult.xml\n"
			+ "\n"
			+ "Usage: java -jar unitth.jar <-j|--jenkins> <Path to folder where all Jenkins reports have been generated. Usually <jenkins installation>/jobs/<job name>/builds\n"
			+ "Example: java -jar unitth.jar -j ../builds/unitth-job/builds\n"
			+ "\n"
			+ "Run store (incremental history, keeps the newest unitth.max.runs runs per project, default 100):\n"
			+ "Usage: java -jar unitth.jar --store <file.db> [--project <id>] [--ingest-only] [-c|--ctrf|-j|--jenkins] <folders>\n"
			+ "  --store <file>      the run store (or -Dunitth.store.file=<file>)\n"
			+ "  --project <id>      project to ingest into (required with folders), or the\n"
			+ "                      comma-separated projects to report on; default: all projects\n"
			+ "  --store-type <t>    sqlite (default) or json (UnitTH 3 file store, one file per project)\n"
			+ "  --ingest-only       only add new runs to the store, do not generate the report\n"
			+ "  --store-dir <d>     json only: report on all run stores in <d> (ingest still goes to --store)\n"
			+ "  lock: -Dunitth.store.lock.timeout=<s> (default 60); on timeout the ingest is skipped\n"
			+ "\n"
			+ "Migration of JSON run stores (dry run unless --apply):\n"
			+ "Usage: java -jar unitth.jar --store <file.db> --migrate-json <file.json|dir> [--apply] [--merge] [--project <id>]\n"
			+ "  each file becomes the project named like the file (without .json); --project renames a single file\n"
			+ "  --merge adds to an existing project instead of refusing it\n"
			;

	private static final String FLAG_HELP_LONG = "--help";
	private static final String FLAG_HELP_SHORT = "-h";
	private static final String FLAG_JENKINS_SHORT = "-j";
	private static final String FLAG_JENKINS_LONG = "--jenkins";
	private static final String FLAG_CTRF_SHORT = "-c";
	private static final String FLAG_CTRF_LONG = "--ctrf";
	private static final String FLAG_VERSION_SHORT = "-v";
	private static final String FLAG_VERSION_LONG = "--version";
	private static final String FLAG_STORE = "--store";
	private static final String FLAG_INGEST_ONLY = "--ingest-only";
	private static final String FLAG_STORE_DIR = "--store-dir";
	private static final String FLAG_STORE_TYPE = "--store-type";
	private static final String FLAG_PROJECT = "--project";
	private static final String FLAG_MIGRATE_JSON = "--migrate-json";
	private static final String FLAG_APPLY = "--apply";
	private static final String FLAG_MERGE = "--merge";
	private static final List<String> VALUE_OPTIONS = List.of(FLAG_STORE, FLAG_STORE_DIR, FLAG_STORE_TYPE,
			FLAG_PROJECT, FLAG_MIGRATE_JSON);
	private static final List<String> SWITCHES = List.of(FLAG_INGEST_ONLY, FLAG_APPLY, FLAG_MERGE);
	/** Seconds to wait for the run store lock before skipping the ingest. */
	public static final String PROP_LOCK_TIMEOUT = "unitth.store.lock.timeout";
	private static final long DEFAULT_LOCK_TIMEOUT = 60;
	private static final String RUN_STORE = "Run store '";

	public static final String CSS_DIR = "css";
	public static final String CSS_FILE = "style.css";
	public static final String JS_DIR = "js";
	public static final String SORT_SCRIPT = "tablesort.js";

	/** Exit/status codes returned by {@link #run(String...)}. */
	public static final int OK = 0;
	public static final int FAILED = 1;

	private final UnitTHConfig baseConfig;
	private UnitTHConfig config;

	protected ArrayList<ArrayList<File>> testRuns = null;
	protected ArrayList<String> dirs = null;
	protected ReportParser parser = null;
	protected TestHistory theHistory = null;
	private boolean ingestOnly = false;
	private String storeDir = null;
	private String migrateSource = null;
	private boolean apply = false;
	private boolean merge = false;

	public static void main(String[] args) {
		Locale.setDefault(Locale.US);
		UnitTH thg = new UnitTH(UnitTHConfig.fromEnvironment());
		thg.run(args);
		if (thg.config.debug()) {
			Log.out(thg.toString());
		}
	}

	public UnitTH(UnitTHConfig config) {
		this.baseConfig = config;
		this.config = config;
	}

	public UnitTHConfig getConfig() {
		return config;
	}

	public TestHistory getHistory() {
		return theHistory;
	}

	/**
	 * Parses the given report folders and generates the HTML history.
	 *
	 * @return {@link #OK} if a report was generated (or help/version was
	 *         printed), {@link #FAILED} otherwise.
	 */
	public int run(String... args) {
		config = baseConfig.withInputArgs(Arrays.asList(args));
		List<String> rest = new ArrayList<>(Arrays.asList(args));
		if (!parseOptions(rest)) {
			return FAILED;
		}
		if (migrateSource != null) {
			return migrate();
		}
		if (rest.isEmpty() && config.storeFile() == null && storeDir == null) {
			Log.out(USAGE_TEXT);
			return OK;
		}
		String first = rest.isEmpty() ? "" : rest.get(0);
		if (first.equals(FLAG_HELP_LONG) || first.equals(FLAG_HELP_SHORT)) {
			Log.out(HELP_TEXT);
			return OK;
		}
		if (first.equals(FLAG_VERSION_SHORT) || first.equals(FLAG_VERSION_LONG)) {
			Log.out("UnitTH version: " + VERSION_NUMBER);
			return OK;
		}
		long timeStamp = System.currentTimeMillis();
		printProperties();

		String[] folders;
		try {
			folders = selectParser(rest);
		} catch (UnitTHException e) {
			Log.error(e.getMessage());
			return FAILED;
		}
		if (!parseAndCalculate(folders)) {
			return FAILED;
		}
		if (ingestOnly) {
			return OK;
		}
		unpackAndGenerate();

		if (!(parser instanceof JenkinsReportParser) && theHistory.getNoExecutedTestCases() < 1) {
			Log.error("No test cases has been parsed, skipping report generation.");
			return FAILED;
		}

		long diff = System.currentTimeMillis() - timeStamp;
		Log.out("\nA test history report has been generated in "
				+ diff + " ms at '" + config.rootFolder() + "'.");
		return OK;
	}

	/* Consumes the leading store and migration options; false on invalid use. */
	private boolean parseOptions(List<String> rest) {
		ingestOnly = false;
		apply = false;
		merge = false;
		storeDir = null;
		migrateSource = null;
		while (!rest.isEmpty() && (VALUE_OPTIONS.contains(rest.get(0)) || SWITCHES.contains(rest.get(0)))) {
			String flag = rest.remove(0);
			if (SWITCHES.contains(flag)) {
				ingestOnly |= flag.equals(FLAG_INGEST_ONLY);
				apply |= flag.equals(FLAG_APPLY);
				merge |= flag.equals(FLAG_MERGE);
				continue;
			}
			if (rest.isEmpty()) {
				return fail("The " + flag + " option requires an argument.");
			}
			String value = rest.remove(0);
			switch (flag) {
			case FLAG_STORE -> config = config.withStoreFile(value);
			case FLAG_STORE_DIR -> storeDir = value;
			case FLAG_STORE_TYPE -> config = config.withStoreType(value.trim().toLowerCase(Locale.ROOT));
			case FLAG_PROJECT -> config = config.withProject(value);
			default -> migrateSource = value;
			}
		}
		return validateOptions();
	}

	private boolean validateOptions() {
		String type = config.storeType();
		if (!UnitTHConfig.STORE_SQLITE.equals(type) && !UnitTHConfig.STORE_JSON.equals(type)) {
			return fail("Unknown run store type '" + type + "', use " + FLAG_STORE_TYPE + " sqlite|json.");
		}
		if (ingestOnly && config.storeFile() == null) {
			return fail("The " + FLAG_INGEST_ONLY + " option requires a run store (" + FLAG_STORE + " <file>).");
		}
		if (migrateSource == null && (apply || merge)) {
			return fail("The " + FLAG_APPLY + " and " + FLAG_MERGE + " options are only used with " + FLAG_MIGRATE_JSON + ".");
		}
		if (config.jsonStore()) {
			return migrateSource == null
					|| fail("The " + FLAG_MIGRATE_JSON + " option migrates into the SQLite store, not " + FLAG_STORE_TYPE + " json.");
		}
		if (storeDir != null) {
			return fail("The " + FLAG_STORE_DIR + " option is for JSON stores; with the SQLite store use " + FLAG_STORE
					+ " <file.db> without " + FLAG_PROJECT + " to report on all projects.");
		}
		if (migrateSource != null && config.storeFile() == null) {
			return fail("The " + FLAG_MIGRATE_JSON + " option needs the database to migrate into (" + FLAG_STORE + " <file.db>).");
		}
		if (config.storeFile() != null && config.storeFile().toLowerCase(Locale.ROOT).endsWith(".json")) {
			return fail("'" + config.storeFile() + "' is a JSON run store: migrate it into a database with "
					+ FLAG_MIGRATE_JSON + ", or pass " + FLAG_STORE_TYPE + " json to keep using it.");
		}
		try {
			projects().forEach(SqliteRunStore::checkProject);
		} catch (IllegalArgumentException e) {
			return fail(e.getMessage());
		}
		return true;
	}

	private static boolean fail(String message) {
		Log.error(message);
		return false;
	}

	/* The --project ids (comma-separated), empty if not given. */
	private List<String> projects() {
		if (config.project() == null) {
			return List.of();
		}
		return Arrays.stream(config.project().split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
	}

	private static Duration lockTimeout() {
		return Duration.ofSeconds(Long.getLong(PROP_LOCK_TIMEOUT, DEFAULT_LOCK_TIMEOUT));
	}

	/* --migrate-json: moves JSON stores into the --store database (dry run unless --apply). */
	private int migrate() {
		List<Path> files;
		try {
			files = JsonMigration.sources(Path.of(migrateSource));
		} catch (IOException e) {
			Log.error("JSON run stores could not be listed: " + e.getMessage());
			return FAILED;
		}
		List<String> projects = projects();
		if (projects.size() > 1 || (!projects.isEmpty() && files.size() > 1)) {
			Log.error("The " + FLAG_PROJECT + " option can only name the project of a single JSON store.");
			return FAILED;
		}
		if (files.isEmpty()) {
			Log.error("No JSON run stores found in '" + migrateSource + "'.");
			return FAILED;
		}
		Path db = Path.of(config.storeFile());
		boolean ok = true;
		for (Path f : files) {
			JsonMigration.Result r = JsonMigration.migrate(f, db, projects.isEmpty() ? null : projects.get(0), apply,
					merge, lockTimeout());
			Log.out(r.toString());
			ok &= r.status().ok();
		}
		if (!apply) {
			Log.out("Dry run, nothing was changed; add " + FLAG_APPLY + " to migrate.");
		}
		return ok ? OK : FAILED;
	}

	/* Chooses the parser from the mode flag and returns the run folders. */
	private String[] selectParser(List<String> rest) throws UnitTHException {
		String first = rest.isEmpty() ? "" : rest.get(0);
		if (first.equals(FLAG_JENKINS_SHORT) || first.equals(FLAG_JENKINS_LONG)) {
			if (rest.size() < 2) {
				throw new UnitTHException("The Jenkins flags (-j --jenkins) require one additional argument pointing to the Jenkins builds folder.");
			}
			parser = new JenkinsReportParser(config);
			return jenkinsBuildFolders(rest.get(1));
		}
		if (first.equals(FLAG_CTRF_SHORT) || first.equals(FLAG_CTRF_LONG)) {
			parser = new CTRFReportParser(config);
			return rest.subList(1, rest.size()).toArray(new String[0]);
		}
		parser = new JUnitReportParser(config);
		return rest.toArray(new String[0]);
	}

	private String[] jenkinsBuildFolders(String path) {
		File jenkinsBuildDir = new File(path);
		ArrayList<String> buildFolders = new ArrayList<>();
		File[] builds = jenkinsBuildDir.listFiles();
		if (builds != null) {
			for (File build : builds) {
				if (build.isDirectory()) {
					buildFolders.add(build.getAbsolutePath());
				}
			}
		} else {
			Log.error("Jenkins build reports folder '" + jenkinsBuildDir.getAbsolutePath()
					+ "' does not exists, please check the input arguments '-j <folder path>'.");
		}
		return buildFolders.toArray(new String[0]);
	}

	private FilenameFilter createReportFileFilter() {
		final boolean ctrfOnly = parser instanceof CTRFReportParser;
		final String xmlFilter = config.xmlReportFilter();
		final String jsonFilter = config.jsonReportFilter();
		final String format = config.reportFormat();
		return (dir, name) -> {
			boolean isXml = (name.endsWith(".xml") || name.endsWith(".XML"))
					&& name.startsWith(xmlFilter);
			boolean isJson = (name.endsWith(".json") || name.endsWith(".JSON"))
					&& name.startsWith(jsonFilter) && !JsonRunStore.isStoreFile(new File(dir, name).toPath());
			if (ctrfOnly || "json".equalsIgnoreCase(format)) {
				return isJson;
			}
			if ("xml".equalsIgnoreCase(format)) {
				return isXml;
			}
			return isXml || isJson;
		};
	}

	private void unpackAndGenerate() {
		try {
			new File(config.rootFolder()).mkdir();
			extractFilesFromJar();
		} catch (Exception e) {
			Log.error("Could not create the report folder or extract static files", e);
			return;
		}
		if (null != theHistory) {
			boolean graphs = config.generateExecTimeGraphs();
			new HtmlMainGen(theHistory, graphs).generateHtmlHistory();
			new HtmlPackageGen(theHistory, graphs).generateHtmlHistory();
			new HtmlModuleGen(theHistory, graphs).generateHtmlHistory();
		}
	}

	private void collectAllFiles(String... args) throws UnitTHException {
		dirs = new ArrayList<>();
		testRuns = new ArrayList<>();

		int effectiveStart = Math.max(0, args.length - config.maxRuns());
		FilenameFilter filter = createReportFileFilter();
		for (int i = effectiveStart; i < args.length; i++) {
			File d = new File(args[i]);
			if (!d.exists()) {
				throw new UnitTHException("Folder '" + d.getAbsoluteFile()
						+ "' given as input argument does not exist.");
			}
			File[] files = d.isDirectory() ? d.listFiles(filter) : null;
			ArrayList<File> testRunFiles = files == null ? new ArrayList<>()
					: Arrays.stream(files).filter(File::isFile).collect(Collectors.toCollection(ArrayList::new));
			if (!testRunFiles.isEmpty()) {
				dirs.add(args[i]);
				testRuns.add(testRunFiles);
			}
		}
	}

	public boolean parseAndCalculate(String... args) {
		try {
			collectAllFiles(args);
		} catch (UnitTHException uthe) {
			Log.error(uthe.getMessage());
			return false;
		}

		if (config.storeFile() != null || storeDir != null) {
			theHistory = storeHistory();
			if (theHistory == null) {
				return false;
			}
		} else if (!testRuns.isEmpty()) {
			theHistory = parser.parseRuns(testRuns, dirs);
		} else {
			Log.error("There are no files to parse! Check the input parameters and properties.");
			Log.out(USAGE_TEXT);
			return false;
		}
		if (ingestOnly) {
			return true;
		}
		theHistory.calcStats();
		if (config.debug()) {
			Log.out(theHistory.toString());
		}
		return true;
	}

	private enum Ingest { ADDED, KNOWN, FAILED }

	/* Parses and adds the i-th collected run unless its content is already known. */
	private Ingest ingestRun(RunStore store, int i) {
		try {
			String id = RunId.of(testRuns.get(i));
			if (store.isKnown(id)) {
				return Ingest.KNOWN;
			}
			store.add(id, dirs.get(i), parser.parseRun(testRuns.get(i), dirs.get(i)));
			return Ingest.ADDED;
		} catch (IOException e) {
			Log.error("Could not read run folder '" + dirs.get(i) + "', it is retried next time", e);
			return Ingest.FAILED;
		}
	}

	/*
	 * Ingests the collected runs into the --store (if any), then returns the
	 * history of the stored runs: of all JSON stores in --store-dir if given,
	 * of the --project projects (default: all) of a SQLite store; null on errors.
	 */
	private TestHistory storeHistory() {
		if (config.storeFile() == null) {
			if (!testRuns.isEmpty()) {
				Log.error("Run folders need a run store to ingest into (" + FLAG_STORE + " <file>).");
				return null;
			}
		} else if ((config.jsonStore() || !testRuns.isEmpty()) && !ingestIntoStore(Path.of(config.storeFile()))) {
			return null;
		}
		try {
			TestHistory history = new TestHistory(config);
			for (RunStore store : reportStores()) {
				store.toRuns(config).forEach(history::addTestRun);
			}
			if (history.getNoRuns() == 0) {
				Log.error("The run store is empty and there are no new runs to parse.");
				return null;
			}
			return history;
		} catch (IOException e) {
			Log.error("Run stores could not be read", e);
			return null;
		}
	}

	private List<? extends RunStore> reportStores() throws IOException {
		if (!config.jsonStore()) {
			return SqliteRunStore.loadAll(Path.of(config.storeFile()), projects());
		}
		return storeDir != null ? JsonRunStore.loadAll(Path.of(storeDir))
				: List.of(JsonRunStore.load(Path.of(config.storeFile())));
	}

	private RunStore loadForIngest(Path storePath) throws IOException {
		return config.jsonStore() ? JsonRunStore.load(storePath) : SqliteRunStore.load(storePath, projects().get(0));
	}

	/*
	 * Adds the collected runs that are not yet in the store and trims it to
	 * maxRuns, holding the store lock. A lock timeout skips the ingest with a
	 * warning; false only if the store could not be used at all.
	 */
	private boolean ingestIntoStore(Path storePath) {
		if (!config.jsonStore() && projects().size() != 1) {
			Log.error("Run folders need one project to ingest into (" + FLAG_PROJECT + " <id>, e.g. <owner>_<repo>).");
			Log.out(storeLine(storePath) + " ingest=failed");
			return false;
		}
		try {
			String summary = StoreLock.locked(storePath, lockTimeout(), () -> ingestLocked(storePath));
			Log.out(summary);
			return true;
		} catch (StoreLock.LockTimeoutException e) {
			Log.warn(e.getMessage() + "; " + testRuns.size() + " run folder(s) were not stored");
			Log.out(storeLine(storePath) + " ingest=skipped");
			return true;
		} catch (IOException e) {
			Log.error(RUN_STORE + storePath + "' could not be used", e);
			Log.out(storeLine(storePath) + " ingest=failed");
			return false;
		}
	}

	private String storeLine(Path storePath) {
		String project = config.jsonStore() || config.project() == null ? "" : "' project '" + config.project();
		return RUN_STORE + storePath + project + "': found=" + testRuns.size();
	}

	private String ingestLocked(Path storePath) throws IOException {
		RunStore store = loadForIngest(storePath);
		int added = 0;
		int known = 0;
		int failed = 0;
		for (int i = 0; i < testRuns.size(); i++) {
			switch (ingestRun(store, i)) {
			case ADDED -> added++;
			case KNOWN -> known++;
			default -> failed++;
			}
		}
		int dropped = store.trim(config.maxRuns());
		store.save();
		return storeLine(storePath) + " added=" + added
				+ " known=" + known + " failed=" + failed + " dropped=" + dropped + " stored=" + store.size()
				+ " ingest=" + (failed == 0 ? "ok" : "failed");
	}

	private void extractFilesFromJar() throws IOException, UnitTHException {
		String root = config.rootFolder();
		getFileFromJar("/" + CSS_DIR + "/" + CSS_FILE,
				root + File.separator + CSS_DIR + File.separator + CSS_FILE, CSS_DIR);
		getFileFromJar("/javascript/" + SORT_SCRIPT,
				root + File.separator + JS_DIR + File.separator + SORT_SCRIPT, JS_DIR);
	}

	public void getFileFromJar(String fileName, String outputName, String dest)
			throws IOException, UnitTHException {
		try (InputStream in = UnitTH.class.getResourceAsStream(fileName)) {
			if (null == in) {
				throw new UnitTHException("Could not extract '" + fileName
						+ "' from jar file (target dir: '" + dest + "').");
			}
			new File(config.rootFolder(), dest).mkdirs();
			try (OutputStream out = new FileOutputStream(outputName)) {
				in.transferTo(out);
			}
		}
	}

	private void printProperties() {
		Log.out("Using the following properties");
		Log.out(" " + UnitTHConfig.PROP_HTML_REPORT_PATH + " = " + config.reportPath());
		Log.out(" " + UnitTHConfig.PROP_REPORT_DIR + " = " + config.rootFolder());
		Log.out(" " + UnitTHConfig.PROP_XML_REPORT_FILTER + " = " + config.xmlReportFilter());
		Log.out(" " + UnitTHConfig.PROP_GEN_EXECTIMEGRAPHS + " = " + config.generateExecTimeGraphs());
		Log.out(" " + UnitTHConfig.PROP_USE_ABS_PATHS + " = " + config.useAbsPaths());
		Log.out(" " + UnitTHConfig.PROP_REPORT_FORMAT + " = " + config.reportFormat());
		if (storeDir != null) {
			Log.out(" " + FLAG_STORE_DIR + " = " + storeDir);
		}
		if (config.storeFile() != null) {
			Log.out(" " + UnitTHConfig.PROP_STORE_FILE + " = " + config.storeFile());
			Log.out(" " + UnitTHConfig.PROP_STORE_TYPE + " = " + config.storeType());
			if (!config.jsonStore()) {
				Log.out(" " + UnitTHConfig.PROP_STORE_PROJECT + " = " + (config.project() == null ? "(all)" : config.project()));
			}
			Log.out(" " + UnitTHConfig.PROP_MAX_RUNS + " = " + config.maxRuns());
		}
	}
}

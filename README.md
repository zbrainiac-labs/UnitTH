# UnitTH - Unit Test History

**Track how your test results evolve over time.**

UnitTH parses JUnit XML and CTRF JSON reports from multiple test runs and generates a single HTML dashboard showing pass rates, trends, and per-test-case history across all runs.

## Why

CI pipelines produce test reports, but each report is a snapshot. When a test starts flaking, or pass rates slowly degrade, you need history. UnitTH fills that gap:

- **Spot regressions early** - see pass rate trends over the last 3/7 days or N runs
- **Find flaky tests** - the verdict spread shows exactly which runs a test failed in
- **Track progress** - watch test count and pass rate improve over time
- **Zero infrastructure** - no database, no server, just a JAR and your XML/JSON reports

## What

UnitTH reads standard JUnit XML (`<testsuite>/<testcase>`) and CTRF JSON from one or more timestamped folders and produces a self-contained HTML report with:

| Feature | Description |
|---------|-------------|
| Dashboard | Overview with pass rate, run count, best/worst run, trends |
| Projects | One expandable row per package (project): latest run, pass rate, change since the previous run; opening it lists all runs of the project |
| Package view | Aggregated stats by package, with its runs, test cases and verdict spread |
| Module view | Per-test-class history; hidden when every package has exactly one module (e.g. CTRF from the DataOps pipeline) |
| Test case spread | Color-coded grid showing pass/fail per test per run |
| Trend charts | Chart.js interactive graphs for pass rate, test count, execution time, failures |

The output is a static HTML5 site (responsive, dark mode) that can be opened locally or published to any web server.

## How

### Prerequisites

- Java 21+
- Maven: use the bundled wrapper `./mvnw` (pins Maven 3.9.14)

### Build

```bash
./mvnw clean package
```

This produces `target/unitth.jar`.

### Run

Point UnitTH at folders containing JUnit XML reports. Each folder represents one test run.

```bash
java -jar unitth.jar ./reports/2026-04-25 ./reports/2026-04-26 ./reports/2026-04-27
```

Or use a glob:

```bash
java -jar unitth.jar ./reports/*
```

The report is written to `report.th/` by default. Open `report.th/index.html` in a browser.

### Jenkins integration

```bash
java -jar unitth.jar -j /path/to/jenkins/jobs/my-job/builds
```

### Run store (incremental history)

With `--store <file.db>` UnitTH keeps every parsed run in a SQLite database. One database holds all projects: every row carries a `project_id`, and ingest goes to the project given with `--project <id>` (e.g. `<owner>_<repo>`). Later invocations only parse run folders that are not in the store yet, and the report is always built from the store, so the raw report folders of stored runs can be deleted.

```bash
# first call: existing (XML or CTRF) history is converted into the store
java -jar unitth.jar --store history.db --project o_r --ctrf ./reports/*
# later calls: only new folders are parsed
java -jar unitth.jar --store history.db --project o_r --ctrf ./reports/2026-05-01T080000Z
# regenerate the report of one project, or of several (comma-separated)
java -jar unitth.jar --store history.db --project o_r
# regenerate the report of all projects
java -jar unitth.jar --store history.db
# only add runs, no report
java -jar unitth.jar --store history.db --project o_r --ingest-only --ctrf ./reports/*
```

- A run is identified by a SHA-256 hash of its report files (names + content), so re-ingesting the same reports adds nothing, and a reused folder with new reports is a new run. Run ids, seen ids and retention are per project: the same reports in two projects are two runs.
- Each project keeps its newest `unitth.max.runs` runs (default 100); dropped runs are remembered and not added again.
- A store file is never read as report input, even if it lies in a run folder.
- The output is identical to parsing the raw folders (verified by `SqliteStoreE2EIT` and, for the JSON store, `StoreModeTest`).
- Writes are copy-on-write: the database is copied to a sibling file, changed in one transaction and renamed over the original, so a reader never sees a partial write. The database can be inspected with any SQLite tool (`sqlite3 -readonly history.db`); tables `project`, `seen`, `run`, `module`, `test_case`.
- Updates hold an exclusive lock: `<store>.lock` is created atomically and removed afterwards, which also works across containers on a shared bind mount, where OS file locks (including SQLite's own) are not seen. Threads in one JVM are serialised in addition. A lock file older than 10 minutes, left by a crashed run, is taken over. If the lock is not free within `unitth.store.lock.timeout` seconds (default 60), the ingest is skipped with a warning and the report is built from the stored runs.
- Each ingest prints a summary line ending in `ingest=ok`, `ingest=skipped` or `ingest=failed`. Scripts should only delete run folders after `ingest=ok`.
- Supported platforms: Linux (glibc) and macOS, x86_64 and aarch64. The jar only contains the SQLite natives of these platforms; Windows, musl (Alpine) and others are not supported with the SQLite store.

#### JSON store (UnitTH 3) and migration

The UnitTH 3 format, one JSON file per project, is still available with `--store-type json` (or `unitth.store.type=json`), including `--store-dir <dir>` to report on all store files in a directory:

```bash
java -jar unitth.jar --store-type json --store stores/project-one.json --store-dir stores --ctrf ./reports/2026-05-01T080000Z
```

`--migrate-json <file.json|dir>` moves JSON stores into the database, one project per file, named like the file without `.json`. It is a dry run unless `--apply` is given. Each copy is verified (seen ids and every run) before it replaces the database, and only then is the JSON file deleted; a file that cannot be migrated is kept and the exit code is 1. An existing project is refused unless `--merge` is given; `--project <id>` names the project of a single file, e.g. to merge two spellings of one repository:

```bash
java -jar unitth.jar --store stores/unitth.db --migrate-json stores            # plan
java -jar unitth.jar --store stores/unitth.db --migrate-json stores --apply    # migrate
java -jar unitth.jar --store stores/unitth.db --project o_r --migrate-json stores/O_r.json --apply --merge
```

`e2e/migrate-json-to-sqlite.sh` wraps this for the DataOpsBackbone stores: backup, baseline report from the JSON stores, migration and a check that the report from the database equals the baseline (`--apply --on-copy` rehearses on a copy).

### UnitTH's own test history

CI records UnitTH's own test results as project `zbrainiac-labs_UnitTH` in the shared DataOpsBackbone report (`local-ci/record-history.sh`, see [Local CI and deployment](#local-ci-and-deployment)).

### Configuration

Properties are resolved in this order (first match wins):

1. `-D` flags on the command line
2. `unitth.properties` in the working directory
3. `unitth.properties` in `$HOME` (only read if there is no file in the working directory)
4. Built-in defaults

At most the 100 most recent run folders are included in a report (`unitth.max.runs`).

| Property | Default | Description |
|----------|---------|-------------|
| `unitth.report.dir` | `report.th` | Output directory for the generated report |
| `unitth.html.report.path` | `.` | Relative path to JUnit HTML reports (for linking) |
| `unitth.xml.report.filter` | `TEST-` | Filename prefix filter for XML files |
| `unitth.json.report.filter` | `TEST_` | Filename prefix filter for JSON files |
| `unitth.report.format` | `json` | File format filter: `xml`, `json`, or `both` |
| `unitth.generate.exectimegraphs` | `false` | Generate execution time graphs |
| `unitth.use.absolute.paths` | `false` | Use absolute paths in report links |
| `unitth.debug` | `false` | Verbose parser output (`-D` flag only) |
| `unitth.store.file` | (none) | Run store file, same as `--store <file>` |
| `unitth.store.type` | `sqlite` | Run store type, same as `--store-type`: `sqlite` or `json` |
| `unitth.store.project` | (none) | Project(s), same as `--project <id>` |
| `unitth.max.runs` | `100` | Runs per report and runs kept per project in the store |
| `unitth.store.lock.timeout` | `60` | Seconds to wait for the store lock (`-D` flag only) |
| `unitth.ctrf.skip.comments` | `true` | Drop SQL comment lines reported as tests (name blank or starting with `#`, CTRF message `Commented or empty`), for new input and stored runs |

Example with `-D` flags:

```bash
java \
  -Dunitth.report.dir=./output \
  -Dunitth.report.format=json \
  -Dunitth.json.report.filter=TEST_ \
  -Dunitth.generate.exectimegraphs=true \
  -jar unitth.jar ./reports/*
```

### Expected input format

Each run folder should contain one or more JUnit XML or CTRF JSON files:

```
reports/
  2026-04-25T110025Z/
    TEST_my-suite.xml
  2026-04-26T131707Z/
    TEST_my-suite.json
  2026-04-27T182826Z/
    TEST_my-suite.xml
    TEST_my-suite.json
```

Folder names are parsed as execution timestamps (e.g. `2026-04-27T182826Z` → `2026-04-27 18:28:26`). If the folder name is not a recognizable timestamp, `file.lastModified()` is used as fallback.

Both XML and JSON files can coexist in the same folder.

**JUnit XML format:**

```xml
<testsuite name="my.TestSuite" tests="3" failures="1" errors="0" skipped="0" time="1.234">
  <testcase name="testOne" classname="my.TestSuite" time="0.5"/>
  <testcase name="testTwo" classname="my.TestSuite" time="0.3">
    <failure message="expected true">assertion failed</failure>
  </testcase>
  <testcase name="testThree" classname="my.TestSuite" time="0.4"/>
</testsuite>
```

**CTRF JSON format:**

```json
{
  "results": {
    "tool": { "name": "sql-unit" },
    "summary": { "tests": 6, "passed": 6, "failed": 0, "pending": 0, "skipped": 0, "other": 0 },
    "tests": [
      { "name": "test_one", "status": "passed", "duration": 500 },
      { "name": "test_two", "status": "failed", "duration": 300, "message": "assertion failed" }
    ]
  }
}
```

In both `--ctrf` and default mode, CTRF JSON files are grouped by `results.environment.projectName` (e.g. `org_repo_SQLValidation` -> package `org_repo`, module `org_repo.SQLValidation`), falling back to the per-test `suite` field.

## Testing

| What | Command | Notes |
|------|---------|-------|
| Unit tests | `mvn test` | JUnit 5 + AssertJ (`src/test/java`) |
| Unit + E2E regression | `mvn verify` | `ReportE2EIT` runs the full pipeline on `src/test/resources/junitsamplereport` (XML, JSON, both, `--ctrf`) |
| Coverage | `mvn verify` | Report only, no gate: `target/site/jacoco/` (unit), `target/site/jacoco-it/` (E2E) |
| Golden snapshots | `mvn verify -Dunitth.updateGolden=true -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false` | Regenerates `src/test/resources/golden/*.txt` after an intended output change (unit tests are skipped because `ConcurrencyTest` also reads the golden files) |
| Manual smoke check | `./runtest.sh` | Shell script, not part of the Maven build |
| Deployment E2E | `sh e2e/deploy-e2e.sh` | Against the running DataOpsBackbone stack: jar checksum, in-container `--ctrf` run, nginx pages, run limit, packages, test-case tables, dates, store mode (same report as plain, second run `added=0`). `SAVE_BASELINE=<file>` / `BASELINE=<file>` save / compare page metrics. Env overrides: `RUNNER`, `BASE_URL`, `MAX_RUNS`, `STORE` |

### Local CI and deployment

`.github/workflows/ci.yml` runs on GitHub and, unchanged, locally under [act](https://github.com/nektos/act). Details: [local-ci/README.md](local-ci/README.md).

| What | Command | Notes |
|------|---------|-------|
| Full CI locally | `./local-ci/act.sh [--job=lint\|test\|sonar]` | lint (actionlint, ShellCheck), test (`mvnw verify`), sonar on the DataOpsBackbone runner image |
| Scan + quality gate | `./local-ci/sonar-self-scan.sh` | Trivy, gitleaks, ShellCheck, SonarQube gate; fails on any HIGH/BLOCKER/CRITICAL issue; writes `.sonar-issues.tsv` |
| Deploy | `./local-ci/deploy.sh [--quick] [--no-e2e] [--force]` | Jar into the DataOpsBackbone runner image, restart runners + report server, rebuild the report from the stores, then `e2e/deploy-e2e.sh` |

## Project structure

```
src/main/java/unitth/
  core/          Entry point (UnitTH), immutable run configuration (UnitTHConfig), parser base
  junit/         JUnit/CTRF data model and parsers (TestRun, TestModule, TestCase, etc.)
  jenkins/       Jenkins report parser
  html/junit/    HTML5 report generator (charts rendered client-side with Chart.js)
  html/          Shared HTML utilities
  store/         JSON run store (JsonRunStore), content-hash run ids, minimal JSON codec
src/main/resources/
  css/           Stylesheet
  javascript/    Table sorting script
src/test/java/   Unit tests and ReportE2EIT (in-process E2E regression)
src/test/resources/
  junitsamplereport/  Sample XML and CTRF runs used by the tests
  golden/             Golden metric snapshots for ReportE2EIT
e2e/deploy-e2e.sh    Deployment E2E check against the DataOpsBackbone stack
local-ci/            act, Sonar scan, deploy and test-history scripts (see local-ci/README.md)
runtest.sh           Manual smoke check
```

## Origin

Forked from [JUnitTH](http://junitth.sourceforge.net/) by Andreas Nyberg. Modernized with HTML5 output, cleaned codebase, and updated toolchain.

## License

[MIT](LICENSE.txt)

/*
 * MIT License - see LICENSE.txt
 */
package unitth.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import unitth.core.UnitTH;
import unitth.core.UnitTHConfig;
import unitth.junit.TestModule;
import unitth.junit.TestPackage;

/** Debug output of all parsers and the JUnit class-level ignore, end to end. */
class DebugAndIgnoreTest {

	private static UnitTHConfig debugConfig(Path out, String format) {
		Properties p = new Properties();
		p.setProperty(UnitTHConfig.PROP_REPORT_DIR, out.toString());
		p.setProperty(UnitTHConfig.PROP_REPORT_FORMAT, format);
		p.setProperty(UnitTHConfig.PROP_XML_REPORT_FILTER, "TEST_");
		p.setProperty(UnitTHConfig.PROP_JSON_REPORT_FILTER, "TEST_");
		p.setProperty(UnitTHConfig.PROP_DEBUG, "true");
		return UnitTHConfig.load(null, null, p);
	}

	private static List<String> samples(String suffix) throws IOException {
		List<String> folders = new ArrayList<>();
		try (Stream<Path> s = Files.list(ReportE2EIT.SAMPLES)) {
			for (Path d : s.filter(Files::isDirectory).sorted().toList()) {
				try (Stream<Path> f = Files.list(d)) {
					if (f.anyMatch(x -> x.toString().endsWith(suffix))) {
						folders.add(d.toString());
					}
				}
			}
		}
		return folders;
	}

	@Test
	void debugModeReportsForJUnitAndCtrf(@TempDir Path tmp) throws IOException {
		assertThat(new UnitTH(debugConfig(tmp.resolve("xml"), "xml")).run(samples(".xml").toArray(new String[0])))
				.isEqualTo(UnitTH.OK);
		List<String> ctrf = new ArrayList<>(List.of("--ctrf"));
		ctrf.addAll(samples(".json"));
		assertThat(new UnitTH(debugConfig(tmp.resolve("ctrf"), "json")).run(ctrf.toArray(new String[0])))
				.isEqualTo(UnitTH.OK);
		assertThat(tmp.resolve("xml/index.html")).exists();
		assertThat(tmp.resolve("ctrf/index.html")).exists();
	}

	@Test
	void debugModeReportsForJenkins(@TempDir Path tmp) throws IOException {
		Path build = Files.createDirectories(tmp.resolve("builds/1"));
		Files.writeString(build.resolve("junitResult.xml"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<result><suites><suite><name>org.Suite</name><duration>1.0</duration>
				<timestamp>2026-04-27T11:00:25</timestamp><cases><case><duration>1.0</duration>
				<className>org.Suite</className><testName>t</testName><failedSince>0</failedSince>
				</case></cases></suite></suites></result>
				""");
		Properties p = new Properties();
		p.setProperty(UnitTHConfig.PROP_REPORT_DIR, tmp.resolve("out").toString());
		p.setProperty(UnitTHConfig.PROP_REPORT_FORMAT, "xml");
		p.setProperty(UnitTHConfig.PROP_XML_REPORT_FILTER, "junitResult");
		p.setProperty(UnitTHConfig.PROP_DEBUG, "true");
		assertThat(new UnitTH(UnitTHConfig.load(null, null, p)).run("-j", tmp.resolve("builds").toString()))
				.isEqualTo(UnitTH.OK);
	}

	@Test
	void classLevelIgnoreCountsNoTestCases(@TempDir Path tmp) throws IOException {
		Path run = Files.createDirectories(tmp.resolve("in/2026-04-27T110025Z"));
		Files.writeString(run.resolve("TEST_ignored.xml"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<testsuite name="org.Ignored" tests="1" failures="0" errors="0" skipped="1" time="0"
				    timestamp="2026-04-27T11:00:25">
				  <testcase name="org.Ignored" classname="org.Ignored" time="0"><skipped/></testcase>
				</testsuite>
				""");
		Files.writeString(run.resolve("TEST_ok.xml"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<testsuite name="org.Ok" tests="1" failures="0" errors="0" skipped="0" time="1"
				    timestamp="2026-04-27T11:00:25">
				  <testcase name="works" classname="org.Ok" time="1"/>
				</testsuite>
				""");
		UnitTH th = new UnitTH(debugConfig(tmp.resolve("out"), "xml"));
		assertThat(th.run(run.toString())).isEqualTo(UnitTH.OK);
		TestModule ignored = th.getHistory().getRuns().first().getTestModule("org", "org.Ignored");
		assertThat(ignored.getIsIgnored()).isTrue();
		assertThat(ignored.getNoTestCases()).isZero();
	}

	@Test
	void moduleEqualityAndPackageCounters() {
		TestModule a = module("p.M");
		TestModule copy = module("p.M");
		assertThat(a).isEqualTo(a).isEqualTo(copy).isNotEqualTo(module("p.Other")).isNotEqualTo("p.M");
		assertThat(copy).as("symmetric").isEqualTo(a);
		assertThat(a).hasSameHashCodeAs(copy);
		assertThat(a.equals(null)).isFalse();
		a.calcStats();
		copy.calcStats();
		assertThat(a).as("still equal after stats").isEqualTo(copy);
		assertThat(new TestPackage().getNoTestPackagesRec()).isZero();
	}

	private static TestModule module(String name) {
		TestModule m = new TestModule();
		m.setName(name);
		m.setDate("2026-04-27T11:00:25");
		m.setExecutionTime("1");
		return m;
	}
}

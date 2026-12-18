package io.github.icherg.inspectsql.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class AutomaticReportingTest {
    private static final String URL = "jdbc:inspectsql:h2:mem:automatic_reporting";
    private static final JsonMapper JSON = new JsonMapper();

    @TempDir Path directory;

    @Test
    void optInUrlAlonePublishesOneFinalTextReport() throws Exception {
        var output = launch(URL, "shutdown");
        assertEquals(1, output.stdout().lines().filter(line -> line.startsWith("InspectSQL |")).count());
        assertTrue(output.stdout().contains("processed=3"));
        assertTrue(output.stdout().contains("retained=2"));
        assertTrue(output.stderr().isEmpty(), output.stderr());
        assertPrivateValuesAbsent(output.stdout());
    }

    @Test
    void analyzerStartupFailureUsesTheNativeConnectionWithoutStartingObservation() throws Exception {
        var classpath = Arrays.stream(System.getProperty("surefire.test.class.path").split(Pattern.quote(File.pathSeparator)))
            .filter(entry -> !Path.of(entry).getFileName().toString().startsWith("sqm-parser-ansi-"))
            .collect(Collectors.joining(File.pathSeparator));
        var output = launchWithClasspath(classpath, URL, "missing-analyzer");
        assertTrue(output.stdout().isEmpty(), output.stdout());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        var diagnostics = Files.readAllLines(directory.resolve("diagnostics.log"));
        assertEquals(2, diagnostics.size(), diagnostics.toString());
        for (var diagnostic : diagnostics) {
            assertTrue(diagnostic.contains("source=h2"), diagnostic);
            assertTrue(diagnostic.contains("Could not initialize the query analyzer"), diagnostic);
            assertTrue(diagnostic.contains("exception=java.lang.NoClassDefFoundError"), diagnostic);
        }
    }

    @Test
    void jdbcReadsObservationLimitsFromDeploymentProperties() throws Exception {
        var output = launch(URL, "observation-limits", "report.format=json", "observation.max-query-groups=1", "observation.max-sql-characters=60");
        var source = source(output.stdout());
        assertEquals(1, source.path("catalog").size());
        assertEquals(4, source.path("coverage").path("delivery").path("processed").asInt());
        assertEquals(1, source.path("coverage").path("overflow").asInt());
        assertEquals(1, source.path("coverage").path("unavailableStatistics").path("SQL_TOO_LARGE").path("invocations").path("count").asInt());
        assertPrivateValuesAbsent(output.stdout());
    }

    @Test
    void invalidObservationSettingsUseDefaultsAndDiscloseTheSetting() throws Exception {
        var output = launch(URL, "shutdown", "report.format=json", "observation.queue-capacity=private_limit_marker");
        assertEquals(2, source(output.stdout()).path("catalog").size());
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        assertTrue(diagnostics.contains("INVALID_OBSERVATION_CONFIGURATION"), diagnostics);
        assertTrue(diagnostics.contains("inspectsql.observation.queue-capacity"), diagnostics);
        assertFalse(diagnostics.contains("private_limit_marker"), diagnostics);
    }

    @Test
    void invalidDiagnosticsPathKeepsObservationAndConfiguredReportingEnabled() throws Exception {
        var output = launch(URL, "invalid-diagnostics-path", "report.destination=stderr", "report.format=json");
        assertTrue(output.stdout().isEmpty(), output.stdout());
        assertEquals(3, source(output.stderr()).path("coverage").path("delivery").path("processed").asInt());
        var diagnostics = Files.readString(directory.resolve("inspectsql-diagnostics.log"));
        assertTrue(diagnostics.contains("WARN INVALID_DIAGNOSTICS_FILE"), diagnostics);
        assertTrue(diagnostics.contains("message=\"inspectsql.diagnostics.file must be a valid filesystem path\""), diagnostics);
        assertTrue(diagnostics.contains("exception=java.nio.file.InvalidPathException"), diagnostics);
        assertFalse(diagnostics.contains("private_diagnostics_marker"), diagnostics);
    }

    @Test
    void unreadableSystemPropertiesUseDefaultObservationAndReportingSettings() throws Exception {
        var output = launch(URL, "unreadable-properties", "report.enabled=false");
        assertTrue(output.stdout().startsWith("InspectSQL |"), output.stdout());
        assertTrue(output.stdout().contains("processed=3"), output.stdout());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        var diagnostics = Files.readString(directory.resolve("inspectsql-diagnostics.log"));
        assertTrue(diagnostics.contains("WARN CONFIGURATION_READ_FAILED"), diagnostics);
        assertTrue(diagnostics.contains("message=\"Could not read InspectSQL JVM system properties\""), diagnostics);
        assertTrue(diagnostics.contains("exception=java.lang.SecurityException"), diagnostics);
        assertFalse(diagnostics.contains("private_property_reader_marker"), diagnostics);
    }

    @Test
    void writesJsonToStderrAndLeavesTheStreamOpenAfterDeregistration() throws Exception {
        var output = launch(URL, "deregister", "report.destination=stderr", "report.format=json", "report.pattern-limit=1");
        assertTrue(output.stdout().isEmpty(), output.stdout());
        var lines = output.stderr().lines().toList();
        assertEquals(2, lines.size());
        assertEquals("stderr still works", lines.getLast());
        assertPrivateValuesAbsent(lines.getFirst());
        var source = source(lines.getFirst());
        assertEquals("h2", source.path("sourceId").asText());
        assertEquals(1, source.path("omittedPatterns").asInt());
        assertEquals(1, source.path("catalog").size());
        var id = source.path("catalog").get(0).path("patternId").asText();
        assertEquals(id, source.path("statistics").get(0).path("patternId").asText());
        for (var event : source.path("events")) {
            assertTrue(event.path("patternId").isNull() || id.equals(event.path("patternId").asText()));
        }
    }

    @Test
    void publishesPeriodicAndFinalSnapshotsToTheSameFile() throws Exception {
        var report = directory.resolve("periodic.json");
        var output = launch(URL, "periodic", "report.destination=file", "report.file=" + report,
            "report.format=json", "report.interval=PT0.05S");
        assertEquals("periodic report observed", output.stdout().strip());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        assertEquals(4, source(Files.readString(report)).path("coverage").path("delivery").path("processed").asInt());
    }

    @Test
    void keepsCompletedWindowsEvenWhenTheirEventsAreEvicted() throws Exception {
        var base = directory.resolve("history.json");
        var output = launch(URL, "rotate", "report.destination=file", "report.file=" + base, "report.format=json",
            "report.file-window=PT0.6S", "report.on-close=false", "events.capacity=1");
        assertEquals("closed windows preserved", output.stdout().strip());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        assertFalse(Files.exists(base));

        var first = source(Files.readString(awaitWindowReport(base, 3)));
        var later = source(Files.readString(awaitWindowReport(base, 4)));
        assertEquals(first.path("runtimeId"), later.path("runtimeId"));
        var firstEvent = first.path("events").get(0);
        assertEquals("UNSUPPORTED_SQL", firstEvent.path("analysisUnavailable").asText());
        assertEquals("22018", later.path("events").get(0).path("sqlState").asText());
        assertTrue(later.path("coverage").path("evictedEvents").asInt() > first.path("coverage").path("evictedEvents").asInt());
    }

    @Test
    void refreshesOneFilePerWindowAndKeepsItAcrossRestarts() throws Exception {
        var base = directory.resolve("history.json");
        var output = launch(URL, "periodic-window", "report.destination=file", "report.file=" + base, "report.format=json",
            "report.file-window=PT1H", "report.interval=PT0.05S");
        assertEquals("active window refreshed", output.stdout().strip());
        var active = awaitWindowReport(base, 4);
        assertEquals(List.of(active), windowReports(base));
        var previous = Files.readString(active);

        launch(URL, "shutdown", "report.destination=file", "report.file=" + base,
            "report.format=json", "report.file-window=PT1H");
        var next = awaitWindowReport(base, 3);
        assertNotEquals(active, next);
        assertNotEquals(source(previous).path("runtimeId"), source(Files.readString(next)).path("runtimeId"));
        assertEquals(previous, Files.readString(active));
        assertEquals(2, windowReports(base).size());
    }

    @Test
    void publishesSelfContainedHtmlOnClose() throws Exception {
        var report = directory.resolve("report.html");
        Files.writeString(report, "old report");
        var output = launch(URL, "shutdown", "report.destination=file", "report.file=" + report, "report.format=html");
        assertTrue(output.stdout().isEmpty(), output.stdout());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        var html = Files.readString(report);
        assertTrue(html.contains("id=\"pattern-search\""));
        assertTrue(html.contains("Recent notable events"));
        assertTrue(html.contains("22018"));
        assertFalse(html.contains("old report"));
        assertPrivateValuesAbsent(html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "html"})
    void correlatesLogsWithReportsWhileCappingRepeatedFailures(String format) throws Exception {
        var file = directory.resolve("report." + format);
        var output = launch(URL, "notable-events", "report.destination=file", "report.file=" + file,
            "report.format=" + format, "events.capacity=1", "events.slow-threshold=PT1H",
            "events.log.enabled=true", "events.log.max-per-minute=2");
        var logs = output.stdout();
        assertTrue(output.stderr().isEmpty(), output.stderr());
        var lines = logs.lines().filter(line -> line.contains("event=execution_failure")).toList();
        assertEquals(2, lines.size(), logs);
        assertTrue(lines.getFirst().contains("source=h2"), logs);
        assertTrue(lines.getFirst().contains("elapsedNanos="), logs);
        assertTrue(lines.getFirst().endsWith("sqlState=22018"), logs);
        assertTrue(lines.getLast().contains("reason=UNSUPPORTED_SQL"), logs);
        assertFalse(lines.getLast().contains("query="), logs);
        assertPrivateValuesAbsent(logs);
        assertFalse(logs.contains("SELECT"), logs);
        String id = lines.getFirst().split(" query=")[1].split(" ")[0];
        String runtime = lines.getFirst().split(" runtime=")[1].split(" ")[0];

        var report = Files.readString(file);
        if ("json".equals(format)) {
            var sources = JSON.readTree(report).path("sources");
            var h2 = sources.get(0);
            var alias = sources.get(1);
            assertEquals(runtime, h2.path("runtimeId").asText());
            assertEquals(runtime, alias.path("runtimeId").asText());
            assertEquals("h2alias", alias.path("sourceId").asText());
            var coverage = h2.path("coverage");
            assertEquals(6, coverage.path("delivery").path("processed").asInt());
            assertEquals(4, coverage.path("evictedEvents").asInt());
            assertEquals(3, coverage.path("suppressedEventLogs").asInt());
            assertEquals(1, alias.path("coverage").path("suppressedEventLogs").asInt());
            assertEquals(1, alias.path("events").size());
            assertEquals(1, h2.path("events").size());
            assertEquals(id, h2.path("events").get(0).path("patternId").asText());
            var catalog = h2.path("catalog");
            assertTrue(catalog.valueStream().anyMatch(pattern -> id.equals(pattern.path("patternId").asText()) &&
                pattern.path("sql").asText().contains("CAST")));
            var failures = h2.path("statistics").valueStream()
                .filter(pattern -> id.equals(pattern.path("patternId").asText())).findFirst().orElseThrow();
            assertEquals(4, failures.path("execution").path("invocations").path("failures").asInt());
        } else {
            assertTrue(report.contains("id=\"source-" + runtime + ":h2:" + id + "\""));
            assertTrue(report.contains("Suppressed notable-event logs</dt><dd>3</dd>"));
        }
        assertPrivateValuesAbsent(report);
    }

    @Test
    void enablesLogsIndependentlyOfAutomaticReports() throws Exception {
        var output = launch(URL, "shutdown", "report.enabled=false", "events.log.enabled=true",
            "events.slow-threshold=PT0.000000001S");
        assertEquals(1, output.stdout().lines().filter(line -> line.contains("event=slow_execution")).count());
        assertEquals(2, output.stdout().lines().filter(line -> line.contains("event=execution_failure")).count());
        assertFalse(output.stdout().contains("InspectSQL |"), output.stdout());
    }

    @Test
    void invalidLogSettingsLeaveEventRetentionActive() throws Exception {
        var output = launch(URL, "shutdown", "report.format=json", "events.capacity=1", "events.slow-threshold=PT1H",
            "events.log.enabled=true", "events.log.max-per-minute=private_setting");
        var report = source(output.stdout());
        assertEquals(1, report.path("events").size());
        assertEquals(1, report.path("coverage").path("evictedEvents").asInt());
        assertEquals(0, report.path("coverage").path("suppressedEventLogs").asInt());
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        assertTrue(diagnostics.contains("WARN INVALID_EVENT_CONFIGURATION"), diagnostics);
        assertTrue(diagnostics.contains("message=\"inspectsql.events.log.max-per-minute must be an integer from 1 to "), diagnostics);
        assertFalse(diagnostics.contains("private_setting"), diagnostics);
    }

    @ParameterizedTest
    @CsvSource({"4, OMITTED_SIZE_LIMIT", "0, AVAILABLE"})
    void respectsTheConfiguredSqlDisplayLimit(int limit, String status) throws Exception {
        var output = launch(URL, "shutdown", "report.format=json", "report.max-sql-characters=" + limit);
        var catalog = source(output.stdout()).path("catalog");
        assertFalse(catalog.isEmpty());
        for (var pattern : catalog) {
            assertEquals(status, pattern.path("sqlStatus").asText());
        }
        assertPrivateValuesAbsent(output.stdout());
    }

    @Test
    void invalidEventSettingsUseTheDefaultLimitsAndKeepReporting() throws Exception {
        var output = launch(URL, "shutdown", "report.format=json", "events.capacity=1", "events.slow-threshold=PT0S",
            "events.log.enabled=private_flag");
        var report = source(output.stdout());
        var coverage = report.path("coverage");
        assertEquals(3, coverage.path("delivery").path("processed").asInt());
        assertEquals(0, coverage.path("evictedEvents").asInt());
        int failures = 0;
        for (var event : report.path("events")) {
            if (event.path("failed").asBoolean()) {
                failures++;
            }
            assertEquals(event.path("elapsedNanos").asLong() >= Duration.ofSeconds(1).toNanos(), event.path("slow").asBoolean());
        }
        assertEquals(2, failures);
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        assertEquals(2, diagnostics.lines().filter(line -> line.contains("WARN INVALID_EVENT_CONFIGURATION")).count(), diagnostics);
        assertTrue(diagnostics.contains("message=\"inspectsql.events.slow-threshold must be a positive ISO-8601 duration"), diagnostics);
        assertTrue(diagnostics.contains("message=\"inspectsql.events.log.enabled must be true or false\""), diagnostics);
        assertFalse(diagnostics.contains("private_flag"), diagnostics);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "inspectsql.structure,inspectsql.structure")
    void jdbcReportUsesConfiguredBuiltInRules(String selection) throws Exception {
        var settings = new ArrayList<>(List.of("report.format=json",
            "inspectors.inspectsql.structure.wildcardProjection=false",
            "inspectors.inspectsql.structure.rowMultiplication=invalid_private_value",
            "inspectors.inspectsql.structure.inListThreshold=1"));
        if (selection != null) {
            settings.add("inspectors=" + selection);
        }
        var output = launch(URL, "structural-rules", settings.toArray(String[]::new));
        var report = source(output.stdout());
        assertEquals("h2", report.path("sourceId").asText());
        var findings = report.path("statistics").get(0).path("execution").path("inspectionStatistics").path("results");
        boolean enabled = !"".equals(selection);
        if (enabled) {
            assertEquals(2, findings.size());
            assertEquals("ROW_MULTIPLICATION", findings.get(0).path("inspection").path("result").path("code").asText());
            var inListFinding = findings.get(1).path("inspection").path("result");
            assertEquals("LARGE_IN_LIST", inListFinding.path("code").asText());
            assertEquals(JSON.readTree("{\"entries\":2,\"threshold\":1,\"negated\":false}"), inListFinding.path("evidence"));
        } else {
            assertTrue(findings.isEmpty());
        }
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        assertEquals(enabled, diagnostics.contains("WARN INVALID_INSPECTOR_CONFIGURATION"), diagnostics);
        assertEquals(enabled, diagnostics.contains("message=\"inspectsql.inspectors.inspectsql.structure.rowMultiplication must be true or false\""), diagnostics);
        assertFalse(diagnostics.contains("invalid_private_value"), diagnostics);
    }

    @Test
    void disabledAndInvalidReportingLeaveObservationEnabled() throws Exception {
        var disabled = launch(URL, "check-observation", "report.enabled=false", "report.format=ignored_when_disabled");
        assertEquals("observed 3 calls", disabled.stdout().strip());
        assertTrue(disabled.stderr().isEmpty(), disabled.stderr());
        var path = directory.resolve("diagnostics.log");
        assertFalse(Files.readString(path).contains("INVALID_REPORT_CONFIGURATION"));
        var invalid = launch(URL, "check-observation", "report.format=private_setting_value");
        assertEquals("observed 3 calls", invalid.stdout().strip());
        assertTrue(invalid.stderr().isEmpty(), invalid.stderr());
        var diagnostics = Files.readString(path);
        assertTrue(diagnostics.contains("INVALID_REPORT_CONFIGURATION"));
        assertTrue(diagnostics.contains("message=\"inspectsql.report.format must be one of text, html, or json\""));
        assertFalse(diagnostics.contains("private_setting_value"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        stdout | enabled            | private_setting_value | must be true or false
        stdout | on-close           | private_setting_value | must be true or false
        stdout | destination        | private_setting_value | must be one of stdout, stderr, or file
        stdout | format             | html                  | requires inspectsql.report.destination=file when set to html
        file   | file               | ''                    | must name a report file when inspectsql.report.destination=file
        stdout | interval           | private_setting_value | must be a positive ISO-8601 duration
        stdout | file-window        | PT0S                  | must be a positive ISO-8601 duration
        stdout | file-window        | PT1H                  | requires inspectsql.report.destination=file
        stdout | pattern-limit      | 0                     | must be an integer from 1 to 2147483647
        stdout | max-sql-characters | -1                    | must be an integer from 0 to 2147483647
        stdout | max-sql-characters | private_setting_value | must be an integer from 0 to 2147483647
        """)
    void logsTheInvalidPropertyAndItsRequirement(String destination, String property, String value, String requirement)
        throws IOException {
        var properties = new HashMap<String, String>();
        properties.put("inspectsql.report.destination", destination);
        properties.put("inspectsql.report." + property, value);
        var path = directory.resolve("validation.log");
        var runtimeId = UUID.randomUUID();
        var log = new ObservationLog(runtimeId, null, path);
        try {
            assertNull(RuntimeReporter.start(Configuration.of(properties), List::of, log, runtimeId));
        } finally {
            log.close(Duration.ofSeconds(2));
        }

        var message = Files.readString(path);
        assertTrue(message.contains("WARN INVALID_REPORT_CONFIGURATION runtime=" + runtimeId), message);
        assertTrue(message.contains("message=\"inspectsql.report." + property + " " + requirement), message);
        assertFalse(message.contains("private_setting_value"), message);
    }

    @Test
    void nativeUrlAndDisabledFinalTriggerProduceNoReport() throws Exception {
        var nativeOutput = launch("jdbc:h2:mem:automatic_reporting", "shutdown");
        assertTrue(nativeOutput.stdout().isEmpty(), nativeOutput.stdout());
        assertTrue(nativeOutput.stderr().isEmpty(), nativeOutput.stderr());
        var report = directory.resolve("absent.json");
        var observed = launch(URL, "check-observation", "report.on-close=false", "report.destination=file",
            "report.file=" + report, "report.format=json");
        assertEquals("observed 3 calls", observed.stdout().strip());
        assertFalse(Files.exists(report));
    }

    @Test
    void failedReplacementPreservesTheDestinationAndDisclosesFailure() throws Exception {
        var report = Files.createDirectory(directory.resolve("report.html"));
        var existing = Files.writeString(report.resolve("existing-report.html"), "previous report");
        launch(URL, "shutdown", "report.destination=file", "report.file=" + report, "report.format=html");
        assertEquals("previous report", Files.readString(existing));
        try (var files = Files.list(directory)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".inspectsql-")));
        }
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        assertTrue(diagnostics.contains("REPORT_FAILED"), diagnostics);
        assertTrue(diagnostics.contains("message=\"Could not publish the report file\""), diagnostics);
        assertTrue(diagnostics.contains("exception=java.nio.file."), diagnostics);
    }

    @Test
    void failedWriteKeepsTheLastCompleteReport() throws IOException {
        var destination = Files.writeString(directory.resolve("report.json"), "previous report");
        assertThrows(IOException.class, () -> RuntimeReporter.replaceFile(destination, (output, reports) -> {
            output.write("partial report".getBytes(StandardCharsets.UTF_8));
            throw new IOException("report write failed");
        }));
        assertEquals("previous report", Files.readString(destination));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(destination), files.toList());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"slow-report", "failing-report"})
    void periodicOutputProblemsLeaveJdbcAndObservationRunning(String mode) throws Exception {
        var output = launch(URL, mode, "report.interval=PT0.03S", "observation.shutdown-timeout=PT1S");
        assertEquals("JDBC calls still work", output.stdout().strip());
        assertTrue(output.stderr().isEmpty(), output.stderr());
        var diagnostics = Files.readString(directory.resolve("diagnostics.log"));
        if ("slow-report".equals(mode)) {
            assertTrue(diagnostics.contains("REPORT_SHUTDOWN_TIMEOUT"), diagnostics);
        } else {
            assertTrue(diagnostics.contains("Could not write the report to stdout"), diagnostics);
        }
        assertFalse(diagnostics.contains("private_stream_error"), diagnostics);
    }

    private Output launch(String url, String mode, String... settings) throws Exception {
        return launchWithClasspath(System.getProperty("surefire.test.class.path"), url, mode, settings);
    }

    private Output launchWithClasspath(String classpath, String url, String mode, String... settings) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var args = new ArrayList<>(List.of(java, "-Dinspectsql.diagnostics.file=" + directory.resolve("diagnostics.log")));
        for (var setting : settings) {
            args.add("-Dinspectsql." + setting);
        }
        args.addAll(List.of("-cp", classpath, Workload.class.getName(), url, mode));
        var stdout = directory.resolve("stdout.txt");
        var stderr = directory.resolve("stderr.txt");
        var process = new ProcessBuilder(args).directory(directory.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Workload did not finish");
        }
        var output = new Output(Files.readString(stdout), Files.readString(stderr));
        assertEquals(0, process.exitValue(), output.stdout() + output.stderr());
        return output;
    }

    private static JsonNode source(String text) throws IOException {
        return JSON.readTree(text).path("sources").get(0);
    }

    private static List<Path> windowReports(Path base) throws IOException {
        try (var paths = Files.list(base.getParent())) {
            return paths.filter(path -> {
                var name = path.getFileName().toString();
                return name.startsWith("history-") && name.endsWith(".json");
            }).sorted().toList();
        }
    }

    private static Path awaitWindowReport(Path base, int expectedProcessed) throws IOException, InterruptedException {
        long start = System.nanoTime();
        do {
            for (var path : windowReports(base)) {
                var report = source(Files.readString(path));
                if (report.path("coverage").path("delivery").path("processed").asInt() == expectedProcessed) {
                    return path;
                }
            }
            Thread.sleep(25);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        throw new IllegalStateException("Missing report window with " + expectedProcessed + " processed observations");
    }

    private static void assertPrivateValuesAbsent(String report) {
        for (var marker : List.of("unique_literal_marker", "unique_comment_marker", "unique_bind_marker", "unique_parser_marker")) {
            assertFalse(report.contains(marker), marker);
        }
    }

    private record Output(String stdout, String stderr) {
    }

    public static class Workload {
        public static void main(String[] args) throws Exception {
            switch (args[1]) {
                case "invalid-diagnostics-path" ->
                    System.setProperty("inspectsql.diagnostics.file", "private_diagnostics_marker\0");
                case "unreadable-properties" -> {
                    var properties = new Properties() {
                        @Override
                        public String getProperty(String key) {
                            if ("inspectsql.report.enabled".equals(key)) {
                                throw new SecurityException("private_property_reader_marker");
                            }
                            return super.getProperty(key);
                        }
                    };
                    properties.putAll(System.getProperties());
                    System.setProperties(properties);
                }
                default -> { }
            }
            var url = args[0];
            if ("missing-analyzer".equals(args[1])) {
                var driver = (InspectSqlDriver) DriverManager.getDriver(url);
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (var connection = DriverManager.getConnection(url);
                         var statement = connection.createStatement();
                         var rows = statement.executeQuery("SELECT 42")) {
                        assertInstanceOf(org.h2.jdbc.JdbcConnection.class, connection);
                        assertTrue(rows.next());
                        assertEquals(42, rows.getInt(1));
                    }
                    assertTrue(driver.snapshots().isEmpty());
                }
                return;
            }
            if ("slow-report".equals(args[1]) || "failing-report".equals(args[1])) {
                exerciseJdbcWithReportSink(url, "slow-report".equals(args[1]));
                return;
            }
            if ("structural-rules".equals(args[1])) {
                try (var connection = DriverManager.getConnection(url);
                     var statement = connection.createStatement()) {
                    statement.executeUpdate("CREATE TABLE orders (id INT)");
                    try (var rows = statement.executeQuery("SELECT a.* FROM orders a CROSS JOIN orders b WHERE a.id IN (1, 2)")) {
                        assertFalse(rows.next());
                    }
                }
                return;
            }
            try (var connection = DriverManager.getConnection(url);
                 var statement = connection.createStatement();
                 var query = connection.prepareStatement("SELECT CAST(? AS INTEGER) AS result")) {
                statement.executeQuery("SELECT 'unique_literal_marker' AS example /* unique_comment_marker */").close();
                query.setString(1, "unique_bind_marker");
                expectFailure(query::executeQuery);
                expectFailure(() -> statement.executeQuery("NOT SQL unique_parser_marker"));
                switch (args[1]) {
                    case "observation-limits" -> statement.executeQuery("SELECT 99 AS extra").close();
                    case "notable-events" -> {
                        for (int i = 0; i < 3; i++) {
                            expectFailure(query::executeQuery);
                        }
                        var driver = (InspectSqlDriver) DriverManager.getDriver(url);
                        InspectSqlDriverTest.awaitSnapshots(driver, 6);
                        DriverManager.registerDriver(new org.h2.Driver() {
                            @Override
                            public java.sql.Connection connect(String nativeUrl, Properties info) throws SQLException {
                                if (nativeUrl.startsWith("jdbc:h2alias:")) {
                                    return super.connect("jdbc:h2:" + nativeUrl.substring("jdbc:h2alias:".length()), info);
                                }
                                return null;
                            }
                        });
                        try (var second = DriverManager.getConnection("jdbc:inspectsql:h2alias:mem:second");
                             var secondQuery = second.prepareStatement("SELECT CAST(? AS INTEGER) AS result")) {
                            secondQuery.setString(1, "unique_bind_marker");
                            expectFailure(secondQuery::executeQuery);
                        }
                    }
                    case "deregister" -> {
                        DriverManager.deregisterDriver(DriverManager.getDriver(url));
                        System.err.println("stderr still works");
                    }
                    case "check-observation" -> {
                        var driver = (InspectSqlDriver) DriverManager.getDriver(url);
                        var snapshot = InspectSqlDriverTest.awaitSnapshots(driver, 3).getFirst();
                        System.out.println("observed " + snapshot.delivery().processed() + " calls");
                    }
                    case "periodic" -> {
                        var report = Path.of(System.getProperty("inspectsql.report.file"));
                        long started = System.nanoTime();
                        while (!Files.exists(report) && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5)) {
                            Thread.sleep(10);
                        }
                        if (source(Files.readString(report)).path("coverage").path("delivery").path("processed").asInt() > 3) {
                            throw new IllegalStateException("Unexpected periodic snapshot");
                        }
                        System.out.println("periodic report observed");
                        statement.executeQuery("SELECT 99").close();
                    }
                    case "rotate" -> {
                        var base = Path.of(System.getProperty("inspectsql.report.file"));
                        var first = awaitWindowReport(base, 3);
                        var previous = Files.readString(first);
                        expectFailure(query::executeQuery);
                        var later = awaitWindowReport(base, 4);
                        if (first.equals(later) || !previous.equals(Files.readString(first))) {
                            throw new IllegalStateException("A completed report window was replaced");
                        }
                        System.out.println("closed windows preserved");
                    }
                    case "periodic-window" -> {
                        var base = Path.of(System.getProperty("inspectsql.report.file"));
                        var active = awaitWindowReport(base, 3);
                        statement.executeQuery("SELECT 99").close();
                        if (!active.equals(awaitWindowReport(base, 4))) {
                            throw new IllegalStateException("The active report window was not refreshed");
                        }
                        System.out.println("active window refreshed");
                    }
                    default -> { }
                }
            }
        }

        private static void exerciseJdbcWithReportSink(String url, boolean slow) throws Exception {
            var reporting = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var stdout = System.out;
            try (var stream = new PrintStream(new OutputStream() {
                @Override
                public void write(int ignored) throws IOException {
                    reporting.countDown();
                    if (!slow) {
                        throw new IOException("private_stream_error");
                    }
                    boolean interrupted = false;
                    while (release.getCount() > 0) {
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            })) {
                System.setOut(stream);
                try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
                    statement.executeQuery("SELECT 41").close();
                    assertTrue(reporting.await(5, TimeUnit.SECONDS));
                    try (var rows = statement.executeQuery("SELECT 42")) {
                        assertTrue(rows.next());
                        assertEquals(42, rows.getInt(1));
                    }
                    expectFailure(() -> statement.executeQuery("SELECT CAST('bad value' AS INTEGER)"));
                    var driver = (InspectSqlDriver) DriverManager.getDriver(url);
                    var snapshot = InspectSqlDriverTest.awaitSnapshots(driver, 3).getFirst();
                    assertEquals(3, snapshot.delivery().processed());
                    assertEquals(1, snapshot.statistics().values().stream().mapToLong(QuerySnapshot.ExecutionStatistics::failures).sum());

                    assertTimeout(Duration.ofSeconds(3), () -> DriverManager.deregisterDriver(driver));
                    DriverManager.deregisterDriver(driver);
                    assertFalse(connection.isClosed());
                    try (var rows = statement.executeQuery("SELECT 43")) {
                        assertTrue(rows.next());
                        assertEquals(43, rows.getInt(1));
                    }
                } finally {
                    release.countDown();
                    System.setOut(stdout);
                }
            }
            System.out.println("JDBC calls still work");
        }

        private static void expectFailure(Query execution) {
            try (var ignored = execution.execute()) {
                throw new IllegalStateException("Expected JDBC to reject the query");
            } catch (SQLException expected) {
                // The report should only include safe error metadata.
            }
        }

        @FunctionalInterface
        private interface Query {
            java.sql.ResultSet execute() throws SQLException;
        }
    }
}

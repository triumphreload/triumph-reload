package com.triumphinteractive.reload.verification.proof;

import com.triumphinteractive.reload.verification.PublicationPrivacyFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ComparisonMeasurementsTest {
    @TempDir
    Path directory;

    @Test
    void comparisonChecksForStagedUntrackedAndModifiedSourcesButAllowsReports() throws Exception {
        git("init", "--quiet");
        final Path source = Files.writeString(directory.resolve("Example.groovy"), "class Example {}");
        git("add", "Example.groovy");
        git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgSign=false",
            "commit", "--quiet", "-m", "fixture");
        final String head = ScaleComparisonProofTest.cleanHead(directory);
        Files.writeString(Files.createDirectories(directory.resolve("verification/results")).resolve("slice.csv"), "run");
        assertEquals(head, ScaleComparisonProofTest.cleanHead(directory));
        final Path extra = Files.writeString(directory.resolve("Added.groovy"), "class Added {}");
        assertThrows(java.io.IOException.class, () -> ScaleComparisonProofTest.cleanHead(directory));
        Files.delete(extra);
        Files.writeString(source, "class Example { String name }");
        assertThrows(java.io.IOException.class, () -> ScaleComparisonProofTest.cleanHead(directory));
        git("add", "Example.groovy");
        assertThrows(java.io.IOException.class, () -> ScaleComparisonProofTest.cleanHead(directory));
    }

    private void git(final String... args) throws Exception {
        final var command = new java.util.ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        assertEquals(0, new ProcessBuilder(command).directory(directory.toFile()).inheritIO().start().waitFor());
    }

    @Test
    void usesNearestRankRatherThanAveragingEvenSamplesAndExcludesMissingValues() {
        final List<Double> values = Arrays.asList(40.0, null, 10.0, 30.0, 20.0);
        assertEquals(20.0, ComparisonMeasurements.nearestRank(values, 0.5));
        assertEquals(40.0, ComparisonMeasurements.nearestRank(values, 1));
        assertEquals("10.000/20.000/40.000 (n=4)", ComparisonMeasurements.distribution(values));
        assertNull(ComparisonMeasurements.nearestRank(List.of(), 0.5));
        assertEquals("", ComparisonMeasurements.distribution(Arrays.asList(null, null)));
        assertThrows(IllegalArgumentException.class, () -> ComparisonMeasurements.nearestRank(values, 0));
    }

    @Test
    void negativeOutcomesHaveNoVisibilityOrTotalLatencyButKeepTheirObservationWindow() {
        final var rejected = ComparisonMeasurements.timings(false, 12.0, null, 15004, 15004,
            2.0, null, "jdwp-rejected");
        assertNull(rejected.visibleMillis());
        assertNull(rejected.totalMillis());
        assertEquals(15004.0, rejected.observationMillis());
        assertEquals("12.000,,,,15004.000,2.000,,\"jdwp-rejected\"", ComparisonMeasurements.timingCsv(rejected));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-add-action", "rejected:classes=A:message"));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "bootstrap-init", "redefined:A"));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "i18n", "stale:scale-v1"));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-body", "compile-timeout"));
        assertEquals("run-failed", ComparisonMeasurements.outcome(false, "controller-body", "did-not-start:timeout"));
    }

    @Test
    void successfulEndToEndLatencyDoesNotSumOverlappingPhases() {
        final var applied = ComparisonMeasurements.timings(true, 100.0, 30.0, 80, 110,
            null, null, "spring-startup-log-excludes-detection");
        assertEquals(80.0, applied.visibleMillis());
        assertEquals(80.0, applied.totalMillis());
        assertEquals("applied", ComparisonMeasurements.outcome(true, "i18n", ""));
    }

    @Test
    void readsOnlyAvailableEngineAndRestartTelemetry() {
        final String log = "[triumph] tier=CONTEXT_REBUILD applied=true in 1200ms "
            + "Replacement context is active. compiled 2 of 100 sources in 300ms";
        assertEquals(1200.0, ComparisonMeasurements.engineMillis(log));
        assertEquals(300.0, ComparisonMeasurements.compileMillis(log));
        assertNull(ComparisonMeasurements.compileMillis("[triumph] tier=IN_PLACE applied=true in 20ms"));
        assertNull(ComparisonMeasurements.engineMillis("[triumph] tier=REJECTED applied=false in 20ms"));
        assertEquals(1250.0, ComparisonMeasurements.duration("Started Application in 1.25 seconds",
            "Started \\S+ in ([0-9.]+) seconds", 1000));
    }

    @Test
    void nativeTelemetryKeepsRecompileEvidenceWithoutInventingPhaseDurations() {
        final String log = "File C:\\Users\\alice\\project\\CustomerController.groovy changed, recompiling...\n"
            + "2026-10-21T12:00:01 INFO Replacing bean definition\n";
        final String detail = ComparisonMeasurements.nativeDetail(log);
        assertTrue(detail.startsWith("grails-native-recompile-observed;"));
        assertTrue(!detail.contains("alice"), detail);
        assertNull(ComparisonMeasurements.compileMillis(detail));
        assertNull(ComparisonMeasurements.applyMillis(detail));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-body", detail));
        assertEquals("applied", ComparisonMeasurements.outcome(true, "controller-body", detail));
        assertEquals("grails-native-no-recompile-log", ComparisonMeasurements.nativeDetail("Started Application in 1.2 seconds"));
        final String failed = ComparisonMeasurements.nativeDetail(log + "ERROR Compilation Error: unexpected token\n");
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-body", failed));
    }

    @Test
    void nativeModeNeverUsesTheHarnessCompilerAndRejectsOtherReloadMechanisms() {
        for (final var mode : ScaleComparisonProofTest.Mode.values()) {
            assertEquals(mode == ScaleComparisonProofTest.Mode.HOTSWAP || mode == ScaleComparisonProofTest.Mode.DEVTOOLS,
                mode.externalCompiler());
            assertEquals(mode == ScaleComparisonProofTest.Mode.GRAILS_NATIVE
                || mode == ScaleComparisonProofTest.Mode.DEVTOOLS_BOOTRUN ? "enabled" : "disabled", mode.nativeReload());
        }
        ComparisonApplication.verifyNativeIsolation(List.of("-Dgrails.env=development"), false);
        for (final String agent : List.of("-javaagent:triumph.jar", "-agentlib:jdwp=transport=dt_socket",
            "-agentpath:other.dll", "-Xrunjdwp:transport=dt_socket")) {
            assertThrows(IllegalStateException.class, () -> ComparisonApplication.verifyNativeIsolation(List.of(agent), false));
        }
        assertThrows(IllegalStateException.class, () -> ComparisonApplication.verifyNativeIsolation(List.of(), true));
    }

    @Test
    void scopeAndLaunchEvidenceCannotSilentlyFallBack() {
        final var nativeMode = ScaleComparisonProofTest.Mode.GRAILS_NATIVE;
        assertEquals(directory.resolve("samples/grails-scale"), ScaleComparisonProofTest.workingDirectory(nativeMode, directory));
        ScaleComparisonProofTest.requireIncrementalScope("i18n", "resource-copied", "0/160");
        ScaleComparisonProofTest.requireIncrementalScope("gradle", "compiled", "");
        for (final String id : List.of("gorm-service-add-finder", "domain-add-property", "domain-association",
            "controller-body", "command-constraint", "bootstrap-init")) {
            ScaleComparisonProofTest.requireIncrementalScope(id, "compiled", "3/160");
            assertThrows(IllegalStateException.class, () -> ScaleComparisonProofTest.requireIncrementalScope(id, "compiled", "160/160"));
            assertThrows(IllegalStateException.class, () -> ScaleComparisonProofTest.requireIncrementalScope(id, "compiled", "0/160"));
        }
    }

    @Test
    void reportsFiveModesInDefaultOrderWithPerModeNativeState() throws Exception {
        final var rows = new java.util.ArrayList<ScaleComparisonProofTest.Row>();
        for (final var mode : ScaleComparisonProofTest.Mode.values()) {
            final var row = new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
                ComparisonVisibility.empty().poll(125_000_000, true).poll(60_125_000_000L, true),
                true, false, 125, "", 1);
            if (mode == ScaleComparisonProofTest.Mode.DEVTOOLS) {
                row.compileScope = "3/159";
                row.baselineScope = "1/159";
            }
            row.nativeReload = mode.nativeReload();
            rows.add(row);
        }
        ScaleComparisonProofTest.writeReport(directory, "a".repeat(40), rows);
        final Path report = directory.resolve("verification/results/" + ScaleComparisonProofTest.RUN_NAME);
        final String markdown = Files.readString(Path.of(report + ".md"));
        assertTrue(markdown.contains("Grails native dev reload: enabled (runtime verified); mode: GRAILS_NATIVE"));
        assertTrue(markdown.contains("Grails native dev reload: disabled (runtime verified); mode: TRIUMPH"));
        assertTrue(markdown.contains("HotSwap/DevTools compile mode: `incremental`"));
        int previous = -1;
        for (final var mode : ScaleComparisonProofTest.Mode.values()) {
            final int index = markdown.indexOf("| controller-body | " + mode.label() + " | ");
            assertTrue(index > previous, markdown);
            previous = index;
        }
        final List<String> csv = Files.readAllLines(Path.of(report + ".csv"));
        assertTrue(csv.get(2).contains(",GRAILS_NATIVE,controller-body,"));
        assertTrue(csv.get(2).contains(",mode-owned,enabled,"));
        assertTrue(csv.get(0).contains(",compileMode,grailsNativeReload"));
        assertTrue(csv.get(3).contains(",incremental,disabled,"));
        assertTrue(csv.get(4).endsWith(",3/159,1/159"));
        assertTrue(csv.get(5).endsWith(",,"));
        assertTrue(csv.get(5).contains(",mode-owned,enabled,"));
        assertTrue(markdown.contains("DevTools (bootRun, Grails compiles)"));
        assertTrue(markdown.contains("DevTools (external compiler)"));
        assertTrue(markdown.contains("HotSwap (JDWP)"));
    }

    @Test
    void bootRunModeUsesNativeCompilationWithDevtoolsButNoAgentsOrHarnessCompiler() {
        final var mode = ScaleComparisonProofTest.Mode.DEVTOOLS_BOOTRUN;
        final String original = System.getProperty("triumph.repoRoot");
        System.setProperty("triumph.repoRoot", directory.toString());
        try {
            final var arguments = ScaleComparisonProofTest.launchArguments(mode, 12345);
            assertTrue(arguments.contains("-Dtriumph.comparison.devtools=true"));
            assertTrue(ScaleComparisonProofTest.launchArguments(ScaleComparisonProofTest.Mode.DEVTOOLS, 0)
                .contains("-Dtriumph.comparison.devtools=true"));
            assertTrue(arguments.contains("-Dtriumph.proof.disable-native-reload=false"));
            assertTrue(arguments.contains("-Dspring.devtools.restart.enabled=true"));
            assertTrue(arguments.contains("-Dtriumph.reload.attach=off"));
            assertTrue(arguments.contains("-Dtriumph.comparison.bootrun=true"));
            assertTrue(!mode.externalCompiler());
            assertEquals(directory.resolve("samples/grails-scale"), ScaleComparisonProofTest.workingDirectory(mode, directory));
            ComparisonApplication.verifyDevToolsIsolation(arguments, true);
            assertThrows(IllegalStateException.class, () -> ComparisonApplication.verifyDevToolsIsolation(arguments, false));
            for (final String agent : List.of("-javaagent:triumph.jar", "-agentlib:jdwp=transport=dt_socket")) {
                assertThrows(IllegalStateException.class,
                    () -> ComparisonApplication.verifyDevToolsIsolation(List.of(agent), true));
            }
        } finally {
            if (original == null) {
                System.clearProperty("triumph.repoRoot");
            } else {
                System.setProperty("triumph.repoRoot", original);
            }
        }
    }

    @Test
    void devtoolsOutcomesCountOnlyObservedRestartTriggersAndDistinguishRestartFailure() {
        final String log = "Restarting due to 13 class path changes\nStarted Application in 1.25 seconds\n"
            + "Restarting due to 1 class path change\nApplication run failed\n";
        assertEquals(2, ComparisonMeasurements.devtoolsRestarts(log));
        final String failed = ComparisonMeasurements.devtoolsDetail(false, log);
        assertEquals("restart-failed;devtoolsRestarts=2", failed);
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-body", failed));
        assertEquals("applied", ComparisonMeasurements.outcome(true, "controller-body",
            ComparisonMeasurements.devtoolsDetail(true, log)));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "controller-body",
            ComparisonMeasurements.devtoolsDetail(false, "Started Application in 1.25 seconds")));
        assertEquals(0, ComparisonMeasurements.devtoolsRestarts("[restartedMain] Started Application in 1.25 seconds"));
        assertEquals("not-supported", ComparisonMeasurements.outcome(false, "domain-add-property",
            ComparisonMeasurements.devtoolsDetail(false, "Restarting due to 1 class path change")));
    }

    @Test
    void usesTierSpecificDurationBoundariesWithoutSubtractingCompilationTwice() {
        final String rebuild = "[triumph] tier=CONTEXT_REBUILD applied=true in 1200ms - "
            + "Replacement context is active. compiled 2 of 100 sources in 300ms";
        assertEquals(1200.0, ComparisonMeasurements.applyMillis(rebuild));
        assertEquals("rebuild-handler-duration-excludes-compile", ComparisonMeasurements.applyBasis(rebuild));
        for (final String tier : List.of("IN_PLACE", "IN_PLACE_ENHANCED")) {
            final String enclosing = "[triumph] tier=" + tier
                + " applied=true in 500ms - Redefined 1 loaded class(es) in place.";
            assertNull(ComparisonMeasurements.applyMillis(enclosing));
            assertEquals(200.0, ComparisonMeasurements.applyMillis(enclosing + " compiled 1 of 100 sources in 300ms"));
            assertEquals("engine-enclosing-total-minus-compile-if-logged", ComparisonMeasurements.applyBasis(enclosing));
        }
    }

    @Test
    void csvAndMarkdownDiagnosticsPassThePublicationPrivacyChecker() throws Exception {
        final Path results = directory.resolve("verification/results");
        Files.createDirectories(results);
        final String sensitive = "comparison.flags=[-Dbase.dir=C:\\Users\\alice\\project, "
            + "-javaagent:C:\\Users\\alice\\agent.jar, -Dtriumph.proof.token=private-value]; "
            + "/home/alice/project; rejected:classes=example.Control:UnsupportedOperationException: \"add method\"";
        final Path csv = Path.of("verification/results/2026-10-20-comparison.csv");
        final Path markdown = Path.of("verification/results/2026-10-20-comparison.md");
        final Path manifest = Path.of("verification/results/README.md");
        Files.writeString(directory.resolve(csv), ComparisonMeasurements.csv(sensitive));
        Files.writeString(directory.resolve(markdown), "# Comparison\n\n" + ComparisonMeasurements.sanitize(sensitive) + "\n");
        Files.writeString(directory.resolve(manifest), "# Results\n\nFixture.\n");
        PublicationPrivacyFixture.assertAccepted(directory, List.of(csv, markdown, manifest));
        final String published = Files.readString(directory.resolve(csv));
        assertTrue(published.contains("example.Control:UnsupportedOperationException"));
        assertTrue(published.contains("\"\"add method\"\""));
        assertTrue(!published.contains("alice") && !published.contains("private-value"), published);
    }

    @Test
    void writesActualReportsWithoutStartingAnApplicationAndExcludesWarmups() throws Exception {
        final var mode = ScaleComparisonProofTest.Mode.HOTSWAP;
        final var warmup = new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
            ComparisonVisibility.empty().poll(0, true).poll(60_000_000_000L, true),
            true, true, 99999, "redefined:example.Controller", 0);
        final var rejected = new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
            ComparisonVisibility.empty(), true, true, 15004,
            "rejected:classes=example.Controller:UnsupportedOperationException:add method", 1);
        final var applied = new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
            ComparisonVisibility.empty().poll(100_000_000, true).poll(200_000_000, false)
                .poll(300_000_000, true).poll(60_100_000_000L, true),
            true, true, 100, "redefined:example.Controller", 2);
        warmup.nativeReload = "disabled";
        rejected.nativeReload = "disabled";
        applied.nativeReload = "disabled";
        ScaleComparisonProofTest.writeReport(directory, "a".repeat(40), List.of(warmup, rejected, applied));
        final List<Path> reports;
        try (var files = Files.list(directory.resolve("verification/results"))) {
            reports = files.map(directory::relativize).toList();
        }
        final Path csv = reports.stream().filter(path -> path.toString().endsWith(".csv")).findFirst().orElseThrow();
        final Path markdown = reports.stream().filter(path -> path.toString().endsWith(".md")).findFirst().orElseThrow();
        final List<String> lines = Files.readAllLines(directory.resolve(csv));
        assertEquals(4, lines.size());
        assertTrue(lines.get(0).endsWith(",grailsNativeReload,firstVisibleMillis,stableVisibleMillis,postFirstMatchFailures,stableConfirmedMillis,observedThroughMillis,stabilityOutcome,longestUnavailableMillis,matchingPolls,stabilityHorizonMillis,stabilityHoldMillis,visibilityDeadlineMillis,compileScope,baselineCompileScope"));
        assertTrue(lines.get(1).contains(",disabled,"));
        assertTrue(lines.get(3).endsWith(",100.000,300.000,1,60100.000,60100.000,stable,200.000,3,60000,5000,90000,,"), lines.get(3));
        assertTrue(lines.get(0).contains("compileMillis,applyMillis,visibleMillis,totalMillis,observationMillis,rejectionMillis"));
        assertTrue(lines.get(2).contains(",not-supported,false,true,true,,,,,15004.000,"), lines.get(2));
        final String summary = Files.readString(directory.resolve(markdown));
        assertTrue(summary.contains("| {Not supported=1, applied=1} |"), summary);
        assertTrue(summary.contains("Grails native dev reload: disabled (runtime verified)"));
        assertTrue(summary.contains("100.000/100.000/100.000 (n=1)"), summary);
        assertTrue(summary.contains("300.000/300.000/300.000 (n=1)"), summary);
        assertTrue(!summary.contains("99999.000"), summary);
        final Path manifest = Path.of("verification/results/README.md");
        Files.writeString(directory.resolve(manifest), "# Results\n\nFixture.\n");
        final var published = new java.util.ArrayList<>(reports);
        published.add(manifest);
        PublicationPrivacyFixture.assertAccepted(directory, published);
    }

    @Test
    void everyModeRequiresMatchingUserUrlObservationsRegardlessOfSuccessTelemetry() throws Exception {
        final var rows = new java.util.ArrayList<ScaleComparisonProofTest.Row>();
        for (final var mode : ScaleComparisonProofTest.Mode.values()) {
            final var unseen = ComparisonVisibility.empty().completion(1_000_000_000)
                .poll(90_000_000_000L, false);
            rows.add(new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
                unseen, true, true, 90000,
                "not-supported:90s;compiled;redefined;[triumph] tier=IN_PLACE applied=true;Started Application", 1));
        }

        ScaleComparisonProofTest.writeReport(directory, "a".repeat(40), rows);

        final var csv = Files.readAllLines(directory.resolve("verification/results/" + ScaleComparisonProofTest.RUN_NAME + ".csv"));
        for (final String row : csv.subList(1, csv.size())) {
            assertTrue(row.contains(",not-supported,false,true,true,"), row);
        }
    }

    @Test
    void baselineAndStartupFailuresAreReportedWithoutTimingSamples() throws Exception {
        final var mode = ScaleComparisonProofTest.Mode.HOTSWAP;
        final var rows = List.of(
            new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
                ComparisonVisibility.empty(), false, false, 240000,
                "run-failed:AssertionError:baseline timeout", 1),
            new ScaleComparisonProofTest.Row(mode, "controller-body", "controller", "body",
                ComparisonVisibility.empty(), false, false, 240000,
                "did-not-start:timeout", 2));

        ScaleComparisonProofTest.writeReport(directory, "a".repeat(40), rows);

        final Path report = directory.resolve("verification/results/" + ScaleComparisonProofTest.RUN_NAME);
        final var csv = Files.readAllLines(Path.of(report + ".csv"));
        for (final String row : csv.subList(1, csv.size())) {
            final String[] fields = row.split(",", -1);
            assertEquals("run-failed", fields[11], row);
            for (int column = 15; column <= 21; column++) {
                assertEquals("", fields[column], row);
            }
            final var columns = List.of(csv.getFirst().split(",", -1));
            assertEquals(columns.size(), fields.length);
            for (final var field : List.of("cpuIdlePeakPct", "cpuWaitMillis", "cpuTotalPeakPct",
                    "cpuBackgroundPeakPct", "cpuWindowCount", "firstVisibleMillis", "stableVisibleMillis",
                    "postFirstMatchFailures", "stableConfirmedMillis", "observedThroughMillis",
                    "stabilityOutcome", "longestUnavailableMillis", "matchingPolls")) {
                assertEquals("", fields[columns.indexOf(field)], row);
            }
        }
        final String markdown = Files.readString(Path.of(report + ".md"));
        assertTrue(markdown.contains("| controller-body | " + mode.label()
            + " | {Run failed=2} |  |  |  |  |  |  |  |  |  |  |  | {} |  |"), markdown);
    }
}

package com.triumphinteractive.reload.verification.proof;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ComparisonSessionTest {
    @TempDir Path directory;

    @Test
    void sessionsOnlyAcceptSingleReversibleBodyAndResourceEditsWithNoExtraAttempts() {
        final var allowed = Set.of("controller-body", "gorm-service-body", "interceptor-body", "taglib-body",
            "command-constraint", "gsp-body", "gsp-layout", "gsp-template", "i18n");
        final var all = ScaleComparisonProofTest.allChanges();
        final var selected = all.stream().filter(change -> allowed.contains(change.id)).toList();
        assertEquals(allowed.size(), selected.size());
        ScaleComparisonProofTest.validateSession(selected, 1, 0);
        for (final var change : all) {
            if (!allowed.contains(change.id)) {
                assertThrows(IllegalArgumentException.class,
                    () -> ScaleComparisonProofTest.validateSession(List.of(change), 1, 0), change.id);
            }
        }
        assertThrows(IllegalArgumentException.class, () -> ScaleComparisonProofTest.validateSession(List.of(), 1, 0));
        assertThrows(IllegalArgumentException.class, () -> ScaleComparisonProofTest.validateSession(selected, 2, 0));
        assertThrows(IllegalArgumentException.class, () -> ScaleComparisonProofTest.validateSession(selected, 1, 1));
    }

    @Test
    void eachStepMustSeeThePreviousResponseThenTheOppositeBytes() {
        final var before = new ProbeResponse(200, "gsp-v1\r\n");
        final var after = new ProbeResponse(200, "gsp-v2\r\n");
        final var steps = change("gsp-body").sessionEdits(before);
        assertEquals(3, steps.size());
        String source = "<p>gsp-v1</p>\r\n";
        for (int index = 0; index < steps.size(); index++) {
            final var edit = steps.get(index);
            final var old = index == 1 ? after : before;
            final var expected = index == 1 ? before : after;
            assertTrue(edit.before.test(old));
            assertFalse(edit.before.test(expected));
            final var matches = edit.after.apply(old);
            assertTrue(matches.test(expected));
            assertFalse(matches.test(old));
            assertFalse(matches.test(new ProbeResponse(200, expected.body().strip())));
            assertFalse(matches.test(new ProbeResponse(500, expected.body())));
            source = edit.mutations.getFirst().apply(source);
            assertEquals(index == 1 ? "<p>gsp-v1</p>\r\n" : "<p>gsp-v2</p>\r\n", source);
        }
        assertThrows(IllegalStateException.class, () -> change("gsp-body").sessionEdits(after));
    }

    @Test
    void controllerRoundTripPreservesMultilineCrLf() {
        final var steps = change("controller-body").sessionEdits(new ProbeResponse(200, "controller-v1"));
        final String original = "def evidenceAction() {\r\n        render text: 'controller-v1', contentType: 'text/plain'\r\n    }";
        final String edited = steps.getFirst().mutations.getFirst().apply(original);
        assertEquals(original.replace("controller-v1", "controller-v2"), edited);
        assertEquals(original, steps.get(1).mutations.getFirst().apply(edited));
        assertThrows(IllegalStateException.class, () -> steps.get(1).mutations.getFirst().apply(original));
    }

    @Test
    void logOffsetSeparatesStepsEvenWithMultibyteText() throws Exception {
        final Path out = Files.writeString(directory.resolve("app.log"), "old application \u2603\n");
        final var server = new ReloadProofServer(null, out, null, 0);
        final int first = server.logLength();
        Files.writeString(out, "new response\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals("new response\n", server.logsFrom(first));
        assertEquals("", server.logsFrom(server.logLength()));
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void launchAndReportsDistinguishAllThreeStepsAndTheEffectiveProfile() throws Exception {
        final var prior = (java.util.Properties) System.getProperties().clone();
        try {
            System.setProperty("triumph.repoRoot", directory.toString());
            System.setProperty("triumph.agentJar", "test.jar");
            System.setProperty("triumph.comparisonSession", "true");
            System.setProperty("triumph.comparisonChanges", "controller-body");
            System.setProperty("triumph.comparisonModes", "TRIUMPH");
            System.setProperty("triumph.comparisonWarmups", "0");
            System.setProperty("triumph.comparisonIterations", "1");
            for (final boolean enabled : List.of(false, true)) {
                System.setProperty("triumph.comparisonOptimizedLaunch", Boolean.toString(enabled));
                for (final var mode : ScaleComparisonProofTest.Mode.values()) {
                    assertEquals(enabled, ScaleComparisonProofTest.launchArguments(mode, 12345)
                        .contains("-XX:TieredStopAtLevel=1"), mode.name());
                }
            }
            final var rows = new java.util.ArrayList<ScaleComparisonProofTest.Row>();
            final var labels = List.of("1-forward", "2-reverse", "3-forward");
            for (final String label : labels) {
                final var row = new ScaleComparisonProofTest.Row(ScaleComparisonProofTest.Mode.TRIUMPH,
                    "controller-body", "controller", "body", ComparisonVisibility.empty()
                        .poll(125_000_000, true).poll(60_125_000_000L, true), true, true, 125, "", 1);
                row.sessionStep = label;
                row.cpu = new ComparisonCpu.Summary(5, 5050, 26, 3, 1);
                rows.add(row);
            }
            ScaleComparisonProofTest.writeReport(directory, "a".repeat(40), rows);
            final Path report = directory.resolve("verification/results/" + ScaleComparisonProofTest.RUN_NAME);
            final String markdown = Files.readString(Path.of(report + ".md"));
            final var csv = Files.readAllLines(Path.of(report + ".csv"));
            assertTrue(markdown.contains("comparisonOptimizedLaunch=true"));
            assertTrue(csv.getFirst().endsWith(",sessionStep"));
            assertTrue(csv.getFirst().contains(",cpuIdlePeakPct,cpuWaitMillis,cpuTotalPeakPct,cpuBackgroundPeakPct,cpuWindowCount,"));
            assertTrue(csv.get(1).contains(",5.00,5050,26.00,3.00,1,"));
            assertTrue(markdown.contains("CPU sampling requires"));
            assertEquals(4, csv.size());
            for (int index = 0; index < labels.size(); index++) {
                assertTrue(markdown.contains("| controller-body " + labels.get(index) + " |"));
                assertTrue(csv.get(index + 1).endsWith("," + labels.get(index)));
            }
        } finally {
            System.setProperties(prior);
        }
    }

    private static ScaleComparisonProofTest.Change change(final String id) {
        return ScaleComparisonProofTest.allChanges().stream().filter(change -> change.id.equals(id)).findFirst().orElseThrow();
    }
}

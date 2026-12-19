package com.triumphinteractive.reload.verification.proof;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ComparisonCpuTest {
    private static final long SECOND = 1_000_000_000;

    @Test
    void windowsCpuMeasuresTheSameIntervalForHostAndProcesses() {
        final var driver = ProcessHandle.current();
        final var before = new ComparisonCpu.Reading(0, Double.NaN, Map.of(driver, 0L),
            new ComparisonCpu.WindowsTimes(100, 200, 300));
        // 16 processors * 200 ms. 75% idle, 10% owned, 15% background.
        final var times = new ComparisonCpu.WindowsTimes(24_000_100, 28_000_200, 4_000_300);
        final var after = new ComparisonCpu.Reading(SECOND / 5, Double.NaN, Map.of(driver, 320_000_000L), times);
        final var sample = ComparisonCpu.next(before, after, 16);
        assertEquals(25, sample.total());
        assertEquals(15, sample.background());
        assertFalse(ComparisonCpu.next(before, after, 8).valid(SECOND / 5));
        final var skewed = new ComparisonCpu.Reading(SECOND / 5, Double.NaN, Map.of(driver, SECOND), times);
        assertTrue(ComparisonCpu.next(before, skewed, 16).valid(SECOND / 5));
        final var impossible = new ComparisonCpu.Reading(SECOND / 5, Double.NaN, Map.of(driver, 2 * SECOND), times);
        assertFalse(ComparisonCpu.next(before, impossible, 16).valid(SECOND / 5));
    }

    @Test
    void allowsOnlyContiguousQuietSamplesBeforeWriteAndIgnoresInvalidFollowUp() {
        final long interval = SECOND / 5;
        final var quiet = new ComparisonCpu.Window(interval, interval, 10, 5);
        final var edit = new ComparisonCpu.Window(2 * interval, interval, 45, 6);
        final var invalid = ComparisonCpu.Window.invalid(3 * interval, interval);
        final var result = ComparisonCpu.validate(List.of(quiet, edit, invalid), interval + 1, 2 * interval, 12, 6000, interval);
        assertEquals(1, result.windows());
        assertEquals(45, result.totalPeak());
        assertThrows(IllegalStateException.class, () -> ComparisonCpu.validate(
            List.of(quiet, edit, invalid), interval + 1, 2 * interval + 1, 12, 6000, interval));
        final var busy = new ComparisonCpu.Window(interval, interval, 16, 3);
        assertThrows(IllegalStateException.class, () -> ComparisonCpu.validate(
            List.of(busy, edit), interval + 1, 2 * interval, 12, 6000, interval));
    }

    @Test
    void rejectsOneShortBusyWindowAndReportsItsOwnValues() {
        final long interval = SECOND / 5;
        final var first = new ComparisonCpu.Window(interval, interval, 55, 7);
        final var second = new ComparisonCpu.Window(2 * interval, interval, 34, 18);
        final var failure = assertThrows(IllegalStateException.class, () ->
            ComparisonCpu.validate(List.of(first, second), 1, interval + 1, 10, 6000, interval));
        assertTrue(failure.getMessage().contains("window 2, total 34.00%, estimated background 18.00%"));
        assertEquals(1, ComparisonCpu.validate(List.of(first, second), 1, interval, 10, 6000, interval).windows());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void readsLiveWindowsProcessorTimes() throws InterruptedException {
        final var before = ComparisonCpu.WindowsTimes.current();
        Thread.sleep(205);
        final var after = ComparisonCpu.WindowsTimes.current();
        assertTrue(after.kernel() + after.user() > before.kernel() + before.user());
        assertTrue(after.idle() >= before.idle());
    }

    private static ComparisonCpu.Window window(final int end, final double total, final double other) {
        return new ComparisonCpu.Window(end * SECOND, SECOND, total, other);
    }

    @Test
    void rejectsSaturationAndExpiredIdleEvidenceAndAggregatesPeaks() {
        final var first = window(1, 84.99, 10);
        final var second = window(2, 25, 15);
        final var pair = List.of(first, second);
        final var accepted = ComparisonCpu.validate(pair, 10, SECOND + 50, 7, 6500);
        assertEquals(84.99, accepted.totalPeak());
        assertEquals(15, accepted.backgroundPeak());
        assertEquals(2, accepted.windows());
        assertThrows(IllegalStateException.class, () -> ComparisonCpu.validate(pair, SECOND, SECOND + 50, 7, 6500));
        assertThrows(IllegalStateException.class, () -> ComparisonCpu.validate(pair, 10, 10, 7, 6500));
        for (final var invalid : List.of(window(1, 85, 1), window(1, 18, 15.01), window(1, 1, 2),
            window(1, -1, 0), window(1, 100.1, 0), new ComparisonCpu.Window(SECOND, SECOND - 1, 10, 1))) {
            assertThrows(IllegalStateException.class,
                () -> ComparisonCpu.validate(List.of(invalid), 10, 20, 7, 6500));
        }
    }

    @Test
    void subtractsOnlyMeasuredOwnedCpuAcrossTheSameWindow() {
        final var driver = ProcessHandle.current();
        final var before = new ComparisonCpu.Reading(0, 2, Map.of(driver, SECOND));
        final var after = new ComparisonCpu.Reading(SECOND, 35, Map.of(driver, 2 * SECOND));
        assertEquals(10, ComparisonCpu.next(before, after, 4).background());
        assertEquals(0, ComparisonCpu.next(before, after, 2).background());
        final var unknown = new ComparisonCpu.Reading(0, 2, Map.of());
        assertEquals(35, ComparisonCpu.next(unknown, after, 4).background());
        assertEquals(35, ComparisonCpu.next(before, new ComparisonCpu.Reading(SECOND, 35, Map.of()), 4).background());
    }

    @Test
    void requiresFiveConsecutiveValidIdleSamples() {
        final var quiet = new ComparisonCpu.QuietPeriod();
        for (final double load : List.of(16.0, 100.0, -1.0, Double.NaN)) {
            for (int i = 0; i < 4; i++) {
                assertFalse(quiet.add(window(i + 1, 15, 1)));
            }
            assertFalse(quiet.add(window(5, load, 1)));
        }
        for (int i = 0; i < 5; i++) {
            assertEquals(i == 4, quiet.add(window(i + 1, 15, 1)));
        }
    }

    @Test
    void coversShortEditsAndFinalWindowWithoutPenalizingLaterActivity() {
        final var busy = window(2, 90, 2);
        final var samples = List.of(window(1, 45, 4), busy);
        final var result = ComparisonCpu.validate(samples, 50, SECOND, 8, 5050);
        assertEquals("8.00,5050,45.00,4.00,1", result.csv());
        assertThrows(IllegalStateException.class,
            () -> ComparisonCpu.validate(samples, 50, SECOND + 1, 8, 5050));
        assertThrows(IllegalStateException.class,
            () -> ComparisonCpu.validate(List.of(window(1, 25, 16)), 50, 100, 8, 5050));
    }

    @Test
    void rejectsGapsInvalidSamplesAndIncompleteCoverage() {
        for (final var samples : List.of(List.of(window(2, 10, 5)), List.of(window(1, 5, 2)),
                List.of(window(1, 5, 2), window(3, 10, 5)), List.of(window(1, Double.NaN, 5)),
                List.of(new ComparisonCpu.Window(2 * SECOND, 2 * SECOND, 10, 5)))) {
            assertThrows(IllegalStateException.class,
                () -> ComparisonCpu.validate(samples, 50, SECOND + 100, 8, 5050));
        }
    }
}

package com.triumphinteractive.reload.verification.proof;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ComparisonVisibilityTest {
    record Poll(long seconds, boolean matches) { }

    static Stream<Arguments> timelines() {
        return Stream.of(
            Arguments.of(List.of(new Poll(1, false), new Poll(90, false)), null, null, 0, "not-visible"),
            Arguments.of(List.of(new Poll(90, false), new Poll(91, true)), null, null, 0, "not-visible"),
            Arguments.of(List.of(new Poll(46, true), new Poll(106, true)),
                46000.0, 46000.0, 0, "stable"),
            Arguments.of(List.of(new Poll(46, true), new Poll(70, false), new Poll(75, true),
                new Poll(106, true)), 46000.0, 75000.0, 1, "stable"),
            Arguments.of(List.of(new Poll(89, true), new Poll(149, true)),
                89000.0, 89000.0, 0, "stable"),
            Arguments.of(List.of(new Poll(90, true), new Poll(150, true)),
                90000.0, 90000.0, 0, "stable"),
            Arguments.of(List.of(new Poll(46, true), new Poll(104, false), new Poll(105, true),
                new Poll(106, true)), 46000.0, null, 1, "stability-unconfirmed"),
            Arguments.of(List.of(new Poll(2, true), new Poll(62, true)), 2000.0, 2000.0, 0, "stable"),
            Arguments.of(List.of(new Poll(2, true), new Poll(4, false), new Poll(10, false),
                new Poll(16, true), new Poll(62, true)), 2000.0, 16000.0, 2, "stable"),
            Arguments.of(List.of(new Poll(1, false), new Poll(2, true), new Poll(62, false)),
                2000.0, null, 1, "stability-unconfirmed"),
            Arguments.of(List.of(new Poll(2, true), new Poll(61, false), new Poll(62, true)),
                2000.0, null, 1, "stability-unconfirmed"),
            Arguments.of(List.of(new Poll(2, true), new Poll(61, true)),
                2000.0, null, 0, "stability-unconfirmed"));
    }

    @ParameterizedTest
    @MethodSource("timelines")
    void reportsFirstMatchAndOnlyTheConfirmedFinalMatchingSuffix(final List<Poll> timeline,
            final Double first, final Double stable, final int failures, final String outcome) {
        ComparisonVisibility result = ComparisonVisibility.empty();
        for (final Poll poll : timeline) {
            result = result.poll(Duration.ofSeconds(poll.seconds()).toNanos(), poll.matches());
        }

        assertEquals(first, result.firstVisibleMillis());
        assertEquals(stable, result.stableVisibleMillis());
        assertEquals(failures, result.postFirstMatchFailures());
        assertEquals(outcome, result.outcome());
    }

    @Test
    void restartLogCannotReleaseAnUnfinishedExternalPublication() {
        final var pending = ComparisonVisibility.awaitingCompletion(true).poll(0, true)
            .logCompletion(1_000_000_000L).poll(60_000_000_000L, true);
        assertFalse(pending.confirmed());
        final var done = pending.completion(61_000_000_000L);
        assertFalse(done.poll(65_000_000_000L, true).confirmed());
        assertTrue(done.poll(66_000_000_000L, true).confirmed());
    }

    @Test
    void lateRebuildCompletionExtendsObservationPastTheCommonHorizon() {
        final var timeline = ComparisonVisibility.empty().poll(0, true)
            .completion(Duration.ofSeconds(59).toNanos())
            .completion(Duration.ofSeconds(1).toNanos());

        assertFalse(timeline.poll(Duration.ofSeconds(60).toNanos(), true).confirmed());
        final var confirmed = timeline.poll(Duration.ofSeconds(64).toNanos(), true);
        assertTrue(confirmed.confirmed());
        assertEquals(0.0, confirmed.stableVisibleMillis());
    }

    @Test
    void knownRebuildMustCompleteBeforeStabilityCanBeConfirmed() {
        final var timeline = ComparisonVisibility.awaitingCompletion(true).poll(0, true)
            .poll(Duration.ofSeconds(60).toNanos(), true);

        assertFalse(timeline.confirmed());
        assertEquals(Duration.ofSeconds(150).toNanos(), timeline.observationDeadlineNanos());
        final var completed = timeline.completion(Duration.ofSeconds(75).toNanos())
            .poll(Duration.ofSeconds(80).toNanos(), true);
        assertTrue(completed.confirmed());
        assertEquals(0.0, completed.stableVisibleMillis());
    }

    @Test
    void sampledUnavailabilityIncludesTheFailedRequestAndEndsAtRecovery() {
        final var timeline = ComparisonVisibility.empty().poll(2_000_000, true)
            .poll(5_000_000, false).poll(9_000_000, false).poll(12_000_000, true);

        assertEquals(10_000_000, timeline.longestUnavailable());
        assertEquals(-1, timeline.unavailableSince());
    }

    @ParameterizedTest
    @EnumSource(ScaleComparisonProofTest.Mode.class)
    void everyModeRequiresFirstVisibilityWithinNinetySecondsFromSourceWriteStart(final ScaleComparisonProofTest.Mode mode) {
        final Duration window = ScaleComparisonProofTest.visibilityWindow(mode);

        assertEquals(Duration.ofSeconds(90), window);
        final var late = ComparisonVisibility.empty().poll(window.toNanos() + 1, true);
        assertEquals(null, late.firstVisibleMillis());
        assertFalse(late.confirmed());
    }

    @Test
    void failureAfterConfirmationResetsStableTimeUntilTheNewSuffixIsHeld() {
        final var confirmed = ComparisonVisibility.empty().poll(2_000_000_000L, true)
            .poll(62_000_000_000L, true);
        assertTrue(confirmed.confirmed());

        final var failed = confirmed.poll(63_000_000_000L, false);
        assertEquals(null, failed.stableVisibleMillis());
        final var recovering = failed.poll(64_000_000_000L, true);
        assertFalse(recovering.poll(68_000_000_000L, true).confirmed());
        assertEquals(64000.0, recovering.poll(69_000_000_000L, true).stableVisibleMillis());
    }

    @Test
    void observationExtendsFromFirstVisibilityAndLatestCompletionButNeverPastOneHundredFiftySeconds() {
        final var unseen = ComparisonVisibility.empty().completion(Duration.ofSeconds(89).toNanos());
        assertEquals(Duration.ofSeconds(90).toNanos(), unseen.observationDeadlineNanos());

        final var visible = ComparisonVisibility.empty().poll(Duration.ofSeconds(46).toNanos(), true);
        assertEquals(Duration.ofSeconds(106).toNanos(), visible.observationDeadlineNanos());
        assertFalse(visible.poll(Duration.ofSeconds(90).toNanos(), true).confirmed());

        final var completed = visible.completion(Duration.ofSeconds(120).toNanos());
        assertEquals(Duration.ofSeconds(125).toNanos(), completed.observationDeadlineNanos());
        assertFalse(completed.poll(Duration.ofSeconds(124).toNanos(), true).confirmed());
        assertEquals(46000.0, completed.poll(Duration.ofSeconds(125).toNanos(), true).stableVisibleMillis());

        final var capped = visible.completion(Duration.ofSeconds(146).toNanos());
        assertEquals(Duration.ofSeconds(150).toNanos(), capped.observationDeadlineNanos());
        final var unconfirmed = capped.poll(Duration.ofSeconds(150).toNanos(), true)
            .poll(Duration.ofSeconds(151).toNanos(), true);
        assertEquals(Duration.ofSeconds(150).toNanos(), unconfirmed.observedThrough());
        assertEquals(null, unconfirmed.stableVisibleMillis());
    }

    @Test
    void lateRecoveryGetsItsFullHoldAfterCompletion() {
        final var down = ComparisonVisibility.empty().poll(0, true).poll(58_000_000_000L, false)
            .completion(59_000_000_000L);
        final var recovering = down.poll(59_040_000_000L, true).poll(64_000_000_000L, true);
        assertFalse(recovering.confirmed());
        assertEquals(64_040_000_000L, recovering.observationDeadlineNanos());
        assertTrue(recovering.poll(64_050_000_000L, true).confirmed());
    }

    @Test
    void finalResponseMayStraddleDeadlineOnlyForAnAlreadyEligibleSuffix() {
        final var visible = ComparisonVisibility.empty().poll(89_980_000_000L, true).poll(149_970_000_000L, true);
        assertTrue(visible.poll(150_010_000_000L, true).confirmed());
        assertFalse(visible.poll(150_010_000_000L, false).confirmed());
        assertFalse(visible.completion(145_010_000_000L).poll(150_010_000_000L, true).confirmed());
        assertFalse(visible.poll(157_000_000_000L, true).confirmed());
    }
}

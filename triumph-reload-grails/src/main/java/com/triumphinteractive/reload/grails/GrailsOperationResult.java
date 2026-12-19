package com.triumphinteractive.reload.grails;

import java.util.List;
import java.util.Objects;

/**
 * Result of one isolated Grails runtime operation.
 *
 * @param successful whether every part of the operation completed
 * @param completedCount number of completed operation parts
 * @param failures non-null descriptions of failed operation parts
 */
public record GrailsOperationResult(boolean successful, int completedCount, List<String> failures) {
    /** Creates a validated immutable result. */
    public GrailsOperationResult {
        failures = List.copyOf(Objects.requireNonNull(failures, "failures"));
        if (successful != failures.isEmpty()) {
            throw new IllegalArgumentException("successful must agree with failures");
        }
        if (completedCount < 0) {
            throw new IllegalArgumentException("completedCount must not be negative");
        }
    }

    /**
     * Returns a successful operation result.
     *
     * @return a non-null successful result
     */
    public static GrailsOperationResult completed() {
        return completed(1);
    }

    /**
     * Returns a successful result with the number of completed operation parts.
     *
     * @param completedCount number of completed operation parts
     * @return a non-null successful result
     */
    public static GrailsOperationResult completed(final int completedCount) {
        return new GrailsOperationResult(true, completedCount, List.of());
    }

    /**
     * Returns a failed operation result.
     *
     * @param failure non-null failure description
     * @return a non-null failed result
     */
    public static GrailsOperationResult failed(final String failure) {
        return new GrailsOperationResult(false, 0, List.of(Objects.requireNonNull(failure, "failure")));
    }

    /**
     * Combines isolated operation results without discarding any failure.
     *
     * @param results non-null operation results
     * @return a non-null aggregate result
     */
    public static GrailsOperationResult combine(final List<GrailsOperationResult> results) {
        final List<GrailsOperationResult> operationResults = List.copyOf(Objects.requireNonNull(results, "results"));
        final List<String> failures = operationResults.stream()
            .flatMap(result -> Objects.requireNonNull(result, "result").failures().stream())
            .toList();
        final int completedCount = operationResults.stream()
            .mapToInt(result -> Objects.requireNonNull(result, "result").completedCount())
            .sum();
        return new GrailsOperationResult(failures.isEmpty(), completedCount, failures);
    }
}

package com.triumphinteractive.reload.verification;

import java.util.List;

public record RunnerReport(List<VerificationResult> results, boolean allowMissingJbr) {
    public RunnerReport {
        results = List.copyOf(results);
    }

    public int exitCode() {
        boolean hasFailure = results.stream().anyMatch(result -> result.status() == ResultStatus.FAIL);
        boolean hasSkip = results.stream().anyMatch(result -> result.status() == ResultStatus.SKIP);
        return hasFailure || (!allowMissingJbr && hasSkip) ? 1 : 0;
    }
}

package com.triumphinteractive.reload.verification;

import java.util.Objects;

public record VerificationResult(String claim, ResultStatus status, String detail) {
    public VerificationResult {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(detail, "detail");
    }
}

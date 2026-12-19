package com.triumphinteractive.reload.verification;

public record ProcessResult(int exitCode, String standardOutput, String standardError, boolean timedOut,
                            boolean standardOutputTruncated, boolean standardErrorTruncated) {
    public ProcessResult(int exitCode, String standardOutput, String standardError, boolean timedOut) {
        this(exitCode, standardOutput, standardError, timedOut, false, false);
    }

    public String output() {
        return standardOutput + standardError;
    }

    public boolean outputTruncated() {
        return standardOutputTruncated || standardErrorTruncated;
    }
}

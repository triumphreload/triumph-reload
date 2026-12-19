package com.triumphinteractive.reload.verification;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

public record CommandSpec(Path executable, List<String> arguments, Path workingDirectory, Duration timeout) {
    public CommandSpec {
        Objects.requireNonNull(executable, "executable");
        arguments = List.copyOf(arguments);
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
    }
}

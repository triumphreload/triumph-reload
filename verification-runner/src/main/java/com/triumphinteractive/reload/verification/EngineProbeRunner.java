package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

@FunctionalInterface
public interface EngineProbeRunner {
    ProbeResult run(ProbeRequest request) throws IOException;

    record ProbeRequest(Path repositoryRoot, Path runtime, boolean expectEnhanced, Duration timeout) {
    }

    record ProbeResult(boolean passed, String detail) {
    }
}

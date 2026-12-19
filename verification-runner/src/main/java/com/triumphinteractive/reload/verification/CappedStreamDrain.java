package com.triumphinteractive.reload.verification;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

final class CappedStreamDrain implements Callable<CappedStreamDrain.CapturedOutput> {
    private final InputStream stream;
    private final int limit;

    CappedStreamDrain(InputStream stream, int limit) {
        this.stream = stream;
        this.limit = limit;
    }

    @Override
    public CapturedOutput call() throws IOException {
        ByteArrayOutputStream captured = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        boolean truncated = false;
        for (int read; (read = stream.read(buffer)) != -1;) {
            int remaining = limit - captured.size();
            if (remaining > 0) {
                captured.write(buffer, 0, Math.min(remaining, read));
            }
            truncated |= read > remaining;
        }
        return new CapturedOutput(captured.toString(StandardCharsets.UTF_8), truncated);
    }

    record CapturedOutput(String text, boolean truncated) {
    }
}

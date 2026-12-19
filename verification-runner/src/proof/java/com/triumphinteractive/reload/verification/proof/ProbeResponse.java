package com.triumphinteractive.reload.verification.proof;

/** HTTP status and body from a proof probe that may be a non-200. */
public final class ProbeResponse {
    private final int status;
    private final String body;
    private final long receivedAt;

    public ProbeResponse(final int status, final String body) {
        this(status, body, System.nanoTime());
    }

    ProbeResponse(final int status, final String body, final long receivedAt) {
        this.receivedAt = receivedAt;
        this.status = status;
        this.body = body == null ? "" : body;
    }

    long receivedAt() {
        return receivedAt;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }
}

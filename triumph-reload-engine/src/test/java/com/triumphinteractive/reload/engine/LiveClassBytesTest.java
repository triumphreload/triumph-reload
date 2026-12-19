package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

final class LiveClassBytesTest {
    @Test
    void absentDefinitionEvidenceNeverFallsBackToPublishedBytes() {
        assertNull(new LiveClassBytes().rollbackBytes(Object.class));
    }

    @Test
    void committedByteArraysAreOwned() {
        final LiveClassBytes live = new LiveClassBytes();
        final byte[] original = {1};
        live.committed(getClass(), original);
        original[0] = 2;
        assertArrayEquals(new byte[] {1}, live.rollbackBytes(getClass()));
        live.rollbackBytes(getClass())[0] = 3;
        assertArrayEquals(new byte[] {1}, live.rollbackBytes(getClass()));
    }
}

package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RedefinitionResultTest {
    @Test
    void factoriesCreateExpectedResults() {
        final RedefinitionResult success = RedefinitionResult.success(2, Duration.ofMillis(3));
        final RedefinitionResult failure = RedefinitionResult.failure("not attached");

        assertTrue(success.success());
        assertEquals(2, success.classCount());
        assertEquals("", success.failureReason());
        assertFalse(failure.success());
        assertEquals(0, failure.classCount());
        assertEquals(Duration.ZERO, failure.duration());
        assertEquals("not attached", failure.failureReason());
    }
}

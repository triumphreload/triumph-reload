package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

final class EvictionOutcomeTest {
    @Test
    void preservesTheFourComponentRecordApi() throws NoSuchMethodException {
        assertEquals(List.of("success", "clearedCacheCount", "duration", "detail"),
            Arrays.stream(EvictionOutcome.class.getRecordComponents()).map(component -> component.getName()).toList());

        final Constructor<EvictionOutcome> constructor = EvictionOutcome.class.getDeclaredConstructor(
            boolean.class, int.class, Duration.class, String.class);

        assertTrue(constructor.canAccess(null));
    }

    @Test
    void ordinaryOutcomesAreNonterminal() {
        assertFalse(EvictionOutcome.success(1, Duration.ZERO, "evicted").terminal());
        assertFalse(EvictionOutcome.failure(0, Duration.ZERO, "failed").terminal());
        assertFalse(new EvictionOutcome(false, 0, Duration.ZERO, "constructed failure").terminal());
    }

    @Test
    void terminalFailurePreservesHumanDetailAndDistinctValueSemantics() {
        final EvictionOutcome terminal = EvictionOutcome.terminalFailure(1, Duration.ofMillis(2), "rollback failed");
        final EvictionOutcome ordinary = EvictionOutcome.failure(1, Duration.ofMillis(2), "rollback failed");

        assertTrue(terminal.terminal());
        assertEquals("rollback failed", terminal.detail());
        assertEquals(terminal, EvictionOutcome.terminalFailure(1, Duration.ofMillis(2), "rollback failed"));
        assertEquals(terminal.hashCode(), EvictionOutcome.terminalFailure(1, Duration.ofMillis(2), "rollback failed").hashCode());
        assertNotEquals(ordinary, terminal);
    }
}

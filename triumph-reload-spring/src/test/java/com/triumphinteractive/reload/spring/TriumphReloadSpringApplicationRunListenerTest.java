package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

final class TriumphReloadSpringApplicationRunListenerTest {
    @Test
    void attachesFromReadyAfterStartupRunners() {
        final var listener = new TriumphReloadSpringApplicationRunListener(new SpringApplication(), new String[0]);
        final String previous = System.getProperty("triumph.reload.attach");
        System.setProperty("triumph.reload.attach", "auto");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            // The JVM of this test cannot redefine enough, so an attempt to attach shows as an exception.
            assertDoesNotThrow(() -> listener.started(context, Duration.ZERO));
            assertThrows(IllegalStateException.class, () -> listener.ready(context, Duration.ZERO));
        } finally {
            if (previous == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", previous);
            }
        }
    }

    @Test
    void skipsGrailsContextsWhenGrailsApplicationIsAbsent() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertFalse(TriumphReloadSpringApplicationRunListener.isGrailsContext(context));
        }
    }

    @Test
    void constructsWithSpringApplicationArguments() {
        assertNotNull(new TriumphReloadSpringApplicationRunListener(new SpringApplication(), new String[0]));
    }
}

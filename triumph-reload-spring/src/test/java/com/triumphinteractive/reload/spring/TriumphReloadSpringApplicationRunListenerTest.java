package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

final class TriumphReloadSpringApplicationRunListenerTest {
    @Test
    void attachesFromReadyAfterStartupRunners() throws Exception {
        assertNotNull(TriumphReloadSpringApplicationRunListener.class.getDeclaredMethod(
            "ready", org.springframework.context.ConfigurableApplicationContext.class, Duration.class));
        assertThrows(NoSuchMethodException.class, () ->
            TriumphReloadSpringApplicationRunListener.class.getDeclaredMethod(
                "started", org.springframework.context.ConfigurableApplicationContext.class, Duration.class));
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

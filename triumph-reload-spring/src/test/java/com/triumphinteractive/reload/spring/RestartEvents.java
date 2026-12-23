package com.triumphinteractive.reload.spring;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.context.ConfigurableApplicationContext;

/** Records what the restarted application does. Every generation of its classes shares this one. */
public final class RestartEvents {
    public static final List<String> EVENTS = new CopyOnWriteArrayList<>();
    public static final List<ConfigurableApplicationContext> READY = new CopyOnWriteArrayList<>();
    /** Contexts whose {@code SpringApplication.run} returned, so no run listener looks at the settings any more. */
    public static final List<ConfigurableApplicationContext> STARTED = new CopyOnWriteArrayList<>();
    public static final List<Thread> MAIN_THREADS = new CopyOnWriteArrayList<>();
    /** Every context that Spring Boot created, whether it got ready or not. */
    public static final List<ConfigurableApplicationContext> CONTEXTS = new CopyOnWriteArrayList<>();
    /** Thread context class loader of each application while its beans were destroyed. */
    public static final List<ClassLoader> DESTROYED_WITH = new CopyOnWriteArrayList<>();

    private RestartEvents() {
    }

    static void reset() {
        EVENTS.clear();
        READY.clear();
        STARTED.clear();
        MAIN_THREADS.clear();
        CONTEXTS.clear();
        DESTROYED_WITH.clear();
    }

    static boolean happened(final String event) {
        return EVENTS.contains(event);
    }
}

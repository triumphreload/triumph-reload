package com.triumphinteractive.reload.spring;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * Progress of one restart, and the identity by which the applications that it starts are recognized.
 *
 * <p>A hook of Spring Boot only sees the thread that runs {@code main}. The class loader of the replacement
 * identifies its applications on every other thread too, so none of them can become active without anybody who
 * closes it. The outcome is decided once: whoever is first, the application, a failure or a cancellation.</p>
 *
 * <p>The replacement owns every further application that its classes start on another thread, or after it was
 * ready. Their contexts are closed together with the one of the replacement, whoever closes that.</p>
 *
 * <p>A restart stays registered as long as its class loader exists, because a thread that a failed or replaced
 * application left behind can still start another one. It keeps no reference to any context then. That includes
 * the failed recovery of the first application, which uses the class loader of the JVM: only a new JVM can help.
 * After a successful recovery, that class loader is given back when the recovered application is replaced.</p>
 */
final class RestartState {
    private enum Phase { STARTING, READY, FAILED, CANCELLED }

    private static final Map<ClassLoader, RestartState> BY_LOADER = Collections.synchronizedMap(new WeakHashMap<>());

    private final String mainClassName;
    private final CountDownLatch outcome = new CountDownLatch(1);
    private Phase phase = Phase.STARTING;
    private String rejection;
    private Throwable failure;
    private Thread mainThread;
    private SpringApplication application;
    private boolean claimed;
    /** Contexts of further applications that nobody else is known to close. */
    private final List<RestartedContext> others = new ArrayList<>();
    /** Context of the replacement from the moment it is ready until everything it owns is closed. */
    private ConfigurableApplicationContext owner;
    /** Held while the contexts of a replaced application are closed, so a second caller waits for the first. */
    private final Object closing = new Object();
    private boolean loaderIsReused;
    private WeakReference<ClassLoader> classLoader = new WeakReference<>(null);

    RestartState(final String mainClassName) {
        this.mainClassName = mainClassName;
    }

    void register(final ClassLoader loader, final Thread main) {
        synchronized (this) {
            mainThread = main;
            loaderIsReused = !(loader instanceof ReloadClassLoader);
            classLoader = new WeakReference<>(loader);
        }
        BY_LOADER.put(loader, this);
    }

    /** Returns the restarts whose classes an application uses. */
    static List<RestartState> of(final SpringApplication application) {
        if (BY_LOADER.isEmpty()) {
            return List.of();
        }
        final Set<ClassLoader> loaders = new LinkedHashSet<>();
        loaders.add(Thread.currentThread().getContextClassLoader());
        loaders.add(application.getClassLoader());
        if (application.getMainApplicationClass() != null) {
            loaders.add(application.getMainApplicationClass().getClassLoader());
        }
        for (final Object source : application.getAllSources()) {
            if (source instanceof Class<?> type) {
                loaders.add(type.getClassLoader());
            }
        }
        final Map<ClassLoader, RestartState> states = new LinkedHashMap<>();
        for (final ClassLoader candidate : loaders) {
            for (ClassLoader loader = candidate; loader != null; loader = loader.getParent()) {
                final RestartState state = BY_LOADER.get(loader);
                if (state != null) {
                    states.put(loader, state);
                    break;
                }
            }
        }
        // A replacement also uses library classes of the class loader that a recovered application still owns.
        final Set<ClassLoader> matched = Set.copyOf(states.keySet());
        states.keySet().removeIf(loader -> matched.stream().anyMatch(other -> isAncestor(loader, other)));
        return List.copyOf(states.values());
    }

    private static boolean isAncestor(final ClassLoader ancestor, final ClassLoader loader) {
        for (ClassLoader parent = loader.getParent(); parent != null; parent = parent.getParent()) {
            if (parent == ancestor) {
                return true;
            }
        }
        return false;
    }

    /** Returns the class loader of the applications of this restart, or null when it no longer exists. */
    synchronized ClassLoader classLoader() {
        return classLoader.get();
    }

    CountDownLatch outcome() {
        return outcome;
    }

    synchronized boolean isReady() {
        return phase == Phase.READY;
    }

    synchronized boolean isStarting() {
        return phase == Phase.STARTING;
    }

    synchronized boolean isCancelled() {
        return phase == Phase.CANCELLED;
    }

    synchronized Throwable failure() {
        return failure;
    }

    /** Makes an application the replacement, unless there already is one. */
    synchronized boolean claim(final SpringApplication started) {
        if (claimed) {
            return false;
        }
        claimed = true;
        application = started;
        return true;
    }

    synchronized SpringApplication application() {
        return application;
    }

    /** Returns false when the restart was already decided differently. */
    synchronized boolean succeed(final ConfigurableApplicationContext replacement) {
        if (!decide(Phase.READY, null, null)) {
            return false;
        }
        owner = replacement;
        return true;
    }

    /** Returns false, and keeps the first outcome, when the restart was already decided. */
    synchronized boolean fail(final Throwable reason) {
        return decide(Phase.FAILED, reason, "the restart that started this application failed");
    }

    synchronized boolean cancel(final String reason) {
        return decide(Phase.CANCELLED, new RestartCancelledException(reason), reason);
    }

    private boolean decide(final Phase decided, final Throwable reason, final String rejected) {
        if (phase != Phase.STARTING) {
            return false;
        }
        phase = decided;
        failure = reason;
        rejection = rejected;
        outcome.countDown();
        return true;
    }

    /** Stops the calling application when its restart failed or was cancelled. */
    synchronized void requireAccepted() {
        if (rejection != null) {
            throw new RestartCancelledException(rejection);
        }
    }

    /**
     * Decides about an application before Spring Boot does anything for it. When it would be the replacement but
     * runs on another thread, nothing can tell when it is ready or closes it later, so the restart fails while the
     * previous application still runs.
     */
    synchronized void starting() {
        requireAccepted();
        if (phase == Phase.STARTING && Thread.currentThread() != mainThread && !claimed) {
            final String reason = mainClassName
                + " started a SpringApplication on another thread; restart the JVM to apply this change";
            decide(Phase.FAILED, new IllegalStateException(reason), reason);
            requireAccepted();
        }
    }

    /** Remembers the context of a further application, unless the replacement itself started it on its way. */
    synchronized void prepared(final ConfigurableApplicationContext context) {
        requireAccepted();
        if (phase == Phase.READY || Thread.currentThread() != mainThread) {
            others.add(RestartedContext.track(context, this));
        }
    }

    /** Must be called right before the refresh of the context. */
    synchronized void loaded(final ConfigurableApplicationContext context) {
        requireAccepted();
        others.stream().filter(other -> other.context() == context).forEach(RestartedContext::loaded);
    }

    /** Must be called after the refresh of the context returned. */
    synchronized void refreshed(final ConfigurableApplicationContext context) {
        others.stream().filter(other -> other.context() == context).forEach(RestartedContext::markRefreshed);
        requireAccepted();
    }

    /** Called when a context begins to close, whoever closes it. */
    void closed(final ConfigurableApplicationContext context) {
        final boolean replacement;
        synchronized (this) {
            others.removeIf(other -> other.context() == context);
            replacement = owner == context;
        }
        if (replacement) {
            closeOthers();
        }
    }

    /**
     * Closes every further application that a replaced one owns. Does nothing for a context that no restart
     * created, and waits when another thread already closes them.
     */
    static void closeOthersOf(final ConfigurableApplicationContext replaced) {
        final List<RestartState> states;
        synchronized (BY_LOADER) {
            states = List.copyOf(BY_LOADER.values());
        }
        for (final RestartState state : states) {
            final boolean owned;
            synchronized (state) {
                owned = state.owner == replaced;
            }
            if (owned) {
                state.closeOthers();
            }
        }
    }

    private void closeOthers() {
        synchronized (closing) {
            final List<RestartedContext> owned;
            final ClassLoader loader;
            final boolean unregister;
            synchronized (this) {
                if (owner == null || rejection != null) {
                    return;
                }
                rejection = "the application that started this one was replaced or closed";
                owned = List.copyOf(others);
                others.clear();
                loader = owner.getClassLoader();
                unregister = loaderIsReused;
            }
            final Thread thread = Thread.currentThread();
            final ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            final Throwable problem;
            try {
                problem = releaseAll(owned, null);
            } finally {
                thread.setContextClassLoader(previous);
                synchronized (this) {
                    owner = null;
                }
                if (unregister) {
                    BY_LOADER.values().remove(this);
                }
            }
            if (problem != null) {
                System.err.println("[triumph] Closing a further application of " + mainClassName + " failed: "
                    + problem);
                FatalErrors.rethrow(problem);
            }
        }
    }

    /** Tries every context, even after one fails, and returns the combined failure or null. */
    static Throwable releaseAll(final List<RestartedContext> contexts, final Throwable failure) {
        Throwable result = failure;
        for (final RestartedContext context : contexts) {
            result = FatalErrors.combine(result, context.release());
        }
        return result;
    }

    /**
     * Forgets what only the start itself needed.
     *
     * @return contexts of further applications of a failed restart, which the caller must release. A successful
     *     one keeps them until its own context closes.
     */
    synchronized List<RestartedContext> end() {
        failure = null;
        application = null;
        mainThread = null;
        if (phase == Phase.READY) {
            return List.of();
        }
        final List<RestartedContext> remaining = List.copyOf(others);
        others.clear();
        return remaining;
    }

    static void resetForTests() {
        BY_LOADER.clear();
    }
}

package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.concurrent.locks.Lock;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ApplicationContextEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import com.triumphinteractive.reload.core.FatalErrors;

/**
 * A context that an application of a restart created, and that another thread may have to close.
 *
 * <p>Spring can only close a context that is not being refreshed. {@code close()} called during a refresh waits
 * for its end, or, when the refreshing thread waits too, only marks the context as inactive, and every later
 * {@code close()} then does nothing. This class therefore remembers when the refresh is over. It listens
 * inside the context and before the listeners of the application, because those can block as well.</p>
 *
 * <p>Whoever releases a context during its refresh does not have to close it later. A thread that this class starts
 * waits for the end of the refresh, however long that takes, and then closes it.</p>
 */
final class RestartedContext implements ApplicationListener<ApplicationEvent>, PriorityOrdered {
    private final ConfigurableApplicationContext context;
    private final RestartState state;
    private volatile boolean refreshed;
    private boolean closesAfterRefresh;

    private RestartedContext(final ConfigurableApplicationContext context, final RestartState state) {
        this.context = context;
        this.state = state;
    }

    static RestartedContext track(final ConfigurableApplicationContext context, final RestartState state) {
        final RestartedContext tracked = new RestartedContext(context, state);
        context.addApplicationListener(tracked);
        return tracked;
    }

    /**
     * Must be called after Spring Boot gave the context the listeners of the application, and before the refresh.
     * One of them can block until the context was stopped. Spring Boot reports nothing about a stopped context
     * any more, so the refresh itself has to fail after them.
     *
     * <p>An {@code @EventListener} method still comes after that, because Spring only adds it during the refresh.
     * {@link #release()} takes care of a context that is stopped while one blocks.</p>
     */
    void loaded() {
        context.addApplicationListener(new EndOfRefresh(context, state));
    }

    ConfigurableApplicationContext context() {
        return context;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void onApplicationEvent(final ApplicationEvent event) {
        if (event instanceof ApplicationStartedEvent started && started.getApplicationContext() == context) {
            markRefreshed();
            state.requireAccepted();
        } else if (event instanceof ApplicationContextEvent own && own.getApplicationContext() == context) {
            if (event instanceof ContextRefreshedEvent) {
                state.requireAccepted();
            } else if (event instanceof ContextClosedEvent) {
                state.closed(context);
            }
        }
    }

    /** Must only be called after the refresh returned. */
    void markRefreshed() {
        refreshed = true;
    }

    /** Closes the context on the thread that refreshed it, or after that thread ended. */
    synchronized Throwable close() {
        try {
            context.close();
            return null;
        } catch (final Throwable failure) {
            return FatalErrors.unwrap(failure);
        }
    }

    /**
     * Releases what the context holds although its own thread may still run, after its restart was decided
     * against it or its application was replaced. A context that is still being refreshed only stops its
     * servers and other lifecycle beans now, and closes as soon as the refresh is over. Its own thread can't be
     * relied on for that, because Spring Boot skips every later step of a context that was stopped.
     */
    synchronized Throwable release() {
        if (refreshed) {
            return close();
        }
        final Throwable unsupervised = closeAfterRefresh();
        try {
            context.stop();
            return unsupervised;
        } catch (final IllegalStateException nothingStarted) {
            return unsupervised;
        } catch (final Throwable failure) {
            return FatalErrors.combine(unsupervised, FatalErrors.unwrap(failure));
        }
    }

    /** Returns why nothing can close the context after its refresh, or null. */
    private Throwable closeAfterRefresh() {
        // A refresh that did not begin yet will be rejected, and one that failed destroyed the beans itself.
        if (closesAfterRefresh || !context.isActive()) {
            return null;
        }
        final Lock refreshing;
        try {
            refreshing = refreshLock(context);
        } catch (final ReflectiveOperationException | RuntimeException unavailable) {
            return new IllegalStateException(
                "Cannot tell when the refresh of a released context ends, so its beans may stay active", unavailable);
        }
        final ClassLoader loader = state.classLoader();
        final Thread closing = Thread.ofPlatform().daemon(true).name("triumph-close-released-application")
            .unstarted(() -> closeAfter(refreshing, loader));
        closing.setContextClassLoader(loader);
        // The replaced class loader is closed long before, but the beans need it until they are destroyed.
        if (loader instanceof ReloadClassLoader reloadLoader) {
            reloadLoader.hold();
        }
        closing.start();
        closesAfterRefresh = true;
        return null;
    }

    private void closeAfter(final Lock refreshing, final ClassLoader loader) {
        refreshing.lock();
        // Only waits for the refresh. Closing while holding it could block another thread that closes the context.
        refreshing.unlock();
        Throwable failure = close();
        if (loader instanceof ReloadClassLoader reloadLoader) {
            try {
                reloadLoader.releaseHold();
            } catch (final IOException | RuntimeException | Error loaderFailure) {
                failure = FatalErrors.combine(failure, loaderFailure);
            }
        }
        if (failure != null) {
            System.err.println("[triumph] Closing a released application context failed: " + failure);
            FatalErrors.rethrow(failure);
        }
    }

    /**
     * Returns the lock that Spring holds during the whole refresh. No public method waits for it without side
     * effects: {@code close()} gives up on a waiting thread and leaves the beans alive for good.
     */
    private static Lock refreshLock(final ConfigurableApplicationContext context) throws ReflectiveOperationException {
        if (!(context instanceof AbstractApplicationContext)) {
            throw new NoSuchFieldException(context.getClass().getName() + " has no refresh lock");
        }
        final Field lock = AbstractApplicationContext.class.getDeclaredField("startupShutdownLock");
        lock.setAccessible(true);
        return (Lock) lock.get(context);
    }

    private record EndOfRefresh(ConfigurableApplicationContext context, RestartState state)
        implements ApplicationListener<ContextRefreshedEvent>, Ordered {
        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }

        @Override
        public void onApplicationEvent(final ContextRefreshedEvent event) {
            if (event.getApplicationContext() == context) {
                state.requireAccepted();
            }
        }
    }
}

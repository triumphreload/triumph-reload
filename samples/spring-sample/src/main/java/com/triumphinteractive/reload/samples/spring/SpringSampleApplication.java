package com.triumphinteractive.reload.samples.spring;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.MessageSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.spring.ContextRebuilder;
import com.triumphinteractive.reload.spring.ReloadClassLoader;
import com.triumphinteractive.reload.spring.SpringContextRebuildHandler;
import com.triumphinteractive.reload.spring.SpringPlainSingletonEnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.spring.SpringPlainRestControllerEnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.spring.SpringResourceEvictionHandler;
import com.triumphinteractive.reload.spring.SpringTransactionalResourcePublisher;

/** Runs the Spring Boot application used to prove in-place and context-rebuild reload tiers. */
@SpringBootApplication
public class SpringSampleApplication {
    private static final String APPLICATION_PACKAGE = "com.triumphinteractive.reload.samples.spring.";
    private static final int DEFAULT_PORT = 8086;

    /**
     * Starts Spring Boot and the development reload engine.
     *
     * @param args standard Spring Boot arguments, including optional {@code --server.port}
     * @throws InterruptedException if the main thread is interrupted while keeping the JVM alive
     */
    public static void main(final String[] args) throws InterruptedException {
        final SpringApplication application = new SpringApplication(SpringSampleApplication.class);
        application.setDefaultProperties(Map.of("server.port", DEFAULT_PORT));
        final ConfigurableApplicationContext initialContext = application.run(args);
        if (!pluginOwnedAttach()) {
            startReloadEngine(initialContext);
        }
        System.out.println("Triumph Reload Spring sample is running");
        System.out.println("  URL: http://localhost:" + initialContext.getEnvironment().getProperty("server.port") + '/');
        new CountDownLatch(1).await();
    }

    static boolean pluginOwnedAttach() {
        return "auto".equalsIgnoreCase(System.getProperty("triumph.reload.attach", "launcher"));
    }

    /**
     * Provides a reloadable message-bundle cache so tier 0 can evict localisation changes.
     *
     * @return a non-null message source backed by {@code messages.properties}
     */
    @Bean
    public MessageSource messageSource() {
        final ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasename("classpath:messages");
        messageSource.setDefaultEncoding("UTF-8");
        return messageSource;
    }

    private static void startReloadEngine(final ConfigurableApplicationContext initialContext) {
        final Path sourceDirectory = Path.of("samples", "spring-sample", "src", "main", "java")
            .toAbsolutePath().normalize();
        final Path resourceDirectory = resourceDirectory();
        final Path outputDirectory = Path.of("samples", "spring-sample", "build", "classes", "java", "main")
            .toAbsolutePath().normalize();
        final Path resourceOutputDirectory = Path.of("samples", "spring-sample", "build", "resources", "main")
            .toAbsolutePath().normalize();
        final AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>(initialContext);
        final AtomicReference<ReloadClassLoader> reloadClassLoader = new AtomicReference<>();
        final ClassLoader baseClassLoader = SpringSampleApplication.class.getClassLoader();
        final SpringContextRebuildHandler springHandler = new SpringContextRebuildHandler(
            new ContextRebuilder(),
            changedSources -> {
                final ConfigurableApplicationContext previousContext = context.get();
                final Class<?> previousApplicationClass = applicationClass(previousContext.getClassLoader());
                return new ContextRebuilder.RebuildRequest(
                    previousContext,
                    () -> replacementContext(previousContext, outputDirectory, baseClassLoader),
                    () -> recoveryContext(previousContext, previousApplicationClass),
                    List.of(outputDirectory),
                    List.of(resourceOutputDirectory),
                    com.triumphinteractive.reload.spring.ComponentSetHasher.runtimeClasspathDependencies(),
                    true,
                    replacement -> {
                        final ReloadClassLoader previousLoader = reloadClassLoader.get();
                        if (replacement instanceof ReplacementContext replacementContext) {
                            replacementContext.relinquishLoaderOwnership();
                            reloadClassLoader.set(replacementContext.reloadClassLoader());
                            closeQuietly(previousLoader);
                        }
                        context.set(replacement);
                    }
                );
            });
        final SpringResourceEvictionHandler springResourceHandler = new SpringResourceEvictionHandler(
            context::get,
            List.of(resourceDirectory),
            resourceOutputDirectory);
        final ReloadEngine engine = new ReloadEngine(
            EngineConfig.of(List.of(sourceDirectory, resourceDirectory), outputDirectory)
                .withTargetClassLoaderSupplier(() -> context.get().getClassLoader())
                .withEnhancedRedefinitionPolicy(EnhancedRedefinitionPolicy.anyOf(
                    new SpringPlainSingletonEnhancedRedefinitionPolicy(context::get),
                    new SpringPlainRestControllerEnhancedRedefinitionPolicy(context::get))),
            new ConsoleReloadListener(),
            springHandler,
            springResourceHandler,
            com.triumphinteractive.reload.spring.SpringMvcRefreshHandler.optional(context::get),
            new SpringTransactionalResourcePublisher(List.of(resourceDirectory), resourceOutputDirectory));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            engine.close();
            final ConfigurableApplicationContext activeContext = context.get();
            if (activeContext.isActive()) {
                activeContext.close();
            }
            closeQuietly(reloadClassLoader.get());
        }, "triumph-spring-sample-shutdown"));
        engine.start();
        System.out.println("  Watching: " + sourceDirectory);
        System.out.println("  Watching: " + resourceDirectory);
    }

    private static Path resourceDirectory() {
        return Path.of("samples", "spring-sample", "src", "main", "resources")
            .toAbsolutePath().normalize();
    }

    static ConfigurableApplicationContext replacementContext(
        final ConfigurableApplicationContext currentContext,
        final Path outputDirectory,
        final ClassLoader baseClassLoader
    ) {
        final ReloadClassLoader loader = new ReloadClassLoader(
            List.of(toUrl(outputDirectory)), baseClassLoader, Set.of(APPLICATION_PACKAGE));
        final ClassLoader previousThreadContextClassLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            final Class<?> applicationClass = Class.forName(
                SpringSampleApplication.class.getName(), true, loader);
            final var replacement = new ReplacementContext(loader);
            replacement.setClassLoader(loader);
            replacement.setEnvironment(currentContext.getEnvironment());
            replacement.register(applicationClass);
            return replacement;
        } catch (final ClassNotFoundException exception) {
            closeQuietly(loader);
            throw new IllegalStateException("Cannot load the rebuilt Spring application", exception);
        } catch (final RuntimeException | Error failure) {
            closeQuietly(loader);
            throw failure;
        } finally {
            Thread.currentThread().setContextClassLoader(previousThreadContextClassLoader);
        }
    }

    static ConfigurableApplicationContext recoveryContext(
        final ConfigurableApplicationContext previousContext,
        final Class<?> applicationClass
    ) {
        final ClassLoader loader = previousContext.getClassLoader();
        final ClassLoader previousThreadContextClassLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            final var recovery = new AnnotationConfigServletWebServerApplicationContext();
            recovery.setClassLoader(loader);
            recovery.setEnvironment(previousContext.getEnvironment());
            recovery.register(applicationClass);
            return recovery;
        } finally {
            Thread.currentThread().setContextClassLoader(previousThreadContextClassLoader);
        }
    }

    private static Class<?> applicationClass(final ClassLoader loader) {
        try {
            return Class.forName(SpringSampleApplication.class.getName(), false, loader);
        } catch (final ClassNotFoundException exception) {
            throw new IllegalStateException("Cannot load the previous Spring application class", exception);
        }
    }

    private static URL toUrl(final Path outputDirectory) {
        try {
            return outputDirectory.toUri().toURL();
        } catch (final java.net.MalformedURLException exception) {
            throw new IllegalArgumentException("Invalid application output directory", exception);
        }
    }

    private static void closeQuietly(final ReloadClassLoader loader) {
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (final IOException exception) {
            System.err.println("Cannot close old reload class loader: " + exception.getMessage());
        }
    }

    private static final class ReplacementContext extends AnnotationConfigServletWebServerApplicationContext {
        private final ReloadClassLoader reloadClassLoader;
        private boolean ownsLoader = true;

        private ReplacementContext(final ReloadClassLoader reloadClassLoader) {
            this.reloadClassLoader = reloadClassLoader;
        }

        private ReloadClassLoader reloadClassLoader() {
            return reloadClassLoader;
        }

        private void relinquishLoaderOwnership() {
            ownsLoader = false;
        }

        @Override
        public void close() {
            try {
                super.close();
            } finally {
                if (ownsLoader) {
                    closeQuietly(reloadClassLoader);
                }
            }
        }
    }

    private static final class ConsoleReloadListener implements ReloadListener {
        private final AtomicLong startedAt = new AtomicLong();

        @Override
        public void onReloadStarted(final ReloadTier tier) {
            startedAt.set(System.nanoTime());
        }

        @Override
        public void onReloadCompleted(
            final ReloadTier tier,
            final boolean applied,
            final String detail,
            final Duration duration
        ) {
            print(tier, applied, duration, detail);
        }

        @Override
        public void onReloadFailed(final ReloadTier tier, final Throwable error) {
            final long started = startedAt.get();
            final Duration duration = started == 0L
                ? Duration.ZERO
                : Duration.ofNanos(System.nanoTime() - started);
            print(tier, false, duration, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }

        private static void print(
            final ReloadTier tier,
            final boolean applied,
            final Duration duration,
            final String detail
        ) {
            System.out.printf(
                "[triumph] tier=%s applied=%s in %dms - %s%n",
                tier,
                applied,
                duration.toMillis(),
                detail);
        }
    }
}

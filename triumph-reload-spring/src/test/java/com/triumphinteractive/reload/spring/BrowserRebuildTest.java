package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import com.triumphinteractive.reload.browser.BrowserEndpoint;

final class BrowserRebuildTest {
    @Test
    void connectedSseCompletesBeforeGracefulShutdownTimeout() throws Exception {
        withAgent(() -> {
            final SpringApplication application = new SpringApplication(WebApplication.class);
            application.setRegisterShutdownHook(false);
            application.addInitializers(BrowserEndpoint::registerInitializer);
            application.setDefaultProperties(Map.of("server.port", "0", "server.address", "127.0.0.1",
                "server.shutdown", "graceful", "spring.lifecycle.timeout-per-shutdown-phase", "4s",
                "spring.main.banner-mode", "off"));
            try (ServletWebServerApplicationContext context = (ServletWebServerApplicationContext) application.run();
                 HttpClient client = HttpClient.newHttpClient()) {
                final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                    + context.getWebServer().getPort() + "/__triumph/events")).timeout(Duration.ofSeconds(10)).build();
                final HttpResponse<java.io.InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (java.io.InputStream body = response.body()) {
                    assertEquals(200, response.statusCode());
                    assertEquals((int) 'r', body.read(), "SSE retry must be flushed before shutdown");
                    final long started = System.nanoTime();
                    final Runnable shutdown = context::close;
                    shutdown.run();
                    assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(3)) < 0,
                        "a connected browser must not consume the 4s graceful shutdown timeout");
                }
            }
        });
    }

    @Test
    void springFactoriesRegisterBrowserOnReplacementAndRecovery(@TempDir final Path output) throws Exception {
        withAgent(() -> {
            try (AnnotationConfigServletWebServerApplicationContext initial = new AnnotationConfigServletWebServerApplicationContext();
                 ConfigurableApplicationContext replacement = SpringReloadAttacher.replacementContext(initial, output, output,
                     getClass().getClassLoader(), WebApplication.class.getName(), Set.of(),
                     new SpringReloadAttacher.ProfileInputs(List.of(), List.of()));
                 ConfigurableApplicationContext recovery = SpringReloadAttacher.recoveryContext(initial, WebApplication.class)) {
                assertAll(
                    () -> assertTrue(replacement.containsBeanDefinition(BrowserEndpoint.BEAN_NAME),
                        "replacement lost browser initializer"),
                    () -> assertTrue(recovery.containsBeanDefinition(BrowserEndpoint.BEAN_NAME),
                        "recovery lost browser initializer"));
            }
        });
    }

    @Test
    void rebuilderRegistersBrowserBeforeReplacementAndRecoveryRefresh() throws Exception {
        withAgent(() -> {
            try (GenericApplicationContext initial = new GenericApplicationContext();
                 CheckingServletWebServerContext replacement = new CheckingServletWebServerContext();
                 CheckingServletWebServerContext recovery = new CheckingServletWebServerContext()) {
                initial.refresh();
                final ContextRebuilder rebuilder = new ContextRebuilder();
                final RebuildResult result = rebuilder.rebuild(new ContextRebuilder.RebuildRequest(
                    initial, () -> replacement, List.of(), false));
                assertTrue(result.success(), result::failureReason);
                final RebuildResult restored = rebuilder.recover(new ContextRebuilder.RebuildRequest(
                    replacement, () -> replacement, () -> recovery, List.of(), false, ignored -> { }), "failed");
                assertTrue(restored.success(), restored::failureReason);
            }
        });
    }

    private static final class CheckingServletWebServerContext extends GenericApplicationContext {
        @Override
        public void refresh() {
            assertTrue(containsBeanDefinition(BrowserEndpoint.BEAN_NAME), "browser initializer missing before refresh");
            super.refresh();
        }
    }

    private static void withAgent(final CheckedRunnable action) throws Exception {
        final Class<?> holder = Class.forName("com.triumphinteractive.reload.agent.InstrumentationHolder");
        final var field = holder.getDeclaredField("INSTRUMENTATION");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        final AtomicReference<Instrumentation> reference = (AtomicReference<Instrumentation>) field.get(null);
        final Instrumentation previous = reference.get();
        final String enabled = System.getProperty("triumph.reload.browser.enabled");
        reference.set((Instrumentation) Proxy.newProxyInstance(Instrumentation.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class}, (proxy, method, arguments) -> null));
        System.setProperty("triumph.reload.browser.enabled", "true");
        try {
            action.run();
        } finally {
            reference.set(previous);
            if (enabled == null) {
                System.clearProperty("triumph.reload.browser.enabled");
            } else {
                System.setProperty("triumph.reload.browser.enabled", enabled);
            }
        }
    }

    @FunctionalInterface
    private interface CheckedRunnable {
        void run() throws Exception;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class WebApplication { }
}

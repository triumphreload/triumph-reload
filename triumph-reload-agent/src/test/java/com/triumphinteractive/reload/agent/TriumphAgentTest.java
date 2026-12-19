package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TriumphAgentTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "java.system.class.loader", "java.security.manager", "java.nio.file.spi.DefaultFileSystemProvider",
        "java.nio.channels.spi.SelectorProvider", "java.nio.channels.spi.AsynchronousChannelProvider",
        "java.nio.channels.DefaultThreadPool.threadFactory", "java.util.logging.manager",
        "java.util.logging.config.class", "java.util.logging.config.file", "java.security.properties",
        "java.security.policy", "java.protocol.handler.pkgs", "java.rmi.server.RMIClassLoaderSpi",
        "ssl.SocketFactory.provider", "ssl.ServerSocketFactory.provider", "javax.net.ssl.SSLSocketFactory.provider",
        "javax.net.ssl.SSLServerSocketFactory.provider", "javax.management.builder.initial",
        "java.time.zone.DefaultZoneRulesProvider", "sun.net.httpserver.HttpServerProvider",
        "sun.net.spi.nameservice.provider.1"})
    void applicationBootstrapHooksAreRejectedInPropertiesAndImmutableArguments(final String property,
        @org.junit.jupiter.api.io.TempDir final java.nio.file.Path root) throws Exception {
        final var properties = new java.util.Properties();
        assertTrue(TriumphAgent.startupPropertiesSafe(properties));
        properties.setProperty(property, "");
        assertFalse(TriumphAgent.startupPropertiesSafe(properties));
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", TriumphAgent.class.getName());
        final var agent = root.resolve("agent.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(agent), manifest)) {
            jar.finish();
        }
        final String own = "-javaagent:" + agent;
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own)));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-D" + property + "=custom.Hook")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-D" + property)));
    }

    @Test
    void evidenceRequiresTheSoleVerifiedTriumphStartupAgent(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path root)
        throws Exception {
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", TriumphAgent.class.getName());
        final var agent = root.resolve("agent with spaces.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(agent), manifest)) {
            jar.finish();
        }
        final String own = "-javaagent:" + agent;
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own)));
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own + "=options")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of()));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of("-javaagent:earlier.jar", own)));
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-javaagent:later.jar")));
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-agentlib:jdwp=transport=dt_socket")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-agentpath:native.dll")));
        assertTrue(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-agentlib:jdwp")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-agentlib:other")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-Xrunjdwp:transport=dt_socket")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-agentpath:native.dll=options")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-Xbootclasspath/a:bootstrap.jar")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "--patch-module=java.base=patch.jar")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "--upgrade-module-path=modules")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-Djava.system.class.loader=custom.Loader")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of(own, "-Djava.security.manager=custom.Manager")));
        assertFalse(TriumphAgent.soleStartupAgent(java.util.List.of("-javaagent:missing.jar")));
    }

    @Test
    void unverifiedBootstrapAndLauncherConfigurationsAreUnknown(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path root)
        throws Exception {
        final String main = getClass().getName();
        assertTrue(TriumphAgent.startupConfigurationSafe(null, null, main, null));
        assertTrue(TriumphAgent.startupConfigurationSafe(null, null, main + " --input=data.jar", null));
        assertFalse(TriumphAgent.startupConfigurationSafe("custom.Loader", null, main, null));
        assertFalse(TriumphAgent.startupConfigurationSafe("", null, main, null));
        assertFalse(TriumphAgent.startupConfigurationSafe(null, "allow", main, null));
        assertFalse(TriumphAgent.startupConfigurationSafe(null, null, null, null));
        assertFalse(TriumphAgent.startupConfigurationSafe(null, null, "missing.jar", null));
        assertFalse(TriumphAgent.startupConfigurationSafe(null, null, "missing.Main", null));
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Main-Class", main);
        for (final boolean launcher : new boolean[] {false, true}) {
            if (launcher) { manifest.getMainAttributes().putValue("Launcher-Agent-Class", "example.Agent"); }
            final var jar = root.resolve(launcher ? "launcher archive" : "plain archive");
            try (var archive = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar), manifest)) {
                archive.finish();
            }
            assertTrue(TriumphAgent.startupConfigurationSafe(null, null, jar + " argument", null));
            if (!launcher) {
                final var ambiguous = root.resolve("plain archive argument");
                try (var archive = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(ambiguous), manifest)) {
                    archive.finish();
                }
                assertFalse(TriumphAgent.startupConfigurationSafe(null, null, jar + " argument", null));
            }
        }
    }

    @Test
    void failedRegistrationIsNotPublishedAndConcurrentRetryInstallsAtomically() throws Exception {
        clearInstrumentation();
        try {
            TriumphAgent.premain(null, instrumentation((method, arguments) -> {
                if (method.getName().equals("addTransformer")) {
                    throw new IllegalStateException("registration failed");
                }
                return defaultValue(method.getReturnType());
            }));
            assertFalse(InstrumentationHolder.isAvailable());

            final CountDownLatch registrationStarted = new CountDownLatch(1);
            final CountDownLatch allowRegistration = new CountDownLatch(1);
            final AtomicInteger registrations = new AtomicInteger();
            final Instrumentation instrumentation = instrumentation((method, arguments) -> {
                if (method.getName().equals("addTransformer")) {
                    registrations.incrementAndGet();
                    assertEquals(false, arguments[1], "The sole base recorder must not run on retransformation");
                    registrationStarted.countDown();
                    assertTrue(allowRegistration.await(10, TimeUnit.SECONDS));
                }
                return defaultValue(method.getReturnType());
            });
            final ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                executor.submit(() -> TriumphAgent.agentmain(null, instrumentation));
                assertTrue(registrationStarted.await(10, TimeUnit.SECONDS));
                executor.submit(() -> TriumphAgent.premain(null, instrumentation));

                assertFalse(InstrumentationHolder.isAvailable());
                allowRegistration.countDown();
            } finally {
                executor.shutdown();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }

            assertEquals(1, registrations.get());
            assertSame(instrumentation, InstrumentationHolder.get().orElseThrow());
        } finally {
            clearInstrumentation();
        }
    }

    private static Instrumentation instrumentation(final Invocation invocation) {
        return (Instrumentation) Proxy.newProxyInstance(
            TriumphAgentTest.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class},
            (proxy, method, arguments) -> invocation.invoke(method, arguments));
    }

    private static Object defaultValue(final Class<?> returnType) {
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == Class[].class) {
            return new Class<?>[0];
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void clearInstrumentation() throws ReflectiveOperationException {
        final Field field = InstrumentationHolder.class.getDeclaredField("INSTRUMENTATION");
        field.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReference<Instrumentation>) field.get(null)).set(null);
    }

    @FunctionalInterface
    private interface Invocation {
        Object invoke(java.lang.reflect.Method method, Object[] arguments) throws Throwable;
    }
}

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
    void rejectedStartupArgumentsNameTheirReason(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path root)
        throws Exception {
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", TriumphAgent.class.getName());
        final var agent = root.resolve("agent.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(agent), manifest)) {
            jar.finish();
        }
        manifest.getMainAttributes().putValue("Premain-Class", "example.OtherAgent");
        final var other = root.resolve("other.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(other), manifest)) {
            jar.finish();
        }
        final String own = "-javaagent:" + agent;
        final String earlier = "-javaagent:" + other + "=options";

        assertEquals(java.util.Optional.empty(), TriumphAgent.startupArgumentsBlocker(java.util.List.of(own)));
        assertEquals(java.util.Optional.empty(), TriumphAgent.startupArgumentsBlocker(java.util.List.of(own, earlier)));

        // The JVM reports the options of JAVA_TOOL_OPTIONS before those of the command line.
        final String order = TriumphAgent.startupArgumentsBlocker(java.util.List.of(earlier, own)).orElseThrow();
        assertTrue(order.contains("another Java agent starts before the Triumph agent (-javaagent:other.jar=<hidden>)"),
            order);
        assertTrue(order.contains("must be the first -javaagent"), order);
        assertTrue(order.contains("JAVA_TOOL_OPTIONS"), order);

        assertTrue(TriumphAgent.startupArgumentsBlocker(java.util.List.of()).orElseThrow().contains("no -javaagent"));
        assertTrue(TriumphAgent.startupArgumentsBlocker(java.util.List.of("-javaagent:missing.jar")).orElseThrow()
            .contains("can't be read (-javaagent:missing.jar)"));
        assertEquals("the native agent -agentpath:native.dll=<hidden> starts before every Java agent",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of(own, "-agentpath:native.dll=options")).orElseThrow());
        assertEquals("the native agent -Xrunjdwp:<hidden> starts before every Java agent",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of(own, "-Xrunjdwp:transport=dt_socket")).orElseThrow());
        assertEquals("--patch-module replaces classes of the JDK",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of(own, "--patch-module=java.base=patch.jar"))
                .orElseThrow());
        assertEquals("-Djava.system.class.loader replaces a JVM service during startup",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of(own, "-Djava.system.class.loader=custom.Loader"))
                .orElseThrow());
        for (final java.util.List<String> arguments : java.util.List.of(
            java.util.List.of(own), java.util.List.of(own, earlier), java.util.List.of(earlier, own),
            java.util.List.<String>of(), java.util.List.of(own, "-agentlib:jdwp"), java.util.List.of(own, "-agentlib:x"))) {
            assertEquals(TriumphAgent.startupArgumentsBlocker(arguments).isEmpty(),
                TriumphAgent.soleStartupAgent(arguments), arguments.toString());
        }
    }

    /**
     * The reason travels from the error stream into reload results and the browser. An agent option such
     * as a token, the value of a system property, and the directory of an agent must not travel with it.
     */
    @Test
    void reasonsNeverRepeatAgentOptionsPropertyValuesOrDirectories(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path root)
        throws Exception {
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", TriumphAgent.class.getName());
        final var agent = root.resolve("agent.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(agent), manifest)) {
            jar.finish();
        }
        manifest.getMainAttributes().putValue("Premain-Class", "example.Tracer");
        final var secretDirectory = java.nio.file.Files.createDirectories(root.resolve("private-directory"));
        final var tracer = secretDirectory.resolve("tracer.jar");
        try (var jar = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(tracer), manifest)) {
            jar.finish();
        }
        final String own = "-javaagent:" + agent;
        final String secret = "super-secret";

        for (final java.util.List<String> arguments : java.util.List.of(
            java.util.List.of("-javaagent:" + tracer + "=token=" + secret, own),
            java.util.List.of("-javaagent:" + secretDirectory.resolve("missing.jar") + "=token=" + secret, own),
            java.util.List.of(own, "-agentpath:" + secretDirectory.resolve("native.dll") + "=token=" + secret),
            java.util.List.of(own, "-agentlib:profiler=token=" + secret),
            java.util.List.of(own, "-Xrunprofiler:token=" + secret),
            java.util.List.of(own, "-Xbootclasspath/a:" + secretDirectory.resolve(secret + ".jar")),
            java.util.List.of(own, "--patch-module=java.base=" + secretDirectory.resolve(secret + ".jar")),
            java.util.List.of(own, "--upgrade-module-path=" + secretDirectory.resolve(secret)),
            java.util.List.of(own, "-Djava.util.logging.config.file=" + secretDirectory.resolve(secret + ".properties")),
            java.util.List.of(own, "-Djava.security.manager=" + secret))) {
            final String reason = TriumphAgent.startupArgumentsBlocker(arguments).orElseThrow();
            assertFalse(reason.contains(secret), reason);
            assertFalse(reason.contains("token"), reason);
            assertFalse(reason.contains("private-directory"), reason);
            assertFalse(reason.contains(root.toString()), reason);
        }

        assertEquals("another Java agent starts before the Triumph agent (-javaagent:tracer.jar=<hidden>). The Triumph"
            + " agent must be the first -javaagent. An agent from JAVA_TOOL_OPTIONS or JDK_JAVA_OPTIONS always starts"
            + " before those of the command line",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of("-javaagent:" + tracer + "=token=" + secret, own))
                .orElseThrow());
        assertEquals("the first Java agent can't be read (-javaagent:missing.jar=<hidden>)",
            TriumphAgent.startupArgumentsBlocker(java.util.List.of(
                "-javaagent:" + secretDirectory.resolve("missing.jar") + "=token=" + secret, own)).orElseThrow());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
        "-javaagent:/opt/tracer/tracer.jar=token=super-secret|-javaagent:tracer.jar=<hidden>",
        "-javaagent:C:\\tools\\tracer.jar=token=super-secret|-javaagent:tracer.jar=<hidden>",
        "-javaagent:/opt/tracer/tracer.jar|-javaagent:tracer.jar",
        "-javaagent:tracer.jar=|-javaagent:tracer.jar=<hidden>",
        "-agentpath:/opt/native/libprofiler.so=key=super-secret|-agentpath:libprofiler.so=<hidden>",
        "-agentlib:jdwp=transport=dt_socket,address=super-secret|-agentlib:jdwp=<hidden>",
        "-agentlib:jdwp|-agentlib:jdwp",
        "-Xrunjdwp:transport=dt_socket,address=super-secret|-Xrunjdwp:<hidden>",
        "-Xrunjdwp|-Xrunjdwp",
        "-Djava.security.manager=super-secret|-Djava.security.manager",
        "-Djava.security.manager|-Djava.security.manager",
        "-Xbootclasspath/a:/opt/super-secret.jar|-Xbootclasspath/a",
        "--patch-module=java.base=/opt/super-secret.jar|--patch-module",
        "--upgrade-module-path=/opt/super-secret|--upgrade-module-path"})
    void anArgumentIsNamedWithoutItsOptionsValueOrDirectory(final String argument, final String described) {
        assertEquals(described, TriumphAgent.describeArgument(argument));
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

package com.triumphinteractive.reload.agent;

import java.lang.instrument.Instrumentation;

/**
 * Java agent entry points that install instrumentation and a passive class-byte recorder.
 */
public final class TriumphAgent {
    private static final java.util.concurrent.atomic.AtomicBoolean INSTALL_WARNING =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean EVIDENCE_WARNING =
        new java.util.concurrent.atomic.AtomicBoolean();
    private TriumphAgent() {
    }

    /**
     * Installs the agent during JVM startup. Failures are intentionally contained so startup continues.
     *
     * @param args agent arguments, currently unused
     * @param instrumentation JVM instrumentation service
     */
    public static void premain(final String args, final Instrumentation instrumentation) {
        install(instrumentation, true);
    }

    /**
     * Installs the agent after JVM startup. Failures are intentionally contained so attachment continues.
     *
     * @param args agent arguments, currently unused
     * @param instrumentation JVM instrumentation service
     */
    public static void agentmain(final String args, final Instrumentation instrumentation) {
        install(instrumentation, false);
    }

    private static synchronized void install(final Instrumentation instrumentation, final boolean recordDefinitions) {
        try {
            if (instrumentation != null && !InstrumentationHolder.isAvailable()) {
                final boolean trustedStartup = recordDefinitions && startupPropertiesSafe(System.getProperties())
                    && soleStartupAgent(
                    java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments())
                    && startupConfigurationSafe(System.getProperty("java.system.class.loader"),
                        System.getProperty("java.security.manager"), System.getProperty("sun.java.command"),
                        System.getProperty("jdk.module.main"));
                DefinedClassBytes.initialize(instrumentation);
                if (recordDefinitions && !trustedStartup && EVIDENCE_WARNING.compareAndSet(false, true)) {
                    System.err.println("Triumph: in-place reloads disabled because base-byte startup provenance "
                        + "cannot be established (earlier agent, native agent, or custom bootstrap); "
                        + "live definition evidence is UNKNOWN");
                }
                instrumentation.addTransformer(ClassBytesCache.agentCache().transformer(trustedStartup), false);
                DefinedClassBytes.excludeLoaded(instrumentation.getAllLoadedClasses());
                InstrumentationHolder.set(instrumentation);
            }
        } catch (final RuntimeException | LinkageError failure) {
            if (INSTALL_WARNING.compareAndSet(false, true)) {
                System.err.println("Triumph: agent recorder installation failed: " + failure);
            }
        }
    }

    static boolean soleStartupAgent(final java.util.List<String> arguments) {
        final var agents = arguments.stream().filter(argument -> argument.startsWith("-javaagent:")).toList();
        if (agents.isEmpty() || arguments.stream().anyMatch(argument -> nativeAgentUnsafe(argument)
            || argument.startsWith("-Xrun")
            || argument.startsWith("-Xbootclasspath") || argument.startsWith("--patch-module")
            || argument.startsWith("--upgrade-module-path") || startupHookArgument(argument))) {
            return false;
        }
        final String specification = agents.getFirst().substring("-javaagent:".length());
        final int options = specification.indexOf('=');
        final String path = options < 0 ? specification : specification.substring(0, options);
        try (var jar = new java.util.jar.JarFile(path)) {
            final var manifest = jar.getManifest();
            return manifest != null && TriumphAgent.class.getName().equals(
                manifest.getMainAttributes().getValue("Premain-Class"));
        } catch (final java.io.IOException | RuntimeException failure) {
            return false;
        }
    }

    private static boolean nativeAgentUnsafe(final String argument) {
        if (argument.startsWith("-agentlib:")) {
            return !argument.substring("-agentlib:".length()).split("=", 2)[0].equals("jdwp");
        }
        if (argument.startsWith("-agentpath:")) {
            final String path = argument.substring("-agentpath:".length()).split("=", 2)[0].replace('\\', '/');
            final String name = path.substring(path.lastIndexOf('/') + 1);
            return !name.equals(System.mapLibraryName("jdwp"));
        }
        return false;
    }

    static boolean startupPropertiesSafe(final java.util.Properties properties) {
        return properties.stringPropertyNames().stream().noneMatch(TriumphAgent::startupHookProperty);
    }

    private static boolean startupHookArgument(final String argument) {
        if (!argument.startsWith("-D")) { return false; }
        final int equals = argument.indexOf('=');
        return startupHookProperty(argument.substring(2, equals < 0 ? argument.length() : equals));
    }

    private static boolean startupHookProperty(final String property) {
        return switch (property) {
            case "java.system.class.loader", "java.security.manager",
                "java.nio.file.spi.DefaultFileSystemProvider", "java.nio.channels.spi.SelectorProvider",
                "java.nio.channels.spi.AsynchronousChannelProvider", "java.nio.channels.DefaultThreadPool.threadFactory",
                "java.util.logging.manager", "java.util.logging.config.class", "java.util.logging.config.file",
                "java.security.properties", "java.security.policy", "java.protocol.handler.pkgs",
                "java.rmi.server.RMIClassLoaderSpi", "ssl.SocketFactory.provider", "ssl.ServerSocketFactory.provider",
                "javax.net.ssl.SSLSocketFactory.provider", "javax.net.ssl.SSLServerSocketFactory.provider",
                "javax.management.builder.initial", "java.time.zone.DefaultZoneRulesProvider",
                "sun.net.httpserver.HttpServerProvider" -> true;
            default -> property.startsWith("sun.net.spi.nameservice.provider.");
        };
    }

    static boolean startupConfigurationSafe(final String systemLoader, final String securityManager,
        final String command, final String mainModule) {
        if (systemLoader != null || securityManager != null || command == null || command.isBlank()) {
            return false;
        }
        final String launch = command;
        try {
            boolean jarFound = false;
            for (int boundary = launch.length(); boundary > 0; boundary--) {
                if (boundary < launch.length() && !Character.isWhitespace(launch.charAt(boundary))) {
                    continue;
                }
                final java.nio.file.Path candidate;
                try {
                    candidate = java.nio.file.Path.of(launch.substring(0, boundary));
                } catch (final java.nio.file.InvalidPathException invalid) {
                    continue;
                }
                if (java.nio.file.Files.isRegularFile(candidate)) {
                    if (jarFound) { return false; }
                    try (var jar = new java.util.jar.JarFile(candidate.toFile())) {
                        final var manifest = jar.getManifest();
                        if (manifest == null || manifest.getMainAttributes().getValue("Main-Class") == null) {
                            return false;
                        }
                        jarFound = true;
                    }
                }
            }
            if (jarFound) { return true; }
            final String entry = launch.split("\\s+", 2)[0];
            if (mainModule != null) {
                return ModuleLayer.boot().findModule(mainModule).isPresent()
                    && (entry.equals(mainModule) || entry.startsWith(mainModule + "/"));
            }
            return !entry.toLowerCase(java.util.Locale.ROOT).contains(".jar")
                && !entry.contains("/") && !entry.contains("\\") && !entry.contains(":")
                && ClassLoader.getSystemResource(entry.replace('.', '/') + ".class") != null;
        } catch (final java.io.IOException | RuntimeException failure) {
            return false;
        }
    }
}

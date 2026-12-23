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
    private static volatile String startupEvidenceBlocker;

    private TriumphAgent() {
    }

    /**
     * Says why this JVM has no definition evidence at all, when that is so.
     *
     * <p>The agent only vouches for the bytes of loaded classes when it started first and nothing else
     * could have loaded or changed a class before it. Otherwise every class lacks evidence, and each
     * edit of one rebuilds the application context. The reason is printed once at startup. It is kept
     * here so that the result of every such reload can repeat it.</p>
     *
     * @return the reason, or empty when the agent trusts the startup, or was never installed. It names
     *     the cause without agent options, property values, or the command of the JVM, because it is
     *     shown in reload results and in the browser
     */
    public static java.util.Optional<String> startupEvidenceBlocker() {
        return java.util.Optional.ofNullable(startupEvidenceBlocker);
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
                final String blocker = recordDefinitions ? startupBlocker()
                    : "the Triumph agent was attached to a running JVM, so it did not observe the classes that"
                        + " were loaded before it";
                final boolean trustedStartup = blocker == null;
                startupEvidenceBlocker = blocker;
                DefinedClassBytes.initialize(instrumentation);
                if (recordDefinitions && !trustedStartup && EVIDENCE_WARNING.compareAndSet(false, true)) {
                    System.err.println("Triumph: in-place reloads disabled because base-byte startup provenance "
                        + "cannot be established: " + blocker + "; live definition evidence is UNKNOWN");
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

    /** Returns why the startup of this JVM can't be trusted, or null when it can. */
    private static String startupBlocker() {
        if (!startupPropertiesSafe(System.getProperties())) {
            return "the system property " + System.getProperties().stringPropertyNames().stream()
                .filter(TriumphAgent::startupHookProperty).sorted().findFirst().orElse("")
                + " replaces a JVM service during startup";
        }
        final java.util.Optional<String> arguments = startupArgumentsBlocker(
            java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
        if (arguments.isPresent()) {
            return arguments.get();
        }
        // The command is not repeated: it ends with the arguments of the application, which can be secrets.
        return startupConfigurationSafe(System.getProperty("java.system.class.loader"),
            System.getProperty("java.security.manager"), System.getProperty("sun.java.command"),
            System.getProperty("jdk.module.main")) ? null
            : "the JVM was not started from a plain main class or an executable jar";
    }

    /**
     * Names a JVM argument in a diagnostic without the part of it that can be a secret.
     *
     * <p>The reason of {@link #startupEvidenceBlocker()} is printed at startup, repeated in the result of
     * reloads, and from there shown in the browser. The options of an agent, such as
     * {@code -javaagent:tracer.jar=token=...}, and the value of a system property must not travel
     * that far. So an agent is named by its file alone, without its directory, and its options are
     * replaced by {@code <hidden>}. Every other argument is cut to its name.</p>
     *
     * @param argument one JVM argument
     * @return the argument, reduced to what identifies it
     */
    public static String describeArgument(final String argument) {
        for (final String agent : java.util.List.of("-javaagent:", "-agentpath:", "-agentlib:")) {
            if (argument.startsWith(agent)) {
                final String specification = argument.substring(agent.length());
                final int options = specification.indexOf('=');
                final String path = (options < 0 ? specification : specification.substring(0, options)).replace('\\', '/');
                return agent + path.substring(path.lastIndexOf('/') + 1) + (options < 0 ? "" : "=<hidden>");
            }
        }
        if (argument.startsWith("-Xrun")) {
            final int options = argument.indexOf(':');
            return options < 0 ? argument : argument.substring(0, options) + ":<hidden>";
        }
        // For example -Dname=value, -Xbootclasspath/a:path, and --patch-module=module=path.
        int end = argument.length();
        for (final char separator : new char[] {'=', ':'}) {
            final int index = argument.indexOf(separator);
            if (index >= 0 && index < end) {
                end = index;
            }
        }
        return argument.substring(0, end);
    }

    /**
     * Returns whether the Triumph agent is the first agent of a JVM with these arguments, and nothing
     * among them loads or replaces classes before it.
     *
     * <p>The build plugin checks the command line of the application with the same rule, so that a
     * launch that it accepts is one that the agent trusts.</p>
     *
     * @param arguments JVM arguments, in command line order
     * @return whether the agent can vouch for the classes that this JVM loads
     */
    public static boolean soleStartupAgent(final java.util.List<String> arguments) {
        return startupArgumentsBlocker(arguments).isEmpty();
    }

    /**
     * Explains why {@link #soleStartupAgent(java.util.List)} rejects the arguments.
     *
     * @param arguments JVM arguments, in command line order. The JVM puts the options of
     *     {@code JAVA_TOOL_OPTIONS} and {@code JDK_JAVA_OPTIONS} before those of the command line
     * @return the reason, or empty when the arguments are accepted. It names arguments as
     *     {@link #describeArgument(String)} does, so it holds no agent options, property values, or paths
     */
    public static java.util.Optional<String> startupArgumentsBlocker(final java.util.List<String> arguments) {
        final var agents = arguments.stream().filter(argument -> argument.startsWith("-javaagent:")).toList();
        if (agents.isEmpty()) {
            return java.util.Optional.of("the JVM arguments name no -javaagent");
        }
        for (final String argument : arguments) {
            if (nativeAgentUnsafe(argument) || argument.startsWith("-Xrun")) {
                return java.util.Optional.of("the native agent " + describeArgument(argument)
                    + " starts before every Java agent");
            }
            if (argument.startsWith("-Xbootclasspath") || argument.startsWith("--patch-module")
                || argument.startsWith("--upgrade-module-path")) {
                return java.util.Optional.of(describeArgument(argument) + " replaces classes of the JDK");
            }
            if (startupHookArgument(argument)) {
                return java.util.Optional.of(describeArgument(argument) + " replaces a JVM service during startup");
            }
        }
        final String first = agents.getFirst();
        final String specification = first.substring("-javaagent:".length());
        final int options = specification.indexOf('=');
        final String path = options < 0 ? specification : specification.substring(0, options);
        try (var jar = new java.util.jar.JarFile(path)) {
            final var manifest = jar.getManifest();
            if (manifest != null && TriumphAgent.class.getName().equals(
                manifest.getMainAttributes().getValue("Premain-Class"))) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of("another Java agent starts before the Triumph agent ("
                + describeArgument(first) + "). The Triumph agent must be the first -javaagent. An agent from"
                + " JAVA_TOOL_OPTIONS or JDK_JAVA_OPTIONS always starts before those of the command line");
        } catch (final java.io.IOException | RuntimeException failure) {
            // The failure is not repeated either: its message has the whole path of the agent.
            return java.util.Optional.of("the first Java agent can't be read (" + describeArgument(first) + ")");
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

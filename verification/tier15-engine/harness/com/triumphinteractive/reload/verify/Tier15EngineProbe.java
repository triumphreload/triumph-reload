package com.triumphinteractive.reload.verify;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import javax.tools.ToolProvider;
import com.triumphinteractive.reload.agent.CapabilityDetector;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;

/** Runs the real reload engine against a structural method addition. */
public final class Tier15EngineProbe {
    private Tier15EngineProbe() {
    }

    /**
     * Compiles version one, loads an instance, then asks the engine to compile and apply version two.
     *
     * @param args probe root followed by an isolated work directory
     * @throws Exception when probe setup or reflective verification fails
     */
    public static void main(final String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected probe root and work directory");
        }
        final Path probeRoot = Path.of(args[0]).toAbsolutePath().normalize();
        final Path work = Path.of(args[1]).toAbsolutePath().normalize();
        final Path sourceRoot = work.resolve("src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path classes = work.resolve("classes");
        Files.createDirectories(source.getParent());
        Files.createDirectories(classes);
        Files.copy(probeRoot.resolve("v1/example/Reloadable.java"), source, StandardCopyOption.REPLACE_EXISTING);
        final int compilationExit = ToolProvider.getSystemJavaCompiler().run(
            null, null, null, "-d", classes.toString(), source.toString());
        if (compilationExit != 0) {
            throw new IllegalStateException("Initial compilation failed with exit " + compilationExit);
        }

        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {classes.toUri().toURL()},
            Tier15EngineProbe.class.getClassLoader())) {
            final Class<?> loadedType = Class.forName("example.Reloadable", true, loader);
            final Object instance = loadedType.getConstructor().newInstance();
            final String before = (String) loadedType.getMethod("message").invoke(instance);
            Files.copy(probeRoot.resolve("v2/example/Reloadable.java"), source, StandardCopyOption.REPLACE_EXISTING);
            final EngineConfig config = new EngineConfig(
                List.of(sourceRoot), classes, Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            final ReloadOutcome outcome;
            try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { })) {
                outcome = engine.reloadNow(List.of(source));
            }

            final boolean enhanced = CapabilityDetector.detect().enhancedRedefinitionSupported();
            System.out.println("vm.vendor=" + System.getProperty("java.vm.vendor"));
            System.out.println("vm.version=" + System.getProperty("java.vm.version"));
            System.out.println("enhancedRedefinitionSupported=" + enhanced);
            System.out.println("before=" + before);
            System.out.println("outcome tier=" + outcome.tier() + " applied=" + outcome.applied()
                + " detail=" + outcome.detail());
            System.out.println("after=" + loadedType.getMethod("message").invoke(instance));
            System.out.println("origin=" + loadedType.getMethod("origin").invoke(instance));
            System.out.println("preservedState=" + loadedType.getMethod("preservedState").invoke(instance));
            if (enhanced) {
                System.out.println("addedMethod=" + loadedType.getMethod("addedMethod").invoke(instance));
                System.out.println("addedDefaults=" + loadedType.getMethod("addedDefaults").invoke(instance));
                System.out.println("parameterMethod=" + loadedType
                    .getMethod("methodWithParameters", String.class, int.class, String[].class)
                    .invoke(instance, "object", 9, new String[] {"array"}));
                loadedType.getMethod("addedVoidMethod", Object.class).invoke(instance, "void-updated-object");
                System.out.println("voidMethod=" + loadedType.getMethod("addedDefaults").invoke(instance));
                System.out.println("staticMethod=" + loadedType.getMethod("addedStaticMethod", long.class, Object.class)
                    .invoke(null, 11L, "static-object"));
                if (!outcome.applied() || !"IN_PLACE_ENHANCED".equals(outcome.tier().name())) {
                    throw new AssertionError("Enhanced runtime did not apply Tier 1.5");
                }
            } else if (outcome.applied() || !"CONTEXT_REBUILD".equals(outcome.tier().name())) {
                throw new AssertionError("Stock runtime did not escalate the structural change");
            }
            System.out.println("VERDICT: engine routing behaved as detected capability requires");
        }
    }
}

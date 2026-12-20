package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;

final class ReloadEngineEnhancedPresentedSourcesTest {
    @TempDir Path directory;

    @Test
    void enhancedRedefinitionPresentsOnlyChangedSourceExcludingByteIdenticalBystander() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path target = Files.writeString(root.resolve("Target.java"),
            "public class Target { public String value() { return \"v1\"; } }");
        final Path bystander = Files.writeString(root.resolve("Bystander.java"),
            "public class Bystander { public String read(Target t) { return t.value(); } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, bystander), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedTarget = Class.forName("Target", true, loader);
            final Class<?> loadedBystander = Class.forName("Bystander", true, loader);
            final List<Path> observedAfter = new ArrayList<>();
            final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
                    observedAfter.addAll(changedSources);
                    return PostRedefinitionOutcome.success(Duration.ZERO, "ok");
                }
            };
            final EngineConfig config = new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() {}, Optional.empty(),
                Optional.empty(), Optional.of(handler), () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, cl) -> name.equals("Target") ? Optional.of(loadedTarget)
                    : name.equals("Bystander") ? Optional.of(loadedBystander) : Optional.empty())) {
                Files.writeString(target,
                    "public class Target { private String marker; public String value() { return \"v2\"; } }");
                final ReloadOutcome outcome = engine.reloadNow(List.of(target));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier(), outcome::detail);
                assertEquals(List.of(target.toAbsolutePath().normalize()), observedAfter);
            }
        }
    }

    @Test
    void enhancedRedefinitionIncludesUnloadedSourceWhoseNormalizedOutputChanged() throws Exception {
        final Path root = Files.createDirectories(directory.resolve("src"));
        final Path output = directory.resolve("classes");
        final Path target = Files.writeString(root.resolve("Target.java"),
            "public class Target { public static final String CONST = \"v1\"; public String value() { return CONST; } }");
        final Path unloaded = Files.writeString(root.resolve("UnloadedReferencer.java"),
            "public class UnloadedReferencer { public String read() { return Target.CONST; } }");
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(target, unloaded), output).success());
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[] {output.toUri().toURL()}, null)) {
            final Class<?> loadedTarget = Class.forName("Target", true, loader);
            final List<Path> observedAfter = new ArrayList<>();
            final PostRedefinitionHandler handler = new PostRedefinitionHandler() {
                @Override
                public PostRedefinitionOutcome afterRedefinition(final List<Path> changedSources) {
                    observedAfter.addAll(changedSources);
                    return PostRedefinitionOutcome.success(Duration.ZERO, "ok");
                }
            };
            final EngineConfig config = new EngineConfig(List.of(root), output,
                Duration.ofMillis(10), Duration.ofMillis(10), loader)
                .withEnhancedRedefinitionPolicy(request -> true);
            try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() {}, Optional.empty(),
                Optional.empty(), Optional.of(handler), () -> true,
                replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
                (name, cl) -> name.equals("Target") ? Optional.of(loadedTarget) : Optional.empty())) {
                Files.writeString(target,
                    "public class Target { private String marker; public static final String CONST = \"v2\"; public String value() { return CONST; } }");
                final ReloadOutcome outcome = engine.reloadNow(List.of(target));
                assertTrue(outcome.applied(), outcome::detail);
                assertEquals(ReloadTier.IN_PLACE_ENHANCED, outcome.tier(), outcome::detail);
                assertEquals(Set.of(target.toAbsolutePath().normalize(), unloaded.toAbsolutePath().normalize()),
                    Set.copyOf(observedAfter));
            }
        }
    }
}

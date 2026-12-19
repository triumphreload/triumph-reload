package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

final class EngineConfigTest {
    @Test
    void remainsTheOriginalSixComponentRecordWithCanonicalConstructor() throws Exception {
        assertTrue(EngineConfig.class.isRecord());
        assertEquals(
            List.of(
                "sourceRoots", "outputDirectory", "pollInterval", "quietPeriod",
                "targetClassLoader", "enhancedRedefinitionPolicy"),
            java.util.Arrays.stream(EngineConfig.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList());
        assertEquals(
            List.of(List.class, Path.class, Duration.class, Duration.class,
                ClassLoader.class, EnhancedRedefinitionPolicy.class),
            java.util.Arrays.stream(EngineConfig.class.getRecordComponents())
                .map(RecordComponent::getType)
                .toList());

        final ClassLoader loader = getClass().getClassLoader();
        final EnhancedRedefinitionPolicy policy = request -> true;
        final EngineConfig config = EngineConfig.class.getConstructor(
            List.class, Path.class, Duration.class, Duration.class,
            ClassLoader.class, EnhancedRedefinitionPolicy.class).newInstance(
                List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2),
                Duration.ofMillis(3), loader, policy);

        assertSame(loader, config.targetClassLoader());
        assertSame(policy, config.enhancedRedefinitionPolicy());
    }

    @Test
    void suppliesDocumentedDefaults() {
        final EngineConfig config = EngineConfig.of(List.of(Path.of("src")), Path.of("classes"));

        assertEquals(Duration.ofMillis(300), config.pollInterval());
        assertEquals(Duration.ofMillis(75), config.quietPeriod());
        assertEquals(ReloadEngine.class.getClassLoader(), config.targetClassLoader());
        assertFalse(config.enhancedRedefinitionPolicy().allows(null));
    }

    @Test
    void oldConstructorDeniesEnhancedRedefinitionAndCopyPreservesAllFields() {
        final ClassLoader loader = getClass().getClassLoader();
        final EngineConfig original = new EngineConfig(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3), loader);
        final EnhancedRedefinitionPolicy policy = request -> true;

        final EngineConfig copied = original.withEnhancedRedefinitionPolicy(policy);

        assertEquals(original.sourceRoots(), copied.sourceRoots());
        assertEquals(original.outputDirectory(), copied.outputDirectory());
        assertEquals(original.pollInterval(), copied.pollInterval());
        assertEquals(original.quietPeriod(), copied.quietPeriod());
        assertSame(original.targetClassLoader(), copied.targetClassLoader());
        assertSame(policy, copied.enhancedRedefinitionPolicy());
        assertFalse(original.enhancedRedefinitionPolicy().allows(null));
        assertThrows(NullPointerException.class, () -> original.withEnhancedRedefinitionPolicy(null));
    }

    @Test
    void dynamicallySuppliesTargetClassLoaderToTheEngineAndCopyPreservesSupplier() {
        final ClassLoader loaderA = new ClassLoader() { };
        final ClassLoader loaderB = new ClassLoader() { };
        final AtomicReference<ClassLoader> activeLoader = new AtomicReference<>(loaderA);
        final EngineConfig original = EngineConfig.of(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3),
            activeLoader::get);

        assertSame(loaderA, original.resolveTargetClassLoader());
        activeLoader.set(loaderB);
        assertSame(loaderB, original.resolveTargetClassLoader());
        assertSame(loaderB, original.withEnhancedRedefinitionPolicy(request -> true).resolveTargetClassLoader());
        assertSame(loaderB, EngineConfig.of(List.of(Path.of("src")), Path.of("classes"))
            .withTargetClassLoaderSupplier(activeLoader::get).resolveTargetClassLoader());
    }

    @Test
    void fixedTargetLoadersUseValueEqualityAndIdentityHashing() {
        final ClassLoader loader = new ClassLoader() { };
        final EngineConfig first = new EngineConfig(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3), loader);
        final EngineConfig second = new EngineConfig(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3), loader);
        final EngineConfig differentLoader = new EngineConfig(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3),
            new ClassLoader() { });

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertNotEquals(first, differentLoader);
        assertEquals(first, first.withEnhancedRedefinitionPolicy(first.enhancedRedefinitionPolicy()));
    }

    @Test
    void dynamicTargetLoadersUseSupplierIdentityWithoutResolvingItForValueMethods() {
        final AtomicInteger invocations = new AtomicInteger();
        final Supplier<ClassLoader> supplier = () -> {
            invocations.incrementAndGet();
            return getClass().getClassLoader();
        };
        final EngineConfig first = EngineConfig.of(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3), supplier);
        final EngineConfig second = EngineConfig.of(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3), supplier);
        final EngineConfig differentSupplier = EngineConfig.of(
            List.of(Path.of("src")), Path.of("classes"), Duration.ofMillis(2), Duration.ofMillis(3),
            () -> getClass().getClassLoader());

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertEquals(first, first.withEnhancedRedefinitionPolicy(first.enhancedRedefinitionPolicy()));
        assertNotEquals(first, differentSupplier);
        assertEquals(0, invocations.get());
        first.toString();
        assertEquals(0, invocations.get());
        assertSame(getClass().getClassLoader(), first.resolveTargetClassLoader());
        assertEquals(1, invocations.get());
    }

    @Test
    void rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class,
            () -> EngineConfig.of(List.of(), Path.of("classes")));
        assertThrows(IllegalArgumentException.class,
            () -> new EngineConfig(
                List.of(Path.of("src")),
                Path.of("classes"),
                Duration.ZERO,
                Duration.ofMillis(1),
                getClass().getClassLoader()));
        assertThrows(NullPointerException.class,
            () -> new EngineConfig(
                List.of(Path.of("src")),
                Path.of("classes"),
                Duration.ofMillis(1),
                Duration.ofMillis(1),
                (ClassLoader) null));
        assertThrows(NullPointerException.class,
            () -> new EngineConfig(
                List.of(Path.of("src")),
                Path.of("classes"),
                Duration.ofMillis(1),
                Duration.ofMillis(1),
                getClass().getClassLoader(),
                null));
    }
}

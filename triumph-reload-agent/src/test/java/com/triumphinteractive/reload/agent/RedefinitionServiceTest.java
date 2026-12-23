package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RedefinitionServiceTest {
    private static final String SAMPLE = Sample.class.getName();
    private static final String OTHER = Other.class.getName();

    @Test
    void absentInstrumentationReturnsCleanFailure() {
        final RedefinitionResult result = new RedefinitionService().redefine(Map.of(String.class, new byte[] {0}));

        assertFalse(result.success());
        assertTrue(result.failureReason().contains("Instrumentation is unavailable"));
    }

    @Test
    void internalJvmtiErrorIsAFailedResultThatNamesTheClassAndTheCause() {
        final AtomicInteger attempts = new AtomicInteger();
        final RedefinitionService service = new RedefinitionService(() -> Optional.of(rejectingInstrumentation(() -> {
            attempts.incrementAndGet();
            return new InternalError("class redefinition failed: JVMTI error 113");
        })));

        final RedefinitionResult result = service.redefine(Map.of(Sample.class, new byte[] {0}));

        assertFalse(result.success());
        assertEquals(0, result.classCount());
        assertEquals(1, attempts.get());
        assertTrue(result.failureReason().contains("internal JVMTI error"), result::failureReason);
        assertTrue(result.failureReason().contains("JVMTI error 113"), result::failureReason);
        assertTrue(result.failureReason().contains(SAMPLE), result::failureReason);
        assertTrue(result.failureReason().contains("CONTEXT_REBUILD"), result::failureReason);
    }

    @Test
    void rejectedRequestExceptionIsAFailedResult() {
        final RedefinitionService service = new RedefinitionService(() -> Optional.of(rejectingInstrumentation(
            () -> new IllegalArgumentException("invalid class definition"))));

        final RedefinitionResult result = service.redefine(Map.of(Sample.class, new byte[] {0}));

        assertFalse(result.success());
        assertTrue(result.failureReason().contains("IllegalArgumentException: invalid class definition"),
            result::failureReason);
    }

    @Test
    void failingJvmErrorsStillPropagate() {
        for (final Error fatal : List.of(new OutOfMemoryError("injected"), new StackOverflowError("injected"))) {
            final RedefinitionService service = new RedefinitionService(
                () -> Optional.of(rejectingInstrumentation(() -> fatal)));

            assertSame(fatal, org.junit.jupiter.api.Assertions.assertThrows(fatal.getClass(),
                () -> service.redefine(Map.of(Sample.class, new byte[] {0}))));
        }
    }

    private static Instrumentation rejectingInstrumentation(final java.util.function.Supplier<Throwable> rejection) {
        return (Instrumentation) Proxy.newProxyInstance(
            RedefinitionServiceTest.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("isModifiableClass")) {
                    return true;
                }
                if (method.getName().equals("redefineClasses")) {
                    throw rejection.get();
                }
                throw new UnsupportedOperationException(method.getName());
            });
    }

    @Test
    void batchLookupTakesOneSnapshotAndMatchesExactDefiningLoader() throws Exception {
        final URL location = RedefinitionServiceTest.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader first = new URLClassLoader(new URL[] {location}, null);
             URLClassLoader second = new URLClassLoader(new URL[] {location}, null)) {
            final Class<?> firstSample = Class.forName(SAMPLE, false, first);
            final Class<?> secondSample = Class.forName(SAMPLE, false, second);
            final Class<?> secondOther = Class.forName(OTHER, false, second);
            final List<Class<?>> loaded = new CopyOnWriteArrayList<>(List.of(firstSample, secondSample, secondOther));
            final AtomicInteger snapshots = new AtomicInteger();
            final RedefinitionService service = new RedefinitionService(
                () -> Optional.of(countingInstrumentation(loaded, snapshots)));

            final Map<String, Class<?>> fromFirst = service.findLoadedClasses(Set.of(SAMPLE, OTHER, "absent.Name"), first);
            final Map<String, Class<?>> fromSecond = service.findLoadedClasses(Set.of(SAMPLE, OTHER), second);

            assertEquals(2, snapshots.get());
            assertEquals(Set.of(SAMPLE), fromFirst.keySet());
            assertSame(firstSample, fromFirst.get(SAMPLE));
            assertSame(secondSample, fromSecond.get(SAMPLE));
            assertSame(secondOther, fromSecond.get(OTHER));
            assertEquals(Optional.of(secondSample), service.findLoadedClass(SAMPLE, second));
            assertEquals(3, snapshots.get());
            assertEquals(Map.of(), service.findLoadedClasses(Set.of(), first));
            assertEquals(Map.of(), service.findLoadedClasses(Set.of(SAMPLE), null));
            assertEquals(3, snapshots.get());
        }
    }

    @Test
    void directLookupSkipsEnumerationOnlyForCompleteExactMatches() throws Exception {
        final var lookup = DefinedClassBytes.class.getDeclaredField("findLoadedClass");
        lookup.setAccessible(true);
        final Object previous = lookup.get(null);
        try (LookupLoader loader = new LookupLoader()) {
            lookup.set(null, MethodHandles.lookup().findStatic(RedefinitionServiceTest.class, "lookupInLoader",
                MethodType.methodType(Class.class, ClassLoader.class, String.class)));
            final Class<?> sample = Class.forName(SAMPLE, false, loader);
            final List<Class<?>> loaded = new CopyOnWriteArrayList<>(List.of(sample, String.class));
            final AtomicInteger snapshots = new AtomicInteger();
            final RedefinitionService service = new RedefinitionService(
                () -> Optional.of(countingInstrumentation(loaded, snapshots)));

            assertSame(sample, service.findLoadedClass(SAMPLE, loader).orElseThrow());
            assertEquals(0, snapshots.get());
            assertEquals(Map.of(SAMPLE, sample), service.findLoadedClasses(Set.of(SAMPLE, OTHER), loader));
            assertEquals(1, snapshots.get());
            assertNull(loader.peek(OTHER), "Lookup must not load an available class");

            final Class<?> other = Class.forName(OTHER, false, loader);
            loaded.add(other);
            assertEquals(Map.of(SAMPLE, sample, OTHER, other), service.findLoadedClasses(Set.of(SAMPLE, OTHER), loader));
            assertEquals(1, snapshots.get(), "A previous miss must not be cached");

            Class.forName("java.lang.String", false, loader);
            assertSame(String.class, loader.peek("java.lang.String"));
            assertEquals(Map.of(SAMPLE, sample), service.findLoadedClasses(Set.of(SAMPLE, "java.lang.String"), loader));
            assertEquals(2, snapshots.get());

            loader.failLookup = true;
            assertSame(sample, service.findLoadedClass(SAMPLE, loader).orElseThrow());
            assertEquals(3, snapshots.get());
        } finally {
            lookup.set(null, previous);
        }
    }

    private static Class<?> lookupInLoader(final ClassLoader loader, final String name) {
        return ((LookupLoader) loader).peek(name);
    }

    private static final class LookupLoader extends URLClassLoader {
        private boolean failLookup;

        LookupLoader() {
            super(new URL[] {RedefinitionServiceTest.class.getProtectionDomain().getCodeSource().getLocation()}, null);
        }

        Class<?> peek(final String name) {
            if (failLookup) {
                throw new IllegalStateException("lookup unavailable");
            }
            return findLoadedClass(name);
        }
    }

    @Test
    void freshLookupObservesClassLoadedAfterEarlierSnapshot() throws Exception {
        final URL location = RedefinitionServiceTest.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {location}, null)) {
            final List<Class<?>> loaded = new CopyOnWriteArrayList<>();
            final AtomicInteger snapshots = new AtomicInteger();
            final RedefinitionService service = new RedefinitionService(
                () -> Optional.of(countingInstrumentation(loaded, snapshots)));

            assertEquals(Map.of(), service.findLoadedClasses(Set.of(SAMPLE), loader));
            final Class<?> late = Class.forName(SAMPLE, false, loader);
            loaded.add(late);

            assertSame(late, service.findLoadedClasses(Set.of(SAMPLE), loader).get(SAMPLE));
            assertEquals(2, snapshots.get());
        }
    }

    private static Instrumentation countingInstrumentation(final List<Class<?>> loaded, final AtomicInteger snapshots) {
        return (Instrumentation) Proxy.newProxyInstance(
            RedefinitionServiceTest.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("getAllLoadedClasses")) {
                    snapshots.incrementAndGet();
                    return loaded.toArray(Class<?>[]::new);
                }
                throw new UnsupportedOperationException(method.getName());
            });
    }

    static final class Sample {
    }

    static final class Other {
    }
}

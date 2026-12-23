package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class DefinedClassBytesTest {
    private MethodHandle previousLookup;
    private static int lookups;

    @BeforeEach
    void simulateFirstDefinitionCallback() throws Exception {
        lookups = 0;
        final var field = DefinedClassBytes.class.getDeclaredField("findLoadedClass");
        field.setAccessible(true);
        previousLookup = (MethodHandle) field.get(null);
        field.set(null, MethodHandles.lookup().findStatic(DefinedClassBytesTest.class,
            "firstDefinition", MethodType.methodType(Class.class, ClassLoader.class, String.class)));
    }

    private static Class<?> firstDefinition(final ClassLoader loader, final String name) {
        lookups++;
        assertFalse(Thread.holdsLock(DefinedClassBytes.class));
        return null;
    }

    @AfterEach
    void restoreLookup() throws Exception {
        final var field = DefinedClassBytes.class.getDeclaredField("findLoadedClass");
        field.setAccessible(true);
        field.set(null, previousLookup);
    }

    @Test
    void batchCommitChecksSkippedCompanionsBeforeRetainingAnyReplacement() throws Exception {
        final Class<?> type = type();
        final Class<?> companion = type();
        DefinedClassBytes.committed(type, new byte[] {1});
        final var epochs = java.util.Map.of(type, DefinedClassBytes.invalidationEpoch(type),
            companion, DefinedClassBytes.invalidationEpoch(companion));
        final byte[] replacement = {2};
        assertEquals(DefinedClassBytes.CommitStatus.COMMITTED,
            DefinedClassBytes.commitBatch(java.util.Map.of(type, replacement), epochs));
        replacement[0] = 9;
        assertArrayEquals(new byte[] {2}, DefinedClassBytes.get(type).orElseThrow());
        DefinedClassBytes.invalidated(companion);
        assertEquals(DefinedClassBytes.CommitStatus.INVALIDATED,
            DefinedClassBytes.commitBatch(java.util.Map.of(type, new byte[] {3}), epochs));
        assertArrayEquals(new byte[] {2}, DefinedClassBytes.get(type).orElseThrow());
        assertTrue(DefinedClassBytes.get(companion).isEmpty());
    }

    @Test
    void singleDefinitionPromotesWithoutInstrumentationAndOwnsReturnedBytes() throws Exception {
        final Class<?> type = type();
        final byte[] bytes = {1, 2};
        observe(type, bytes);
        assertArrayEquals(bytes, DefinedClassBytes.get(type).orElseThrow());
        DefinedClassBytes.get(type).orElseThrow()[0] = 9;
        assertArrayEquals(bytes, DefinedClassBytes.get(type).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void identicalDuplicateDefinitionMakesEvidenceUnknown(final boolean promoted) throws Exception {
        repeated(promoted, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void differentDuplicateDefinitionMakesEvidenceUnknown(final boolean promoted) throws Exception {
        repeated(promoted, true);
    }

    private void repeated(final boolean promoted, final boolean different) throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        if (promoted) { assertTrue(DefinedClassBytes.get(type).isPresent()); }
        observe(type, new byte[] {(byte) (different ? 2 : 1)});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
        observe(type, new byte[] {1});
        assertTrue(DefinedClassBytes.get(type).isEmpty(), "Repeated attempts permanently invalidate recorder evidence");
        DefinedClassBytes.committed(type, new byte[] {3});
        assertArrayEquals(new byte[] {3}, DefinedClassBytes.get(type).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ineligibleAttemptsInvalidatePendingAndPromotedEvidence(final boolean promoted) throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        if (promoted) { assertTrue(DefinedClassBytes.get(type).isPresent()); }
        DefinedClassBytes.observe(type.getClassLoader(), type.getName(), null, new byte[] {2});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
        observe(type, new byte[] {3});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
    }

    @Test
    void installationSnapshotExcludesAlreadyLoadedDefinitions() throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        DefinedClassBytes.excludeLoaded(new Class<?>[] {type});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
        observe(type, new byte[] {2});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
    }

    @Test
    void redefinitionInvalidatesRatherThanAssumingUncommittedBytesAreLive() throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        assertTrue(DefinedClassBytes.get(type).isPresent());
        ClassBytesCache.agentCache().transformer().transform(type.getClassLoader(), type.getName(), type,
            type.getProtectionDomain(), new byte[] {2});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
        DefinedClassBytes.committed(type, new byte[] {3});
        assertArrayEquals(new byte[] {3}, DefinedClassBytes.get(type).orElseThrow());
    }

    @Test
    void ownedRedefinitionRequiresExactClassAndSubmittedBase() throws Exception {
        final Class<?> type = type();
        final Class<?> other = type();
        observe(type, new byte[] {1});
        observe(other, new byte[] {1});
        final var previous = DefinedClassBytes.beginRedefinition(java.util.Map.of(type, new byte[] {2}));
        try {
            DefinedClassBytes.redefining(type, new byte[] {2});
            assertArrayEquals(new byte[] {1}, DefinedClassBytes.get(type).orElseThrow());
            DefinedClassBytes.redefining(other, new byte[] {2});
            assertTrue(DefinedClassBytes.get(other).isEmpty());
            DefinedClassBytes.redefining(type, new byte[] {3});
            assertTrue(DefinedClassBytes.get(type).isEmpty());
        } finally {
            DefinedClassBytes.endRedefinition(previous);
        }
    }

    @Test
    void foreignInvalidationAfterOwnedSuccessCannotBeOverwrittenByCommit() throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        final var previous = DefinedClassBytes.beginRedefinition(java.util.Map.of(type, new byte[] {2}));
        try {
            DefinedClassBytes.redefining(type, new byte[] {2});
            final Thread foreign = new Thread(() -> DefinedClassBytes.redefining(type, new byte[] {3}));
            foreign.start();
            foreign.join();
            DefinedClassBytes.committed(type, new byte[] {2});
            assertTrue(DefinedClassBytes.get(type).isEmpty(), "Foreign invalidation must win over outstanding commit");
        } finally {
            DefinedClassBytes.endRedefinition(previous);
        }
    }

    @Test
    void ineligibleAttemptHistoryDoesNotEvictPendingApplicationBytes() throws Exception {
        final Class<?> type = type();
        observe(type, new byte[] {1});
        for (int index = 0; index <= ClassBytesCache.DEFAULT_MAX_ENTRIES; index++) {
            DefinedClassBytes.observe(type.getClassLoader(), "dependency.Type" + index, null, new byte[] {2});
        }
        assertArrayEquals(new byte[] {1}, DefinedClassBytes.get(type).orElseThrow());
    }

    @Test
    void observedNameHistorySaturatesPermanentlyWithoutEvictingNames() {
        final var history = new DefinedClassBytes.ObservationHistory(2);
        assertTrue(history.first("first"));
        assertTrue(history.first("second"));
        assertFalse(history.saturated(), "A history that is exactly full has refused nothing yet");
        for (int index = 0; index < 100; index++) { assertFalse(history.first("later" + index)); }
        assertTrue(history.saturated());
        assertFalse(history.first("first"));
        assertEquals(2, history.size());
    }

    @Test
    void saturatedHistoryWarnsOnceAndLeavesLaterDefinitionsWithoutEvidence() throws Exception {
        final Class<?> type = type();
        final ClassLoader loader = type.getClassLoader();
        final java.io.PrintStream previous = System.err;
        final var captured = new java.io.ByteArrayOutputStream();
        DefinedClassBytes.SATURATION_WARNING.set(false);
        System.setErr(new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            // Library classes are ineligible, but each one still takes a place in the loader's history.
            for (int index = 0; index < DefinedClassBytes.OBSERVATION_LIMIT; index++) {
                DefinedClassBytes.observe(loader, "library.Type" + index, null, new byte[] {1});
            }
            assertEquals("", captured.toString(java.nio.charset.StandardCharsets.UTF_8),
                "A full history that no later class needs is not a problem yet");

            observe(type, new byte[] {1});
            assertTrue(DefinedClassBytes.get(type).isEmpty(),
                "A class beyond the limit must have unknown evidence, so that its first edit rebuilds");
            final Class<?> other = type();
            for (int index = 0; index <= DefinedClassBytes.OBSERVATION_LIMIT; index++) {
                DefinedClassBytes.observe(other.getClassLoader(), "library.Type" + index, null, new byte[] {1});
            }
            observe(other, new byte[] {1});
            assertTrue(DefinedClassBytes.get(other).isEmpty());
        } finally {
            System.setErr(previous);
        }
        final String warnings = captured.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(1, warnings.split("definition evidence history is full", -1).length - 1, warnings);
        assertTrue(warnings.contains("50000 class names"), warnings);
        assertTrue(warnings.contains("live definition evidence is UNKNOWN"), warnings);
        assertTrue(warnings.contains("rebuilds the application context"), warnings);

        // A reload that commits its own bytes gives the class evidence again.
        DefinedClassBytes.committed(type, new byte[] {2});
        assertArrayEquals(new byte[] {2}, DefinedClassBytes.get(type).orElseThrow());
    }

    @Test
    void firstIneligibleAttemptSkipsJvmLookupButStillExcludesLaterEligibleBytes() throws Exception {
        final Class<?> type = type();
        DefinedClassBytes.observe(type.getClassLoader(), type.getName(), null, new byte[] {1});
        assertEquals(0, lookups, "A first ineligible attempt has no evidence to preserve or invalidate");
        observe(type, new byte[] {2});
        assertTrue(DefinedClassBytes.get(type).isEmpty(), "The ineligible attempt must remain in exclusion history");
    }

    @Test
    void unavailableLookupRefusesFirstEvidence() throws Exception {
        final var field = DefinedClassBytes.class.getDeclaredField("findLoadedClass");
        field.setAccessible(true);
        field.set(null, null);
        final Class<?> type = type();
        observe(type, new byte[] {1});
        assertTrue(DefinedClassBytes.get(type).isEmpty());
    }

    @Test
    void pendingDefinitionsRespectByteBudgetAndTransferOwnership() {
        final ClassBytesCache cache = new ClassBytesCache(10, 4);
        cache.record(getClass().getClassLoader(), "first", new byte[] {1, 2, 3});
        cache.record(getClass().getClassLoader(), "second", new byte[] {4, 5, 6});
        assertEquals(1, cache.size());
        assertTrue(cache.get(getClass().getClassLoader(), "first").isEmpty());
        assertArrayEquals(new byte[] {4, 5, 6}, cache.take(getClass().getClassLoader(), "second"));
        assertEquals(0, cache.size());
    }

    @Test
    void retentionEvictsTheLeastRecentlyUsedClassAndNeverTheNewest() {
        final var retained = new DefinedClassBytes.RetainedBytes(3, 100);
        retained.put(String.class, new byte[] {1});
        retained.put(Integer.class, new byte[] {2});
        retained.put(Long.class, new byte[] {3});
        assertArrayEquals(new byte[] {1}, retained.get(String.class));

        retained.put(Short.class, new byte[] {4});
        assertFalse(retained.contains(Integer.class), "Integer was used least recently");
        retained.put(Byte.class, new byte[] {5});
        assertFalse(retained.contains(Long.class));

        assertTrue(retained.contains(String.class));
        assertTrue(retained.contains(Short.class));
        assertTrue(retained.contains(Byte.class));
        assertEquals(3, retained.size());
        assertEquals(3, retained.totalBytes());
    }

    @Test
    void retentionEvictsInOrderUntilTheNewestClassFitsTheByteLimit() {
        final var retained = new DefinedClassBytes.RetainedBytes(100, 10);
        retained.put(String.class, new byte[4]);
        retained.put(Integer.class, new byte[4]);
        retained.put(Long.class, new byte[2]);
        assertEquals(10, retained.totalBytes());

        retained.put(Short.class, new byte[7]);

        assertFalse(retained.contains(String.class));
        assertFalse(retained.contains(Integer.class));
        assertTrue(retained.contains(Long.class));
        assertTrue(retained.contains(Short.class));
        assertEquals(9, retained.totalBytes());
    }

    @Test
    void retentionCountsOnlyTheCurrentBytesOfAReplacedClass() {
        final var retained = new DefinedClassBytes.RetainedBytes(100, 10);
        retained.put(String.class, new byte[4]);
        retained.put(Integer.class, new byte[4]);

        retained.put(String.class, new byte[6]);
        assertEquals(10, retained.totalBytes());
        assertEquals(2, retained.size());
        retained.put(String.class, new byte[1]);
        assertEquals(5, retained.totalBytes());

        retained.put(Long.class, new byte[6]);
        assertFalse(retained.contains(Integer.class), "replacing String made it newer than Integer");
        assertTrue(retained.contains(String.class));

        retained.remove(String.class);
        retained.remove(String.class);
        assertEquals(6, retained.totalBytes());
        retained.removeIf(type -> type == Long.class);
        assertEquals(0, retained.totalBytes());
        assertEquals(0, retained.size());
    }

    @Test
    void retentionDropsAClassThatAloneExceedsTheLimitWithoutEvictingOthers() {
        final var retained = new DefinedClassBytes.RetainedBytes(100, 10);
        retained.put(String.class, new byte[4]);
        retained.put(Integer.class, new byte[4]);

        retained.put(Integer.class, new byte[11]);

        assertTrue(retained.contains(String.class));
        assertFalse(retained.contains(Integer.class), "outdated bytes must not outlive the replacement");
        assertEquals(4, retained.totalBytes());
        retained.put(Long.class, new byte[10]);
        assertTrue(retained.contains(Long.class));
        assertEquals(10, retained.totalBytes());
    }

    @Test
    void retentionReleasesUnloadedClasses() throws Exception {
        final var retained = new DefinedClassBytes.RetainedBytes(100, 100);
        final var unloaded = retainUnreachableClass(retained);
        retained.put(String.class, new byte[4]);

        final long deadline = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
        while (retained.totalBytes() != 4 && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(20);
        }

        assertEquals(null, unloaded.get());
        assertEquals(4, retained.totalBytes());
        assertEquals(1, retained.size());
    }

    private static java.lang.ref.WeakReference<Class<?>> retainUnreachableClass(
        final DefinedClassBytes.RetainedBytes retained) throws Exception {
        final Class<?> type = type();
        retained.put(type, new byte[7]);
        return new java.lang.ref.WeakReference<>(type);
    }

    private static Class<?> type() throws Exception {
        return new DefinitionLoadingProbe.Loader().define(DefinitionLoadingProbe.bytes("probe/Single"));
    }

    private static void observe(final Class<?> type, final byte[] bytes) {
        DefinedClassBytes.observe(type.getClassLoader(), type.getName(), type.getProtectionDomain(), bytes);
    }
}

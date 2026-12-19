package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IsolatedBaselinesTest {
    private static final byte[] TEXT = "class A {}".getBytes();
    private static final Map<String, byte[]> BYTES = Map.of("A", new byte[] {1, 2, 3});

    @TempDir
    Path output;

    private final ClassLoader loader = getClass().getClassLoader();
    private final Path source = Path.of("src/A.groovy");
    private IsolatedBaselines baselines;
    private IsolatedBaselines.OutputStamp stamp;

    @BeforeEach
    void offerBaseline() throws Exception {
        Files.write(output.resolve("A.class"), new byte[] {1, 2, 3});
        baselines = new IsolatedBaselines();
        stamp = IsolatedBaselines.OutputStamp.of(output);
        assertNotNull(stamp);
        assertTrue(baselines.offer(source, TEXT, loader, baselines.generation(), stamp, BYTES));
    }

    @Test
    void matchingEvidenceReturnsTheIsolatedBytes() {
        final Map<String, byte[]> found = baselines.lookup(source, TEXT.clone(), loader,
            () -> IsolatedBaselines.OutputStamp.of(output)).orElseThrow();
        assertArrayEquals(BYTES.get("A"), found.get("A"));
    }

    @Test
    void changedCommittedSourceIsIgnoredAndDropped() {
        assertTrue(baselines.lookup(source, "class A { int x }".getBytes(), loader, () -> stamp).isEmpty());
        assertFalse(baselines.contains(source));
        assertTrue(baselines.lookup(source, TEXT, loader, () -> stamp).isEmpty());
    }

    @Test
    void differentTargetLoaderIsIgnored() throws Exception {
        try (URLClassLoader other = new URLClassLoader(new URL[0], loader)) {
            assertTrue(baselines.lookup(source, TEXT, other, () -> stamp).isEmpty());
        }
    }

    @Test
    void changedPublishedOutputIsIgnored() throws Exception {
        Files.setLastModifiedTime(output.resolve("A.class"), FileTime.fromMillis(1_000L));
        assertTrue(baselines.lookup(source, TEXT, loader, () -> IsolatedBaselines.OutputStamp.of(output)).isEmpty());
    }

    @Test
    void addedPublishedClassIsIgnored() throws Exception {
        Files.write(output.resolve("B.class"), new byte[] {4});
        assertTrue(baselines.lookup(source, TEXT, loader, () -> IsolatedBaselines.OutputStamp.of(output)).isEmpty());
    }

    @Test
    void unreadableStampNeverMatches() {
        assertTrue(baselines.lookup(source, TEXT, loader, () -> null).isEmpty());
    }

    @Test
    void reloadInvalidatesEntriesAndRefusesLateOffersFromTheOldGeneration() {
        final long before = baselines.generation();
        baselines.invalidate();
        assertTrue(baselines.lookup(source, TEXT, loader, () -> stamp).isEmpty());
        assertFalse(baselines.offer(source, TEXT, loader, before, stamp, BYTES));
        assertFalse(baselines.contains(source));
    }

    @Test
    void cacheMissDoesNotScanPublishedOutput() {
        final java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
        assertTrue(baselines.lookup(Path.of("src/Missing.groovy"), TEXT, loader, () -> {
            scans.incrementAndGet();
            return IsolatedBaselines.OutputStamp.of(output);
        }).isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(0, scans.get());
    }
}

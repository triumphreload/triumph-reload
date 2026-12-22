package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.TransactionalResourcePublisher;

class ResourceOutputPublisherTest {
    @Test
    void publishesChangedResourceAndRollsBackOriginalBytes(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("application.yml");
        final Path output = outputRoot.resolve("application.yml");
        Files.writeString(source, "value: changed");
        Files.writeString(output, "value: original");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));

        final ResourcePublisher.PublishedResources publication = publisher.publish(List.of(source));

        assertEquals("value: changed", Files.readString(output));
        publication.rollback();
        assertEquals("value: original", Files.readString(output));
    }

    @Test
    void reportsThePublishedBytesAndDeletionsToTheEngine(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path written = Files.writeString(sourceRoot.resolve("application.yml"), "value: published");
        final Path deleted = sourceRoot.resolve("messages.properties");
        Files.writeString(outputRoot.resolve("messages.properties"), "message=old");
        final TransactionalResourcePublisher.Publication publication = new GrailsTransactionalResourcePublisher(
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot))))
            .prepare(List.of(written, deleted));
        assertFalse(publication.published().knows(written));

        publication.publish();
        // Whatever happens to the sources from now on, the runtime output has what was published.
        Files.delete(written);
        Files.writeString(deleted, "message=back");
        publication.commit();

        assertEquals(PublishedContent.builder().written(written, "value: published".getBytes(
            java.nio.charset.StandardCharsets.UTF_8)).deleted(deleted).build(), publication.published());
    }

    @Test
    void refusesToReadAnythingButARegularFile(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path directory = Files.createDirectories(sourceRoot.resolve("page.gsp"));
        final IOException failure = assertThrows(IOException.class, () -> new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, temporaryDirectory.resolve("output"))))
            .publish(List.of(directory)));
        assertTrue(failure.getMessage().contains("not a regular file"), failure::getMessage);
    }

    @Test
    void commitKeepsPublishedBytes(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        Files.writeString(source, "message=changed");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));

        final ResourcePublisher.PublishedResources publication = publisher.publish(List.of(source));
        publication.commit();

        assertEquals("message=changed", Files.readString(outputRoot.resolve("messages.properties")));
    }

    @Test
    void transientWindowsLockDelaysPublicationAndALastingOneFailsIt(@TempDir final Path directory) throws Exception {
        assumeTrue(java.io.File.separatorChar == '\\', "only Windows locks open files against replacement");
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path outputRoot = Files.createDirectories(directory.resolve("output"));
        final Path source = Files.writeString(sourceRoot.resolve("index.gsp"), "new");
        final Path output = Files.writeString(outputRoot.resolve("index.gsp"), "old");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));

        // A reader without delete sharing, such as a virus scanner, blocks the replacement.
        try (java.nio.channels.FileChannel held = holdWithoutDeleteShare(output)) {
            assertTrue(held.isOpen());
            assertThrows(IOException.class, () -> publisher.publish(List.of(source)));
            assertEquals("old", Files.readString(output));
        }

        final java.nio.channels.FileChannel held = holdWithoutDeleteShare(output);
        final Thread release = Thread.ofPlatform().daemon(true).start(() -> {
            try {
                Thread.sleep(30);
                held.close();
            } catch (final IOException | InterruptedException failure) {
                throw new IllegalStateException(failure);
            }
        });
        publisher.publish(List.of(source)).commit();
        release.join(10_000);
        assertEquals("new", Files.readString(output));
        try (var files = Files.list(outputRoot)) {
            assertEquals(List.of(output), files.toList(), "no temporary file may stay behind");
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static java.nio.channels.FileChannel holdWithoutDeleteShare(final Path path) throws Exception {
        final Class type = Class.forName("com.sun.nio.file.ExtendedOpenOption");
        return java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ,
            (java.nio.file.OpenOption) Enum.valueOf(type, "NOSHARE_DELETE"));
    }

    @Test
    void rejectsUnmappedResource(@TempDir final Path temporaryDirectory) throws IOException {
        final Path source = temporaryDirectory.resolve("application.yml");
        final Path groovyConfiguration = temporaryDirectory.resolve("grails-app/conf/application.groovy");
        Files.writeString(source, "value: changed");
        Files.createDirectories(groovyConfiguration.getParent());
        Files.writeString(groovyConfiguration, "beans = {}");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of());

        assertThrows(IOException.class, () -> publisher.publish(List.of(source)));
        assertThrows(IOException.class, () -> publisher.publish(List.of(groovyConfiguration)));
    }

    @Test
    void leavesUnmappedGroovyCodeForCompilationPreflight(@TempDir final Path temporaryDirectory) throws IOException {
        final Path source = temporaryDirectory.resolve("BookService.groovy");
        Files.writeString(source, "class BookService {}");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of());

        final ResourcePublisher.PublishedResources publication = publisher.publish(List.of(source));

        publication.rollback();
    }

    @Test
    void engineAdapterDefersPublicationUntilPublishPhase(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("application.yml");
        final Path output = outputRoot.resolve("application.yml");
        Files.writeString(source, "value: changed");
        Files.writeString(output, "value: original");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));
        final TransactionalResourcePublisher.Publication publication =
            new GrailsTransactionalResourcePublisher(publisher).prepare(List.of(source));

        assertEquals("value: original", Files.readString(output));
        publication.publish();
        assertEquals("value: changed", Files.readString(output));
        publication.rollback();
        assertEquals("value: original", Files.readString(output));
    }

    @Test
    void adapterRetainsPublicationAndFailedRestoreCauses(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path changed = sourceRoot.resolve("changed.yml");
        final Path unmapped = temporaryDirectory.resolve("unmapped.yml");
        Files.writeString(changed, "changed");
        Files.writeString(outputRoot.resolve("changed.yml"), "original");
        Files.writeString(unmapped, "unmapped");
        final IOException restoreFailure = new IOException("restore failed");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)),
            (output, target, existed, bytes) -> { throw restoreFailure; });
        final TransactionalResourcePublisher.Publication publication =
            new GrailsTransactionalResourcePublisher(publisher).prepare(List.of(changed, unmapped));

        final TransactionalResourcePublisher.PublicationException failure = assertThrows(
            TransactionalResourcePublisher.PublicationException.class, publication::publish);

        assertTrue(failure.rollbackFailed());
        assertTrue(failure.getCause().getMessage().contains("No runtime resource output mapping"));
        assertSame(restoreFailure, failure.getSuppressed()[0]);
    }

    @Test
    void successfulInternalRestoreIsOrdinaryFailureWithExactOriginalBytes(
        @TempDir final Path temporaryDirectory
    ) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path changed = sourceRoot.resolve("changed.yml");
        final Path output = outputRoot.resolve("changed.yml");
        final Path unmapped = temporaryDirectory.resolve("unmapped.yml");
        final byte[] original = new byte[] {0, 1, (byte) 255, 3};
        Files.writeString(changed, "changed");
        Files.write(output, original);
        Files.writeString(unmapped, "unmapped");
        final TransactionalResourcePublisher.Publication publication = new GrailsTransactionalResourcePublisher(
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot))))
            .prepare(List.of(changed, unmapped));

        final TransactionalResourcePublisher.PublicationException failure = assertThrows(
            TransactionalResourcePublisher.PublicationException.class, publication::publish);

        assertFalse(failure.rollbackFailed());
        assertTrue(java.util.Arrays.equals(original, Files.readAllBytes(output)));
    }

    @Test
    void failedInternalRestoreTerminalizesEngineBeforeFrameworkReplacement(
        @TempDir final Path temporaryDirectory
    ) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path classes = Files.createDirectories(temporaryDirectory.resolve("classes"));
        final Path changed = sourceRoot.resolve("application.yml");
        final Path unmapped = temporaryDirectory.resolve("unmapped.yml");
        Files.writeString(changed, "changed: true");
        Files.writeString(outputRoot.resolve("application.yml"), "changed: false");
        Files.writeString(unmapped, "unmapped: true");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)),
            (output, target, existed, bytes) -> { throw new IOException("restore failed"); });
        final AtomicInteger frameworkCalls = new AtomicInteger();
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), classes, java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(10),
            getClass().getClassLoader());

        try (ReloadEngine engine = new ReloadEngine(
            config,
            new ReloadListener() { },
            sources -> {
                frameworkCalls.incrementAndGet();
                return RebuildOutcome.success(java.time.Duration.ZERO, "must not run");
            },
            resources -> EvictionOutcome.success(0, java.time.Duration.ZERO, "must not run"),
            sources -> PostRedefinitionOutcome.success(java.time.Duration.ZERO, "must not run"),
            new GrailsTransactionalResourcePublisher(publisher))) {
            engine.start();

            final var outcome = engine.reloadNow(List.of(changed, unmapped));

            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertFalse(outcome.applied());
            assertFalse(engine.isRunning());
            assertEquals(0, frameworkCalls.get());
            assertThrows(IllegalStateException.class, () -> engine.reloadNow(List.of(changed)));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "publication", "restoration", "publication and restoration", "later rollback", "engine"})
    void fatalErrorPropagatesAfterEveryFileWasTried(final String phase, @TempDir final Path temporaryDirectory)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final java.util.List<Path> changed = new java.util.ArrayList<>();
        for (final String name : List.of("a.yml", "b.yml", "c.yml")) {
            changed.add(Files.writeString(sourceRoot.resolve(name), "changed"));
            Files.writeString(outputRoot.resolve(name), "original");
        }
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + phase);
        final StackOverflowError later = new StackOverflowError("simulated in restoration");
        final java.util.List<String> restored = new java.util.ArrayList<>();
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(
            List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)), (output, target, existed, bytes) -> {
                final String name = target.getFileName().toString();
                restored.add(name);
                if (name.equals("c.yml") && !phase.equals("publication")) {
                    throw new IOException("ordinary restore failure");
                }
                if (name.equals("b.yml") && !phase.equals("publication")) {
                    throw phase.equals("publication and restoration") ? later : fatal;
                }
                Files.write(target, bytes);
            });
        switch (phase) {
            case "later rollback" -> {
                final ResourcePublisher.PublishedResources publication = publisher.publish(changed);
                assertSame(fatal, assertThrows(OutOfMemoryError.class, publication::rollback));
            }
            case "engine" -> {
                changed.add(Files.writeString(temporaryDirectory.resolve("unmapped.yml"), "changed"));
                try (ReloadEngine engine = new ReloadEngine(
                    new EngineConfig(List.of(sourceRoot), Files.createDirectories(temporaryDirectory.resolve("classes")),
                        java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(10), getClass().getClassLoader()),
                    new ReloadListener() { },
                    sources -> { throw new AssertionError("the application must not be replaced"); },
                    resources -> EvictionOutcome.success(0, java.time.Duration.ZERO, "unused"),
                    sources -> PostRedefinitionOutcome.success(java.time.Duration.ZERO, "unused"),
                    new GrailsTransactionalResourcePublisher(publisher))) {
                    assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> engine.reloadNow(changed)));
                    assertThrows(IllegalStateException.class, () -> engine.reloadNow(changed), "the engine must stop");
                }
            }
            default -> {
                final Throwable failure = phase.equals("restoration") ? new IllegalStateException("ordinary") : fatal;
                changed.add(failingPath(failure));
                assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> publisher.publish(changed)));
            }
        }
        assertEquals(List.of("c.yml", "b.yml", "a.yml"), restored, "every file must be tried");
        assertEquals("original", Files.readString(outputRoot.resolve("a.yml")));
        final List<Throwable> suppressed = List.of(fatal.getSuppressed());
        switch (phase) {
            case "publication" -> assertEquals(List.of(), suppressed);
            case "publication and restoration" -> assertEquals(List.of(later), suppressed);
            default -> assertEquals("ordinary restore failure", suppressed.getFirst().getMessage());
        }
    }

    /** Fails like a file system whose provider throws in the middle of a batch. */
    private static Path failingPath(final Throwable failure) {
        return (Path) java.lang.reflect.Proxy.newProxyInstance(
            ResourceOutputPublisherTest.class.getClassLoader(), new Class<?>[] {Path.class},
            (proxy, method, arguments) -> { throw failure; });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void evictionRestoresTheOutputAfterAnError(final boolean fatal, @TempDir final Path temporaryDirectory)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = Files.writeString(sourceRoot.resolve("messages.properties"), "a=changed");
        final Path target = Files.writeString(outputRoot.resolve("messages.properties"), "a=original");
        final Error error = fatal ? new OutOfMemoryError("simulated") : new NoClassDefFoundError("simulated");
        final AtomicInteger evictions = new AtomicInteger();
        final GrailsRuntime runtime = (GrailsRuntime) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {GrailsRuntime.class}, (proxy, method, arguments) -> {
                if (evictions.getAndIncrement() == 0) {
                    throw error;
                }
                return GrailsOperationResult.completed(1);
            });
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(runtime,
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot))));

        if (fatal) {
            assertSame(error, assertThrows(OutOfMemoryError.class, () -> handler.evict(List.of(source))));
        } else {
            final EvictionOutcome outcome = handler.evict(List.of(source));
            assertFalse(outcome.success());
            assertFalse(outcome.terminal(), outcome::detail);
        }
        assertEquals("a=original", Files.readString(target));
    }

    @Test
    void rejectsSymbolicLinksInSourcePaths(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source-links"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output-links"));
        final Path outside = Files.writeString(temporaryDirectory.resolve("outside.yml"), "outside: true");
        final Path source = sourceRoot.resolve("application.yml");
        createSymbolicLinkOrSkip(source, outside);
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));

        final IOException failure = assertThrows(IOException.class, () -> publisher.publish(List.of(source)));

        assertTrue(failure.getMessage().contains("Symbolic links are not allowed"), failure::getMessage);
        assertEquals("outside: true", Files.readString(outside));
    }

    @Test
    void rejectsSymbolicLinksInOutputPaths(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source-output-links"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output-output-links"));
        final Path source = sourceRoot.resolve("linked/application.yml");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "inside: true");
        final Path outside = Files.createDirectories(temporaryDirectory.resolve("outside-output"));
        createSymbolicLinkOrSkip(outputRoot.resolve("linked"), outside);
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)));

        final IOException failure = assertThrows(IOException.class, () -> publisher.publish(List.of(source)));

        assertTrue(failure.getMessage().contains("Symbolic links are not allowed"), failure::getMessage);
        assertFalse(Files.exists(outside.resolve("application.yml")));
    }

    private static void createSymbolicLinkOrSkip(final Path link, final Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (final IOException | UnsupportedOperationException | SecurityException failure) {
            assumeTrue(false, "Symbolic links unavailable: " + failure.getMessage());
        }
    }
}

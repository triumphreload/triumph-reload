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

package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.TransactionalResourcePublisher;

final class SpringTransactionalResourcePublisherTest {
    @Test
    void exposesFailedInternalRestorationWithoutLeakingSpringFailureType(@TempDir final Path directory)
        throws IOException {
        final PublicationFixture fixture = fixture(directory, target -> {
            throw new IOException("injected resource restore failure");
        }, failSecondResourcePublication());

        final TransactionalResourcePublisher.Publication publication = fixture.publisher().prepare(fixture.sources());

        final TransactionalResourcePublisher.PublicationException failure = assertThrows(
            TransactionalResourcePublisher.PublicationException.class, publication::publish);

        assertTrue(failure.rollbackFailed());
        assertTrue(failure.getCause() instanceof IOException);
        assertEquals("injected resource publication failure on attempt 2", failure.getCause().getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("injected resource restore failure", failure.getSuppressed()[0].getCause().getMessage());
        assertTrue(failure.getMessage().contains("resource rollback failed"), failure::getMessage);
    }

    @Test
    void reportsWhatWasPublishedWhenTheSourceOnlyExistedMeanwhile(@TempDir final Path directory) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("source"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = root.resolve("application.properties");
        final byte[] bytes = "greeting=short-lived".getBytes(StandardCharsets.UTF_8);
        final TransactionalResourcePublisher.Publication publication = new SpringTransactionalResourcePublisher(
            new SpringResourceOutputPublisher(List.of(root), output, target -> { },
                (from, to) -> Files.write(from, bytes))).prepare(List.of(source));
        publication.publish();
        Files.delete(source);
        publication.commit();

        assertArrayEquals(bytes, Files.readAllBytes(output.resolve("application.properties")));
        assertEquals(PublishedContent.builder().written(source, bytes).build(), publication.published());
    }

    @Test
    void ordinaryPublicationFailureRestoresExactBytesAndRemainsNonterminal(@TempDir final Path directory)
        throws IOException {
        final PublicationFixture fixture = fixture(directory, target -> { }, failSecondResourcePublication());
        final byte[] firstBefore = Files.readAllBytes(fixture.outputs().get(0));
        final byte[] secondBefore = Files.readAllBytes(fixture.outputs().get(1));

        final TransactionalResourcePublisher.Publication publication = fixture.publisher().prepare(fixture.sources());

        final TransactionalResourcePublisher.PublicationException failure = assertThrows(
            TransactionalResourcePublisher.PublicationException.class, publication::publish);

        assertFalse(failure.rollbackFailed());
        assertTrue(failure.getCause() instanceof IOException);
        assertEquals("injected resource publication failure on attempt 2", failure.getCause().getMessage());
        assertEquals(0, failure.getSuppressed().length);
        assertArrayEquals(firstBefore, Files.readAllBytes(fixture.outputs().get(0)));
        assertArrayEquals(secondBefore, Files.readAllBytes(fixture.outputs().get(1)));
    }

    @Test
    void publishesWhileDefaultInputStreamHoldsTarget(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source-open"));
        final Path output = Files.createDirectories(directory.resolve("output-open"));
        final Path source = Files.writeString(sourceRoot.resolve("site.js"), "new");
        final Path target = Files.writeString(output.resolve("site.js"), "old");
        final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(List.of(sourceRoot), output);

        try (InputStream held = Files.newInputStream(target)) {
            assertEquals('o', held.read());
            publisher.publish(List.of(source));
            assertEquals("new", Files.readString(target));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void lockedTargetWithoutDeleteShareFailsHonestlyThenPublishesAfterRelease(@TempDir final Path directory)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source-locked"));
        final Path output = Files.createDirectories(directory.resolve("output-locked"));
        final Path source = Files.writeString(sourceRoot.resolve("site.js"), "new");
        final Path target = Files.writeString(output.resolve("site.js"), "old");
        final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(List.of(sourceRoot), output);

        try (FileChannel held = FileChannel.open(target, StandardOpenOption.READ, windowsNoShareDelete())) {
            assertEquals(3, held.read(java.nio.ByteBuffer.allocate(3)));
            final IOException failure = assertThrows(IOException.class, () -> publisher.publish(List.of(source)));
            assertTrue(failure.getMessage().contains("Cannot replace locked resource"), failure::getMessage);
            assertEquals("old", Files.readString(target));
        }

        publisher.publish(List.of(source));
        assertEquals("new", Files.readString(target));
    }

    @Test
    void rejectsSymbolicLinksInSourcePaths(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source-links"));
        final Path outputRoot = Files.createDirectories(directory.resolve("output-links"));
        final Path outside = Files.writeString(directory.resolve("outside.properties"), "outside=true");
        final Path source = sourceRoot.resolve("messages.properties");
        createSymbolicLinkOrSkip(source, outside);
        final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(
            List.of(sourceRoot), outputRoot);

        final IOException failure = assertThrows(IOException.class, () -> publisher.publish(List.of(source)));

        assertTrue(failure.getMessage().contains("Symbolic links are not allowed"), failure::getMessage);
        assertEquals("outside=true", Files.readString(outside));
    }

    @Test
    void rejectsSymbolicLinksInOutputPaths(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source-output-links"));
        final Path outputRoot = Files.createDirectories(directory.resolve("output-output-links"));
        final Path source = sourceRoot.resolve("linked/messages.properties");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "inside=true");
        final Path outside = Files.createDirectories(directory.resolve("outside-output"));
        createSymbolicLinkOrSkip(outputRoot.resolve("linked"), outside);
        final SpringResourceOutputPublisher publisher = new SpringResourceOutputPublisher(
            List.of(sourceRoot), outputRoot);

        final IOException failure = assertThrows(IOException.class, () -> publisher.publish(List.of(source)));

        assertTrue(failure.getMessage().contains("Symbolic links are not allowed"), failure::getMessage);
        assertFalse(Files.exists(outside.resolve("messages.properties")));
    }

    private static PublicationFixture fixture(
        final Path directory,
        final SpringResourceOutputPublisher.RestoreInterceptor restoreInterceptor,
        final SpringResourceOutputPublisher.PublishInterceptor publishInterceptor
    ) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("source"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path firstSource = sourceRoot.resolve("first.properties");
        final Path secondSource = sourceRoot.resolve("second.properties");
        final Path firstOutput = output.resolve("first.properties");
        final Path secondOutput = output.resolve("second.properties");
        Files.writeString(firstSource, "first=new", StandardCharsets.UTF_8);
        Files.writeString(secondSource, "second=new", StandardCharsets.UTF_8);
        Files.writeString(firstOutput, "first=old", StandardCharsets.UTF_8);
        Files.writeString(secondOutput, "second=old", StandardCharsets.UTF_8);
        final SpringResourceOutputPublisher delegate = new SpringResourceOutputPublisher(
            List.of(sourceRoot), output, restoreInterceptor, publishInterceptor);
        return new PublicationFixture(
            new SpringTransactionalResourcePublisher(delegate),
            List.of(firstSource, secondSource),
            List.of(firstOutput, secondOutput));
    }

    private static SpringResourceOutputPublisher.PublishInterceptor failSecondResourcePublication() {
        final AtomicInteger attempts = new AtomicInteger();
        return (source, target) -> {
            if (attempts.incrementAndGet() == 2) {
                throw new IOException("injected resource publication failure on attempt 2");
            }
        };
    }

    private static OpenOption windowsNoShareDelete() {
        try {
            return (OpenOption) Class.forName("com.sun.nio.file.ExtendedOpenOption").getField("NOSHARE_DELETE").get(null);
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException("Windows NOSHARE_DELETE is unavailable", failure);
        }
    }

    private static void createSymbolicLinkOrSkip(final Path link, final Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (final IOException | UnsupportedOperationException | SecurityException failure) {
            assumeTrue(false, "Symbolic links unavailable: " + failure.getMessage());
        }
    }

    private record PublicationFixture(
        SpringTransactionalResourcePublisher publisher,
        List<Path> sources,
        List<Path> outputs
    ) {
    }
}

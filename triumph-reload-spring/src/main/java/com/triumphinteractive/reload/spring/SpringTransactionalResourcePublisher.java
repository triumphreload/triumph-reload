package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.TransactionalResourcePublisher;

/** Publishes Spring resource output through the engine's context transaction SPI. */
public final class SpringTransactionalResourcePublisher implements TransactionalResourcePublisher {
    private final SpringResourceOutputPublisher publisher;

    /**
     * Creates a transactional publisher using the same source-to-output mapping as resource eviction.
     *
     * @param sourceRoots watched source resource roots
     * @param outputDirectory runtime resource output directory
     */
    public SpringTransactionalResourcePublisher(final List<Path> sourceRoots, final Path outputDirectory) {
        this(new SpringResourceOutputPublisher(sourceRoots, outputDirectory));
    }

    SpringTransactionalResourcePublisher(final SpringResourceOutputPublisher publisher) {
        this.publisher = Objects.requireNonNull(publisher, "publisher");
    }

    @Override
    public Publication prepare(final List<Path> changedResources) throws IOException {
        final SpringResourceOutputPublisher.Publication delegate = publisher.prepare(
            List.copyOf(Objects.requireNonNull(changedResources, "changedResources")));
        return new Publication() {
            @Override
            public void publish() throws IOException {
                try {
                    delegate.publish();
                } catch (final SpringResourceOutputPublisher.PublicationFailure failure) {
                    final Throwable rollbackFailure = failure.restoreFailed() ? failure.getSuppressed()[0] : null;
                    throw new TransactionalResourcePublisher.PublicationException(failure.getCause(), rollbackFailure);
                }
            }

            @Override
            public void commit() {
                delegate.commit();
            }

            @Override
            public void rollback() throws IOException {
                delegate.rollback();
            }

            @Override
            public PublishedContent published() {
                return delegate.content();
            }
        };
    }
}

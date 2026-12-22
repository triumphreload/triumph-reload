package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import com.triumphinteractive.reload.engine.PublishedContent;
import com.triumphinteractive.reload.engine.TransactionalResourcePublisher;

/** Adapts the Grails resource publisher to the engine's two-phase resource SPI. */
public final class GrailsTransactionalResourcePublisher implements TransactionalResourcePublisher {
    private final ResourcePublisher delegate;

    /** Creates an adapter around the publisher also used by ordinary resource eviction. */
    public GrailsTransactionalResourcePublisher(final ResourcePublisher delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public Publication prepare(final List<Path> changedResources) {
        return new PreparedPublication(delegate,
            List.copyOf(Objects.requireNonNull(changedResources, "changedResources")));
    }

    private static final class PreparedPublication implements Publication {
        private final ResourcePublisher delegate;
        private final List<Path> changedResources;
        private ResourcePublisher.PublishedResources published;
        private boolean completed;

        private PreparedPublication(final ResourcePublisher delegate, final List<Path> changedResources) {
            this.delegate = delegate;
            this.changedResources = changedResources;
        }

        @Override
        public synchronized void publish() throws IOException {
            if (published != null || completed) {
                throw new IllegalStateException("Resource publication has already been used.");
            }
            try {
                published = Objects.requireNonNull(delegate.publish(changedResources), "resource publication");
            } catch (final ResourcePublicationException failure) {
                throw new PublicationException(
                    failure.publicationFailure(), failure.rollbackFailure().orElse(null));
            }
        }

        @Override
        public synchronized void commit() {
            requirePublished();
            published.commit();
            completed = true;
        }

        @Override
        public synchronized void rollback() throws IOException {
            if (!completed && published != null) {
                published.rollback();
                completed = true;
            }
        }

        @Override
        public synchronized PublishedContent published() {
            return published == null ? PublishedContent.unknown() : published.publishedContent();
        }

        private void requirePublished() {
            if (published == null || completed) {
                throw new IllegalStateException("Resource publication is not active.");
            }
        }
    }
}

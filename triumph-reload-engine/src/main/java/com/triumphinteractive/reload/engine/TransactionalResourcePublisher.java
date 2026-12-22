package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Framework-neutral SPI for publishing resource output as part of a larger reload transaction.
 */
@FunctionalInterface
public interface TransactionalResourcePublisher {
    /** Prepares publication without changing live resource output. */
    Publication prepare(List<Path> changedResources) throws IOException;

    /** A prepared resource-output transaction. */
    interface Publication {
        /** Installs the changed resources into live output. */
        void publish() throws IOException;

        /** Releases rollback state after the enclosing reload succeeds. */
        void commit() throws IOException;

        /** Restores the exact resource output present before publication. */
        void rollback() throws IOException;

        /**
         * Returns what {@link #publish()} really wrote and deleted. Called after {@link #commit()}. A source that
         * is not reported counts as changed, so every reconciliation reloads it again.
         */
        default PublishedContent published() {
            return PublishedContent.unknown();
        }
    }

    /** Reports a publication failure and whether internal restoration also failed. */
    final class PublicationException extends IOException {
        private static final long serialVersionUID = 1L;
        private final boolean rollbackFailed;

        /**
         * Creates a failure preserving the original publication cause and optional rollback cause.
         *
         * @param publicationFailure failure that interrupted publication
         * @param rollbackFailure rollback failure, or {@code null} when restoration succeeded
         */
        public PublicationException(final Throwable publicationFailure, final Throwable rollbackFailure) {
            super(message(publicationFailure, rollbackFailure),
                Objects.requireNonNull(publicationFailure, "publicationFailure"));
            rollbackFailed = rollbackFailure != null;
            if (rollbackFailure != null) {
                addSuppressed(rollbackFailure);
            }
        }

        /** Returns whether restoration of the pre-publication resource state failed. */
        public boolean rollbackFailed() {
            return rollbackFailed;
        }

        private static String message(final Throwable publicationFailure, final Throwable rollbackFailure) {
            final String publication = describe(Objects.requireNonNull(publicationFailure, "publicationFailure"));
            return rollbackFailure == null
                ? publication
                : publication + "; resource rollback failed: " + describe(rollbackFailure);
        }

        private static String describe(final Throwable failure) {
            return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        }
    }
}

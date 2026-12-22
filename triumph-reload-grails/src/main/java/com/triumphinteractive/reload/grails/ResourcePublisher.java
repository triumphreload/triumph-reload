package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import com.triumphinteractive.reload.engine.PublishedContent;

/** Publishes changed source resources to the runtime resource output before reload work. */
@FunctionalInterface
public interface ResourcePublisher {
    /**
     * Publishes one atomic resource batch.
     *
     * @param changedPaths changed source or resource paths
     * @return a non-null publication that can be committed or rolled back
     * @throws IOException when publication cannot complete safely
     */
    PublishedResources publish(List<Path> changedPaths) throws IOException;

    /**
     * Returns a publisher that accepts Java sources but rejects unpublished resources.
     *
     * @return a non-null fail-safe publisher
     */
    static ResourcePublisher rejectingUnmappedResources() {
        return changedPaths -> {
            for (final Path path : List.copyOf(Objects.requireNonNull(changedPaths, "changedPaths"))) {
                if (!path.getFileName().toString().endsWith(".java")) {
                    throw new IOException("No runtime resource publisher is configured for: " + path);
                }
            }
            return PublishedResources.none();
        };
    }

    /** A published resource batch that remains reversible until committed. */
    interface PublishedResources {
        /** Makes the published bytes permanent for this reload operation. */
        void commit();

        /** Restores every target to its state before publication. */
        void rollback() throws IOException;

        /**
         * Resolves a source to its runtime representation after a successful rollback.
         *
         * <p>The output may be absent if it did not exist before publication. An empty optional
         * means no restored representation is known, not that the source contains restored bytes.</p>
         *
         * @param source original changed source path
         * @return the restored runtime output path, or empty when its provenance is unknown
         */
        default Optional<Path> restoredResource(final Path source) {
            return Optional.empty();
        }

        /**
         * Returns the exact bytes and deletions that were published. A source that is not reported counts as
         * changed, so every reconciliation reloads it again.
         *
         * @return non-null published content
         */
        default PublishedContent publishedContent() {
            return PublishedContent.unknown();
        }

        /**
         * Returns a publication with no filesystem changes.
         *
         * @return a non-null no-op publication
         */
        static PublishedResources none() {
            return new PublishedResources() {
                @Override
                public void commit() {
                }

                @Override
                public void rollback() {
                }
            };
        }
    }
}

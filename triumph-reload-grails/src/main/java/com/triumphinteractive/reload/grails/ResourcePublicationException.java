package com.triumphinteractive.reload.grails;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/** Reports resource publication failure and whether restoration of earlier batch writes also failed. */
public final class ResourcePublicationException extends IOException {
    private static final long serialVersionUID = 1L;
    private final Throwable publicationFailure;
    private final Throwable rollbackFailure;

    ResourcePublicationException(final Throwable publicationFailure, final Throwable rollbackFailure) {
        super(message(publicationFailure, rollbackFailure), Objects.requireNonNull(publicationFailure, "publicationFailure"));
        this.publicationFailure = publicationFailure;
        this.rollbackFailure = rollbackFailure;
        if (rollbackFailure != null) {
            addSuppressed(rollbackFailure);
        }
    }

    /** Returns the failure that interrupted publication. */
    public Throwable publicationFailure() {
        return publicationFailure;
    }

    /** Returns the failure restoring pre-publication output, when restoration failed. */
    public Optional<Throwable> rollbackFailure() {
        return Optional.ofNullable(rollbackFailure);
    }

    /** Returns whether live resource output may be inconsistent. */
    public boolean rollbackFailed() {
        return rollbackFailure != null;
    }

    private static String message(final Throwable publicationFailure, final Throwable rollbackFailure) {
        final String publication = describe(Objects.requireNonNull(publicationFailure, "publicationFailure"));
        return rollbackFailure == null ? publication : publication + "; resource rollback failed: " + describe(rollbackFailure);
    }

    private static String describe(final Throwable failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}

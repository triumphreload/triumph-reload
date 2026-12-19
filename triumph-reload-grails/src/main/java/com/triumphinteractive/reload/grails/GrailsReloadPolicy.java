package com.triumphinteractive.reload.grails;

import java.util.Objects;

/**
 * The safe action selected for a changed Grails artefact.
 *
 * @param type non-null artefact type
 * @param requiresContextRebuild whether application state must be replaced
 * @param requiresJvmRestart whether the process must be restarted
 * @param rationale non-null explanation linked to the reload research
 */
public record GrailsReloadPolicy(
    GrailsArtefactType type,
    boolean requiresContextRebuild,
    boolean requiresJvmRestart,
    String rationale
) {
    /** Creates a validated policy. */
    public GrailsReloadPolicy {
        type = Objects.requireNonNull(type, "type");
        rationale = Objects.requireNonNull(rationale, "rationale");
        if (requiresJvmRestart && !requiresContextRebuild) {
            throw new IllegalArgumentException("a JVM restart also requires a context rebuild");
        }
    }
}

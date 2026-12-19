package com.triumphinteractive.reload.grails;

import java.util.Objects;

/**
 * Safety-first Grails reload policy described in {@code ARCHITECTURE.md}.
 */
public final class GrailsReloadPolicies {
    private static final String NEW_ARTEFACT = "Artefact discovery must run for a new artefact.";
    private static final String DOMAIN = "MappingContext, entity metadata, and Hibernate metamodel require a replacement Grails context.";
    private static final String BOOTSTRAP = "BootStrap.init and BootStrap.destroy run only through context startup and shutdown, so a body edit requires a replacement context.";

    private GrailsReloadPolicies() {
    }

    /**
     * Selects the required policy for an existing artefact.
     *
     * <p>Callers must select the new-artefact policy separately because that state is not
     * represented by this method's two inputs. Domain mapping or identity changes are detected
     * by the core class-shape/mapping diff and must be passed as {@code structuralChange}.</p>
     *
     * @param type artefact type
     * @param structuralChange whether a class shape, mapping, or identity change was detected
     * @return a non-null safe reload policy
     */
    public static GrailsReloadPolicy forType(final GrailsArtefactType type, final boolean structuralChange) {
        final GrailsArtefactType artefactType = Objects.requireNonNull(type, "type");
        return switch (artefactType) {
            case VIEW -> new GrailsReloadPolicy(artefactType, false, false,
                "Evict the owning template cache only.");
            case CONTROLLER, SERVICE, TAGLIB -> new GrailsReloadPolicy(artefactType, structuralChange, false,
                structuralChange
                    ? "A changed bean definition or signature requires context rebuild."
                    : "Redefine in place, then invalidate the MetaClass.");
            case DOMAIN -> new GrailsReloadPolicy(artefactType, true, false, DOMAIN);
            case BOOTSTRAP -> new GrailsReloadPolicy(artefactType, true, false, BOOTSTRAP);
            case URL_MAPPINGS -> new GrailsReloadPolicy(artefactType, true, false,
                "Rebuild and republish the URL mappings holder.");
            case INTERCEPTOR, COMMAND, OTHER -> new GrailsReloadPolicy(artefactType, structuralChange, false,
                structuralChange
                    ? "Structural changes fail upward to a context rebuild."
                    : "A non-structural loaded class may be redefined in place.");
        };
    }

    /**
     * Returns the mandatory context-rebuild policy for a newly discovered artefact.
     *
     * @param type artefact type
     * @return a non-null context-rebuild policy
     */
    public static GrailsReloadPolicy forNewArtefact(final GrailsArtefactType type) {
        final GrailsArtefactType artefactType = Objects.requireNonNull(type, "type");
        return artefactType == GrailsArtefactType.DOMAIN
            ? new GrailsReloadPolicy(artefactType, true, false, DOMAIN)
            : new GrailsReloadPolicy(artefactType, true, false, NEW_ARTEFACT);
    }
}

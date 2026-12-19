package com.triumphinteractive.reload.grails;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * Classifies source paths using Grails' conventional {@code grails-app} layout.
 */
public final class ArtefactClassifier {
    private ArtefactClassifier() {
    }

    /**
     * Classifies a source or template path.
     *
     * <p>A source file named {@code UrlMappings} is a URL mappings definition before location-based
     * classification is considered. {@code grails-app/controllers/&lt;any path&gt;/&lt;name&gt;Controller} is a controller, and
     * {@code grails-app/controllers/&lt;any path&gt;/&lt;name&gt;Interceptor} is an interceptor. The remaining
     * rules are {@code grails-app/services/&lt;any path&gt;/&lt;name&gt;Service},
     * {@code grails-app/commands/&lt;any path&gt;/&lt;name&gt;Command},
     * {@code grails-app/domain/&lt;any path&gt;}, {@code grails-app/taglib/&lt;any path&gt;/&lt;name&gt;TagLib},
     * {@code grails-app/views/&lt;any path&gt;}, and
     * {@code grails-app/init/&lt;any path&gt;/BootStrap.groovy}. Sources
     * outside these conventional locations are {@link GrailsArtefactType#OTHER}.</p>
     *
     * @param sourcePath source or template path
     * @return a non-null artefact type
     */
    public static GrailsArtefactType classify(final Path sourcePath) {
        final String path = Objects.requireNonNull(sourcePath, "sourcePath").normalize().toString()
            .replace('\\', '/').toLowerCase(Locale.ROOT);
        final String name = fileName(path);
        if (name.equals("urlmappings.groovy") || name.equals("urlmappings.java")) {
            return GrailsArtefactType.URL_MAPPINGS;
        }
        if (path.contains("/grails-app/views/") || path.startsWith("grails-app/views/")) {
            return GrailsArtefactType.VIEW;
        }
        if (path.contains("/grails-app/domain/") || path.startsWith("grails-app/domain/")) {
            return GrailsArtefactType.DOMAIN;
        }
        if (path.contains("/grails-app/services/") || path.startsWith("grails-app/services/")) {
            return fileName(path).endsWith("service.groovy") || fileName(path).endsWith("service.java")
                ? GrailsArtefactType.SERVICE : GrailsArtefactType.OTHER;
        }
        if (path.contains("/grails-app/taglib/") || path.startsWith("grails-app/taglib/")) {
            return fileName(path).endsWith("taglib.groovy") || fileName(path).endsWith("taglib.java")
                ? GrailsArtefactType.TAGLIB : GrailsArtefactType.OTHER;
        }
        if (path.contains("/grails-app/commands/") || path.startsWith("grails-app/commands/")) {
            return fileName(path).endsWith("command.groovy") || fileName(path).endsWith("command.java")
                ? GrailsArtefactType.COMMAND : GrailsArtefactType.OTHER;
        }
        if (path.contains("/grails-app/controllers/") || path.startsWith("grails-app/controllers/")) {
            if (name.endsWith("interceptor.groovy") || name.endsWith("interceptor.java")) {
                return GrailsArtefactType.INTERCEPTOR;
            }
            if (name.endsWith("controller.groovy") || name.endsWith("controller.java")) {
                return GrailsArtefactType.CONTROLLER;
            }
        }
        if ((path.contains("/grails-app/init/") || path.startsWith("grails-app/init/"))
            && name.equals("bootstrap.groovy")) {
            return GrailsArtefactType.BOOTSTRAP;
        }
        return GrailsArtefactType.OTHER;
    }

    private static String fileName(final String path) {
        final int separator = path.lastIndexOf('/');
        return separator < 0 ? path : path.substring(separator + 1);
    }
}

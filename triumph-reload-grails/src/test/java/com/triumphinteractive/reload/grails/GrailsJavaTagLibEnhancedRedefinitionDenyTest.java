package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import grails.gsp.TagLib;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class GrailsJavaTagLibEnhancedRedefinitionDenyTest {
    private static final String TAG_LIB = "Lgrails/gsp/TagLib;";
    private static final MemberShape FIELD = new MemberShape("enhancedMarker", "Ljava/lang/String;", 2, List.of());
    private static final MemberShape METHOD = new MemberShape("enhancedMessage", "()Ljava/lang/String;", 1, List.of());

    @Test
    void deniesTheExactJavaTagLibStructuralPairBecauseGrailsRequiresContextRebuild() {
        try (var context = contextWith("probeTagLib", new ProbeTagLib())) {
            final EnhancedRedefinitionPolicy establishedPolicy = EnhancedRedefinitionPolicy.anyOf(
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context),
                new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> context));

            assertTrue(GrailsReloadPolicies.forType(GrailsArtefactType.TAGLIB, true).requiresContextRebuild());
            assertFalse(establishedPolicy.allows(request(false)));
            assertFalse(establishedPolicy.allows(request(true)));
        }
    }

    private static GenericApplicationContext contextWith(final String name, final Object singleton) {
        final var context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton(name, singleton);
        context.refresh();
        return context;
    }

    private static EnhancedRedefinitionRequest request(final boolean removal) {
        final Path source = Path.of("grails-app/taglib/com/triumphinteractive/reload/grails/ProbeTagLib.java")
            .toAbsolutePath().normalize();
        final ClassShape baseline = shape(List.of(), List.of());
        final ClassShape changed = shape(List.of(FIELD), List.of(METHOD));
        final ClassShape previous = removal ? changed : baseline;
        final ClassShape current = removal ? baseline : changed;
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(source), List.of(
            new EnhancedRedefinitionRequest.ClassChange(ProbeTagLib.class.getName(), source, true,
                Optional.of(ProbeTagLib.class), previous, current, ShapeComparator.compare(previous, current))));
    }

    private static ClassShape shape(final List<MemberShape> fields, final List<MemberShape> methods) {
        return new ClassShape(ProbeTagLib.class.getName().replace('.', '/'), "java/lang/Object", List.of(), 1,
            fields, methods, List.of(TAG_LIB), "", List.of(), List.of(), List.of());
    }

    @TagLib
    static class ProbeTagLib { }
}

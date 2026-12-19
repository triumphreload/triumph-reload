package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.stereotype.Service;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionPolicy;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;

class GrailsGroovyServiceEnhancedRedefinitionDenyTest {
    private static final String SERVICE = "Lorg/springframework/stereotype/Service;";
    private static final MemberShape FIELD = new MemberShape("enhancedMarker", "Ljava/lang/String;", 2, List.of());
    private static final MemberShape METHOD = new MemberShape("enhancedMessage", "()Ljava/lang/String;", 1, List.of());

    @Test
    void deniesTheExactGroovyServiceStructuralPairBeforeContextRebuild() {
        try (var context = contextWith("probeGroovyService", new ProbeGroovyService())) {
            final EnhancedRedefinitionPolicy establishedPolicy = EnhancedRedefinitionPolicy.anyOf(
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context),
                new GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy(() -> context));
            final GrailsReloadPolicy bodyEdit = GrailsReloadPolicies.forType(GrailsArtefactType.SERVICE, false);
            final GrailsReloadPolicy structural = GrailsReloadPolicies.forType(GrailsArtefactType.SERVICE, true);

            assertFalse(bodyEdit.requiresContextRebuild());
            assertFalse(bodyEdit.requiresJvmRestart());
            assertTrue(structural.requiresContextRebuild());
            assertFalse(structural.requiresJvmRestart());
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
        final Path source = Path.of(
            "grails-app/services/com/triumphinteractive/reload/grails/ProbeGroovyService.groovy")
            .toAbsolutePath().normalize();
        final ClassShape baseline = shape(List.of(), List.of());
        final ClassShape changed = shape(List.of(FIELD), List.of(METHOD));
        final ClassShape previous = removal ? changed : baseline;
        final ClassShape current = removal ? baseline : changed;
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(source), List.of(
            new EnhancedRedefinitionRequest.ClassChange(ProbeGroovyService.class.getName(), source, true,
                Optional.of(ProbeGroovyService.class), previous, current, ShapeComparator.compare(previous, current))));
    }

    private static ClassShape shape(final List<MemberShape> fields, final List<MemberShape> methods) {
        return new ClassShape(ProbeGroovyService.class.getName().replace('.', '/'), "java/lang/Object", List.of(), 1,
            fields, methods, List.of(SERVICE), "", List.of(), List.of(), List.of());
    }

}

@Service
class ProbeGroovyService { }

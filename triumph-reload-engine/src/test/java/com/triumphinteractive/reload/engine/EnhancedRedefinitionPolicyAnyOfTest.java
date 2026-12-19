package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;

class EnhancedRedefinitionPolicyAnyOfTest {
    @Test
    void allowsWhenAnyNonNullDelegateAllowsAndFailsClosedForDelegateFailures() {
        final EnhancedRedefinitionPolicy allows = request -> true;
        final EnhancedRedefinitionPolicy denies = request -> false;
        final EnhancedRedefinitionPolicy runtimeFails = request -> { throw new IllegalStateException("boom"); };
        final EnhancedRedefinitionPolicy linkageFails = request -> { throw new LinkageError("boom"); };
        final EnhancedRedefinitionPolicy mustNotRun = request -> { throw new AssertionError("must not run"); };

        assertTrue(EnhancedRedefinitionPolicy.anyOf(null, denies, runtimeFails, linkageFails, allows, mustNotRun).allows(null));
        assertFalse(EnhancedRedefinitionPolicy.anyOf(null, denies, runtimeFails, linkageFails).allows(null));
        assertFalse(EnhancedRedefinitionPolicy.anyOf().allows(null));
        assertFalse(EnhancedRedefinitionPolicy.anyOf((EnhancedRedefinitionPolicy[]) null).allows(null));
    }

    @Test
    void snapshotsTheDelegateArrayWhenThePolicyIsCreated() {
        final EnhancedRedefinitionPolicy[] delegates = {request -> false};
        final EnhancedRedefinitionPolicy policy = EnhancedRedefinitionPolicy.anyOf(delegates);

        delegates[0] = request -> true;

        assertFalse(policy.allows(null));
    }

    @Test
    void requiresEachStructuralClassToMatchSomePolicyAndIgnoresBodyOnlyCompanions() {
        final var service = change("example.Service", true);
        final var controller = change("example.Controller", true);
        final var caller = change("example.Caller", false);
        final EnhancedRedefinitionRequest request = new EnhancedRedefinitionRequest(
            ReloadTier.CONTEXT_REBUILD,
            List.of(service.owningSource(), controller.owningSource(), caller.owningSource()),
            List.of(service, controller, caller));
        final EnhancedRedefinitionPolicy services = candidate ->
            candidate.classChanges().getFirst().binaryName().endsWith("Service");
        final EnhancedRedefinitionPolicy controllers = candidate ->
            candidate.classChanges().getFirst().binaryName().endsWith("Controller");

        assertTrue(EnhancedRedefinitionPolicy.anyOf(services, controllers).allows(request));
        assertFalse(EnhancedRedefinitionPolicy.anyOf(services).allows(request));
    }

    private static EnhancedRedefinitionRequest.ClassChange change(final String name, final boolean structural) {
        final ClassShape previous = new ClassShape(name.replace('.', '/'), "java/lang/Object", List.of(),
            Opcodes.ACC_PUBLIC, List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of());
        final ClassShape current = new ClassShape(name.replace('.', '/'), "java/lang/Object", List.of(),
            Opcodes.ACC_PUBLIC, structural
                ? List.of(new MemberShape("field", "I", Opcodes.ACC_PRIVATE, List.of())) : List.of(),
            List.of(), List.of(), "", List.of(), List.of(), List.of());
        return new EnhancedRedefinitionRequest.ClassChange(name,
            Path.of(name.replace('.', '/') + ".java").toAbsolutePath(), true, Optional.of(Object.class),
            previous, current, ShapeComparator.compare(previous, current));
    }
}

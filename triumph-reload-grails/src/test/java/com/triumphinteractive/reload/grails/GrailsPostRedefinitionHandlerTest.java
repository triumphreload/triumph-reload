package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.annotation.PostConstruct;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import groovy.lang.Closure;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.runtime.InvokerHelper;
import org.codehaus.groovy.tools.GroovyClass;
import org.springframework.beans.factory.BeanNameAware;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import com.triumphinteractive.reload.agent.DefinedClassBytes;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.IncrementalCompiler;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.beans.PropertyAccessorFactory;

class GrailsPostRedefinitionHandlerTest {
    @AfterEach
    void clearRememberedControllerBytes() {
        GrailsRefreshSequencer.clearPreviousClassBytes();
    }

    @Test
    void standaloneHandlerCannotTrustFinderFlagWithoutVerifiedGormDispatch() throws Exception {
        final var service = Path.of("grails-app/services/example/ExistingService.groovy");
        final var handler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), new RecordingRuntime(),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                service, GrailsArtefactType.SERVICE, String.class, false, false)));
        try (var stream = String.class.getResourceAsStream("String.class")) {
            final var shape = com.triumphinteractive.reload.core.ClassShapeReader.read(stream.readAllBytes());
            final var change = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest.ClassChange(
                String.class.getName(), service, true, java.util.Optional.of(String.class), shape, shape,
                com.triumphinteractive.reload.core.ShapeComparator.compare(shape, shape));
            final var request = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest(
                ReloadTier.CONTEXT_REBUILD, List.of(service), List.of(change), List.of(), true);
            assertTrue(handler.afterRedefinition(List.of(service), java.util.Optional.of(request),
                List.of(String.class)).contextRebuildRequired());
        }
    }

    @Test
    void skipsDestructiveServicePluginNotificationAfterJvmRedefinition() {
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, String.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/services/example/ExistingService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(List.of("remove:String"), runtime.invocations);
    }

    @Test
    void nonStructuralControllerBodyRequiresContextRebuild() {
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, String.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/example/ExistingController.java")));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
        assertFalse(outcome.detail().contains("inform"), outcome::detail);
    }

    @Test
    void initializerDependentBodyMustNotReportInPlaceSuccessWhileExistingInstanceIsStale() {
        InitializerController.value = "old";
        final InitializerController existing = new InitializerController();
        InitializerController.value = "new";
        final InitializerController fresh = new InitializerController();
        assertEquals("old", existing.message());
        assertEquals("new", fresh.message());
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, InitializerController.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/InitializerController.groovy")));

        assertFalse(outcome.success() && "old".equals(existing.message()) && "new".equals(fresh.message()),
            () -> "IN_PLACE success while the existing instance is stale: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void nestedInitializerHelperMustNotReportInPlaceSuccessWhileExistingInstanceIsStale() {
        NestedHelperController.value = "old";
        final NestedHelperController existing = new NestedHelperController();
        NestedHelperController.value = "new";
        final NestedHelperController fresh = new NestedHelperController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(NestedHelperController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(NestedHelperController.class), "helper", "old"));
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, NestedHelperController.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/NestedHelperController.groovy")));

        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "IN_PLACE success while the existing instance keeps the old cached value: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void groovyFieldInitializerIndyMustNotSkipWhenHelperChanges() throws Exception {
        final Class<?> type = groovyController("""
            class GroovyFieldInitController {
                final String message = initialMessage()
                static String initialMessage() { return helper() }
                static String helper() { return 'old' }
                String evidence() { return 'controller-v1' }
            }
            """, "GroovyFieldInitController");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(type);
        assertTrue(current != null && current.length > 0, "Groovy controller bytes must be readable");
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(current, "initialMessage", "old"));
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, type, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/GroovyFieldInitController.groovy")));

        assertFalse(outcome.success(),
            () -> "Groovy initialMessage change skipped notification: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void groovyEvidenceBodyRequiresContextRebuild() throws Exception {
        final Class<?> type = groovyController("""
            class GroovyEvidenceController {
                final String message = initialMessage()
                static String initialMessage() { return 'kept' }
                String evidence() { return 'controller-v1' }
            }
            """, "GroovyEvidenceController");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(type);
        assertTrue(current != null && current.length > 0, "Groovy evidence controller bytes must be readable");
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(current, "evidence", "controller-v0"));
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, type, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/GroovyEvidenceController.groovy")));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void ordinaryActionNotReachableFromInitializationRequiresContextRebuild() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(InitializerController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(InitializerController.class), "evidence", "controller-v0"));
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, InitializerController.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/InitializerController.groovy")));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void superclassOverrideChangeMustNotReportInPlaceSuccessWhileExistingInstanceIsStale() {
        OverrideController.value = "old";
        final OverrideController existing = new OverrideController();
        assertEquals("old", existing.message());
        GrailsRefreshSequencer.rememberPreviousClassBytes(OverrideController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(OverrideController.class), "initialMessage", "old"));
        OverrideController.value = "new";
        final OverrideController fresh = new OverrideController();
        assertEquals("old", existing.message());
        assertEquals("new", fresh.message());
        OverrideController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime,
            "grails-app/controllers/demo/OverrideController.groovy",
            GrailsArtefactType.CONTROLLER, OverrideController.class);

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/OverrideController.groovy")));

        assertTrue(OverrideController.calls.isEmpty(),
            () -> "decision executed application code: " + OverrideController.calls);
        assertFalse(outcome.success() && "old".equals(existing.message()) && "new".equals(fresh.message()),
            () -> "IN_PLACE success while the existing instance is stale: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void inheritedInitializerOverrideHelperMustNotReportInPlaceSuccess() {
        LeafHelperController.value = "old";
        final LeafHelperController existing = new LeafHelperController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(LeafHelperController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(LeafHelperController.class), "helper", "old"));
        LeafHelperController.value = "new";
        final LeafHelperController fresh = new LeafHelperController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        LeafHelperController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/LeafHelperController.groovy",
            GrailsArtefactType.CONTROLLER, LeafHelperController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/LeafHelperController.groovy")));

        assertTrue(LeafHelperController.calls.isEmpty(),
            () -> "decision executed application code: " + LeafHelperController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "IN_PLACE success while the existing instance keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "inherited override helper change stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertFalse(outcome.detail().contains("unexpectedly requires"), outcome::detail);
    }

    @Test
    void inheritedOverrideEvidenceRequiresContextRebuild() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(LeafHelperController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(LeafHelperController.class), "evidence", "controller-v0"));
        LeafHelperController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/LeafHelperController.groovy",
            GrailsArtefactType.CONTROLLER, LeafHelperController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/LeafHelperController.groovy")));

        assertTrue(LeafHelperController.calls.isEmpty(),
            () -> "decision executed application code: " + LeafHelperController.calls);
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void lifecycleHelperChangeMustNotLeaveExistingSingletonCachedValue() {
        for (final Class<? extends CachedProbe> type : List.of(
            PostConstructService.class, AfterPropertiesSetService.class)) {
            GrailsRefreshSequencer.clearPreviousClassBytes();
            lifecycleValue = "old";
            final CachedProbe existing = newProbe(type);
            existing.initialize();
            assertEquals("old", existing.cached(), type.getSimpleName());
            GrailsRefreshSequencer.rememberPreviousClassBytes(type,
                ControllerRefreshEvidence.returningConstant(
                    ControllerRefreshEvidence.resourceBytes(type), "helper", "old"));
            lifecycleValue = "new";
            final CachedProbe fresh = newProbe(type);
            fresh.initialize();
            assertEquals("old", existing.cached(), type.getSimpleName());
            assertEquals("new", fresh.cached(), type.getSimpleName());
            lifecycleCalls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final String path = "grails-app/services/demo/" + type.getSimpleName() + ".groovy";
            final GrailsPostRedefinitionHandler handler = handlerFor(
                runtime, path, GrailsArtefactType.SERVICE, type);

            final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(path)));

            assertTrue(lifecycleCalls.isEmpty(),
                () -> type.getSimpleName() + " decision executed application code: " + lifecycleCalls);
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> type.getSimpleName() + " IN_PLACE success while the existing singleton keeps the old helper: "
                    + outcome.detail() + " invocations=" + runtime.invocations);
        }
    }

    @Test
    void compileStaticClosureNamespaceChangeMustNotify() throws Exception {
        final Map<String, byte[]> previous = closureNamespace("old");
        final Map<String, byte[]> current = closureNamespace("new");
        final byte[] previousOuter = classBytes(previous, "ClosureNamespaceController");
        final byte[] currentOuter = classBytes(current, "ClosureNamespaceController");
        assertEquals(methodBody(previousOuter, "getNamespace"), methodBody(currentOuter, "getNamespace"),
            "closure result must live in the companion, not the getter body");
        final Class<?> type = new MapLoader(current).load("ClosureNamespaceController");
        clearGroovyCalls(type);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type, previousOuter);
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime,
            "grails-app/controllers/demo/ClosureNamespaceController.groovy",
            GrailsArtefactType.CONTROLLER, type);

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ClosureNamespaceController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void compileStaticInitializerClosureMustNotReportInPlaceSuccess() throws Exception {
        final Map<String, byte[]> previous = closureInitializer("old");
        final Map<String, byte[]> current = closureInitializer("new");
        final byte[] previousOuter = classBytes(previous, "ClosureInitController");
        final byte[] currentOuter = classBytes(current, "ClosureInitController");
        final Map<String, byte[]> previousCompanions = nestedClasses(previous, "ClosureInitController");
        final Map<String, byte[]> currentCompanions = nestedClasses(current, "ClosureInitController");
        assertEquals(previousCompanions.keySet(), currentCompanions.keySet(),
            () -> "companion names changed: previous=" + previous.keySet() + " current=" + current.keySet());
        assertFalse(previousCompanions.isEmpty(), () -> "no companion was generated: " + previous.keySet());
        assertFalse(previousCompanions.entrySet().stream().allMatch(entry ->
            java.util.Arrays.equals(entry.getValue(), currentCompanions.get(entry.getKey()))),
            "closure literal must change a companion");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "constructor body changed with the closure literal");
        assertEquals(methodBody(previousOuter, "<clinit>"), methodBody(currentOuter, "<clinit>"),
            "static initializer changed with the closure literal");
        final Class<?> type = new MapLoader(current).load("ClosureInitController");
        clearGroovyCalls(type);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type, previousOuter);
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ClosureInitController.groovy",
            GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ClosureInitController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success(),
            () -> "in-place success while only the initializer closure changed: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "initializer closure companion stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void publishedInitializerClosureSnapshotMustNotReportInPlaceSuccess() throws Exception {
        final Map<String, byte[]> previous = closureInitializer("old");
        final Map<String, byte[]> current = closureInitializer("new");
        final byte[] previousOuter = classBytes(previous, "ClosureInitController");
        final byte[] currentOuter = classBytes(current, "ClosureInitController");
        final Map<String, byte[]> previousCompanions = nestedClasses(previous, "ClosureInitController");
        final Map<String, byte[]> currentCompanions = nestedClasses(current, "ClosureInitController");
        assertEquals(previousCompanions.keySet(), currentCompanions.keySet());
        assertFalse(previousCompanions.isEmpty(), () -> "no companion was generated: " + previous.keySet());
        assertFalse(previousCompanions.entrySet().stream().allMatch(entry ->
            Arrays.equals(entry.getValue(), currentCompanions.get(entry.getKey()))),
            "closure literal must change a companion");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "constructor body changed with the closure literal");
        assertEquals(methodBody(previousOuter, "<clinit>"), methodBody(currentOuter, "<clinit>"),
            "static initializer changed with the closure literal");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("ClosureInitController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        GrailsRefreshSequencer.clearPreviousClassBytes();
        clearGroovyCalls(type);
        final Path path = Path.of("grails-app/controllers/demo/ClosureInitController.groovy");
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime, path.toString(),
            GrailsArtefactType.CONTROLLER, type);

        handler.beforeRedefinition(List.of(path));
        final Map<String, byte[]> captured = ControllerRefreshEvidence.companionSnapshots(type);
        assertFalse(captured.isEmpty(), "companion snapshot absent after publication then beforeRedefinition");
        for (final Map.Entry<String, byte[]> entry : captured.entrySet()) {
            final String binary = entry.getKey().replace('/', '.');
            final byte[] oldBytes = previous.get(binary);
            final byte[] newBytes = current.get(binary);
            assertNotNull(oldBytes, () -> "snapshot is not a previous companion: " + binary);
            assertNotNull(newBytes, binary);
            assertFalse(Arrays.equals(oldBytes, newBytes), () -> "closure literal did not change " + binary);
            assertArrayEquals(oldBytes, entry.getValue(),
                () -> "beforeRedefinition snapshotted the published companion: " + binary);
        }

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)),
            () -> "in-place success while the existing instance keeps cached == old: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "published initializer closure stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void compileStaticClosureHelperMustNotReportInPlaceSuccessWhenCompanionBytesMatch() throws Exception {
        final Map<String, byte[]> previous = closureCallingHelper("old");
        final Map<String, byte[]> current = closureCallingHelper("new");
        final byte[] previousOuter = classBytes(previous, "ClosureHelperController");
        final byte[] currentOuter = classBytes(current, "ClosureHelperController");
        final Map<String, byte[]> previousCompanions = nestedClasses(previous, "ClosureHelperController");
        final Map<String, byte[]> currentCompanions = nestedClasses(current, "ClosureHelperController");
        assertEquals(previousCompanions.keySet(), currentCompanions.keySet(),
            () -> "companion names changed: previous=" + previous.keySet() + " current=" + current.keySet());
        assertFalse(previousCompanions.isEmpty(), () -> "no companion was generated: " + previous.keySet());
        assertTrue(previousCompanions.entrySet().stream().allMatch(entry ->
            Arrays.equals(entry.getValue(), currentCompanions.get(entry.getKey()))),
            "changing helper() must leave the closure companion bytes identical");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "constructor body changed with helper()");
        assertNotEquals(methodBody(previousOuter, "helper"), methodBody(currentOuter, "helper"),
            "helper() body must be the only owner change");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("ClosureHelperController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        final Path path = Path.of("grails-app/controllers/demo/ClosureHelperController.groovy");
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime, path.toString(),
            GrailsArtefactType.CONTROLLER, type);
        handler.beforeRedefinition(List.of(path));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentOuter));
        clearGroovyCalls(type);
        final Object fresh = type.getDeclaredConstructor().newInstance();

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertEquals("old", cachedField(existing));
        assertEquals("new", cachedField(fresh));
        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
            () -> "in-place success while existing stays old and a fresh instance is new: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "uncompared closure helper stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void nestedCompileStaticClosureHelperMustNotReportInPlaceSuccess() throws Exception {
        final Map<String, byte[]> previous = nestedClosureCallingHelper("old");
        final Map<String, byte[]> current = nestedClosureCallingHelper("new");
        final byte[] previousOuter = classBytes(previous, "NestedClosureHelperController");
        final byte[] currentOuter = classBytes(current, "NestedClosureHelperController");
        final Map<String, byte[]> previousCompanions = nestedClasses(previous, "NestedClosureHelperController");
        final Map<String, byte[]> currentCompanions = nestedClasses(current, "NestedClosureHelperController");
        assertEquals(previousCompanions.keySet(), currentCompanions.keySet(),
            () -> "companion names changed: previous=" + previous.keySet() + " current=" + current.keySet());
        assertTrue(previousCompanions.size() >= 2, () -> "nested closures did not emit two companions: " + previous.keySet());
        assertTrue(previousCompanions.entrySet().stream().allMatch(entry ->
            Arrays.equals(entry.getValue(), currentCompanions.get(entry.getKey()))),
            "changing helper() must leave both closure companions byte-identical");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "constructor body changed with helper()");
        assertNotEquals(methodBody(previousOuter, "helper"), methodBody(currentOuter, "helper"),
            "helper() body must be the only owner change");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("NestedClosureHelperController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        final Path path = Path.of("grails-app/controllers/demo/NestedClosureHelperController.groovy");
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime, path.toString(),
            GrailsArtefactType.CONTROLLER, type);
        handler.beforeRedefinition(List.of(path));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentOuter));
        clearGroovyCalls(type);
        final Object fresh = type.getDeclaredConstructor().newInstance();

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertEquals("old", cachedField(existing));
        assertEquals("new", cachedField(fresh));
        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
            () -> "in-place success while existing stays old and a fresh instance is new: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " metadataChanged=" + ControllerRefreshEvidence.metadataChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "nested closure helper stayed in place: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " metadataChanged=" + ControllerRefreshEvidence.metadataChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
    }

    @Test
    void reflectiveCompileStaticInitializerMustNotReportInPlaceSuccess() throws Exception {
        final Map<String, byte[]> previous = reflectiveInitializer("old");
        final Map<String, byte[]> current = reflectiveInitializer("new");
        final byte[] previousOuter = classBytes(previous, "ReflectiveInitController");
        final byte[] currentOuter = classBytes(current, "ReflectiveInitController");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "reflective initializer must keep the constructor bytes while helper() changes");
        assertNotEquals(methodBody(previousOuter, "helper"), methodBody(currentOuter, "helper"),
            "helper() body must change");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("ReflectiveInitController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        final Path path = Path.of("grails-app/controllers/demo/ReflectiveInitController.groovy");
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime, path.toString(),
            GrailsArtefactType.CONTROLLER, type);
        handler.beforeRedefinition(List.of(path));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentOuter));
        clearGroovyCalls(type);
        final Object fresh = type.getDeclaredConstructor().newInstance();

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertEquals("old", cachedField(existing));
        assertEquals("new", cachedField(fresh));
        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
            () -> "in-place success while reflective initialization keeps the old instance: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " metadataChanged=" + ControllerRefreshEvidence.metadataChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "reflective initializer looked unchanged: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " metadataChanged=" + ControllerRefreshEvidence.metadataChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
    }

    @Test
    void reflectiveCompileStaticNamespaceMustNotifyWhenHelperChanges() throws Exception {
        final Map<String, byte[]> previous = reflectiveNamespace("old");
        final Map<String, byte[]> current = reflectiveNamespace("new");
        final byte[] previousOuter = classBytes(previous, "ReflectiveNamespaceController");
        final byte[] currentOuter = classBytes(current, "ReflectiveNamespaceController");
        assertEquals(methodBody(previousOuter, "getNamespace"), methodBody(currentOuter, "getNamespace"),
            "reflective getter bytes must stay identical while helper() changes");
        assertNotEquals(methodBody(previousOuter, "helper"), methodBody(currentOuter, "helper"),
            "helper() body must change");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("ReflectiveNamespaceController");
        assertEquals("old", type.getDeclaredMethod("getNamespace").invoke(null));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        final Path path = Path.of("grails-app/controllers/demo/ReflectiveNamespaceController.groovy");
        final String[] served = {"old"};
        final List<String> invocations = new ArrayList<>();
        final GrailsRuntime runtime = new SuccessfulRuntime() {
            @Override
            public GrailsOperationResult informOfClassChange(final Class<?> changed) {
                invocations.add("inform:" + changed.getSimpleName());
                try {
                    served[0] = (String) changed.getDeclaredMethod("getNamespace").invoke(null);
                } catch (final ReflectiveOperationException exception) {
                    throw new IllegalStateException(exception);
                }
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> changed) {
                invocations.add("remove:" + changed.getSimpleName());
                return GrailsOperationResult.completed();
            }
        };
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                path, GrailsArtefactType.CONTROLLER, type, false, false)));
        handler.beforeRedefinition(List.of(path));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentOuter));
        clearGroovyCalls(type);
        assertEquals("new", type.getDeclaredMethod("getNamespace").invoke(null));
        clearGroovyCalls(type);

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertTrue(groovyCalls(type).isEmpty(),
            () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(invocations.isEmpty(), () -> "plugin notification ran: " + invocations);
        assertEquals("old", served[0],
            () -> "cached namespace must stay old: " + outcome.detail() + " invocations=" + invocations);
    }

    @Test
    void missingPreviousConstructorConstantMustNotReportInPlaceSuccess() throws Exception {
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(ConstantInitController.class);
        final byte[] current = replaceConstructorString(previous, "old", "new");
        assertNotEquals(methodBody(previous, "<init>"), methodBody(current, "<init>"),
            "constructor constant did not change");
        GrailsRefreshSequencer.clearPreviousClassBytes();
        assertFalse(ControllerRefreshEvidence.initializerChanged(ConstantInitController.class, previous),
            "identical constructor bytes are unchanged when the previous snapshot exists");
        final ConstantInitController existing = new ConstantInitController();
        assertEquals("old", cachedField(existing));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(ConstantInitController.class, current));
        try {
            final ConstantInitController fresh = new ConstantInitController();
            assertEquals("new", cachedField(fresh));
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ConstantInitController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final Path path = Path.of("grails-app/controllers/demo/ConstantInitController.groovy");
            final PostRedefinitionOutcome outcome = handlerFor(runtime, path.toString(),
                GrailsArtefactType.CONTROLLER, ConstantInitController.class).afterRedefinition(List.of(path));

            assertEquals("old", cachedField(existing));
            assertEquals("new", cachedField(fresh));
            assertTrue(ConstantInitController.calls.isEmpty(),
                () -> "decision executed application code: " + ConstantInitController.calls);
            assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
                () -> "in-place success while the existing instance keeps cached == old: " + outcome.detail()
                    + " initializerChanged="
                    + ControllerRefreshEvidence.initializerChanged(ConstantInitController.class, null)
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "missing constructor snapshot looked unchanged: " + outcome.detail()
                    + " initializerChanged="
                    + ControllerRefreshEvidence.initializerChanged(ConstantInitController.class, null)
                    + " invocations=" + runtime.invocations);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(ConstantInitController.class, previous));
        }
    }

    @Test
    void nestedClosureEvidenceRequiresContextRebuild() throws Exception {
        final Map<String, byte[]> current = nestedClosureCallingHelper("kept");
        final Class<?> type = new MapLoader(current).load("NestedClosureHelperController");
        ControllerRefreshEvidence.rememberCompanionSnapshots(type);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(
                classBytes(current, "NestedClosureHelperController"), "evidence", "controller-v0"));
        clearGroovyCalls(type);
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/NestedClosureHelperController.groovy",
            GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/NestedClosureHelperController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void applicationHelperCalledFromInitializerMustNotReportInPlaceSuccess() {
        ApplicationHelper.value = "old";
        final ExternalInitController existing = new ExternalInitController();
        ApplicationHelper.value = "new";
        final ExternalInitController fresh = new ExternalInitController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ExternalInitController.class,
            ControllerRefreshEvidence.snapshotBytes(ExternalInitController.class));
        ExternalInitController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ExternalInitController.groovy",
            GrailsArtefactType.CONTROLLER, ExternalInitController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ExternalInitController.groovy")));

        assertTrue(ExternalInitController.calls.isEmpty(),
            () -> "decision executed application code: " + ExternalInitController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while the existing instance keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "initializer call to an uncompared helper stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void applicationHelperCalledFromLifecycleMustNotReportInPlaceSuccess() {
        ApplicationHelper.value = "old";
        final ExternalLifecycle existing = new ExternalLifecycle();
        existing.afterPropertiesSet();
        ApplicationHelper.value = "new";
        final ExternalLifecycle fresh = new ExternalLifecycle();
        fresh.afterPropertiesSet();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ExternalLifecycle.class,
            ControllerRefreshEvidence.snapshotBytes(ExternalLifecycle.class));
        ExternalLifecycle.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/services/demo/ExternalLifecycle.groovy",
            GrailsArtefactType.SERVICE, ExternalLifecycle.class).afterRedefinition(List.of(Path.of(
            "grails-app/services/demo/ExternalLifecycle.groovy")));

        assertTrue(ExternalLifecycle.calls.isEmpty(),
            () -> "decision executed application code: " + ExternalLifecycle.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while the existing singleton keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "lifecycle call to an uncompared helper stayed in place: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void ordinaryEvidenceCallingApplicationHelperMustNotSkip() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(EvidenceCaller.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(EvidenceCaller.class), "evidence", "controller-v0"));
        EvidenceCaller.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/EvidenceCaller.groovy",
            GrailsArtefactType.CONTROLLER, EvidenceCaller.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/EvidenceCaller.groovy")));

        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(EvidenceCaller.calls.isEmpty(),
            () -> "decision executed application code: " + EvidenceCaller.calls);
    }

    @Test
    void compileStaticInitializerClosureEvidenceRequiresContextRebuild() throws Exception {
        final Map<String, byte[]> current = closureInitializer("kept");
        final Class<?> type = new MapLoader(current).load("ClosureInitController");
        ControllerRefreshEvidence.rememberCompanionSnapshots(type);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(
                classBytes(current, "ClosureInitController"), "evidence", "controller-v0"));
        clearGroovyCalls(type);
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ClosureInitController.groovy",
            GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ClosureInitController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void staleInitializerMustNotBeARollbackFailure() {
        InitializerController.value = "old";
        final InitializerController existing = new InitializerController();
        InitializerController.value = "new";
        final InitializerController fresh = new InitializerController();
        assertEquals("old", existing.message());
        assertEquals("new", fresh.message());
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime,
            "grails-app/controllers/demo/InitializerController.groovy",
            GrailsArtefactType.CONTROLLER, InitializerController.class);

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/InitializerController.groovy")));

        assertFalse(outcome.success() && "old".equals(existing.message()) && "new".equals(fresh.message()),
            () -> "IN_PLACE success while the existing instance is stale: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertFalse(outcome.detail().contains("unexpectedly requires"),
            () -> "stale initializer is a failure ReloadEngine rolls back: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
    }

    @Test
    void staleInitializerRebuildReplacesContextInsteadOfLeavingOldHelper() {
        InitializerController.value = "old";
        final InitializerController existing = new InitializerController();
        InitializerController.value = "new";
        final AtomicInteger replacements = new AtomicInteger();
        final GrailsContextRebuildHandler rebuild = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            new RecordingRuntime(),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, InitializerController.class, false, false)),
            sources -> {
                replacements.incrementAndGet();
                return RebuildOutcome.success(java.time.Duration.ZERO, "context replaced");
            });

        final RebuildOutcome outcome = rebuild.rebuild(List.of(Path.of(
            "grails-app/controllers/demo/InitializerController.groovy")));

        assertEquals(1, replacements.get(), outcome::detail);
        assertTrue(outcome.success(), outcome::detail);
        assertFalse("old".equals(existing.message()) && outcome.detail().contains("in place"),
            () -> "old helper left as an in-place result: " + outcome.detail());
    }

    @Test
    void ordinaryEvidenceRebuildsControllerButStillSkipsService() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(OverrideController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(OverrideController.class), "evidence", "controller-v0"));
        OverrideController.calls.clear();
        final RecordingRuntime controller = new RecordingRuntime();
        final PostRedefinitionOutcome controllerOutcome = handlerFor(controller,
            "grails-app/controllers/demo/OverrideController.groovy",
            GrailsArtefactType.CONTROLLER, OverrideController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/OverrideController.groovy")));
        assertFalse(controllerOutcome.success(), controllerOutcome::detail);
        assertTrue(controllerOutcome.contextRebuildRequired(), controllerOutcome::detail);
        assertTrue(controller.invocations.isEmpty(), controllerOutcome::detail);
        assertTrue(OverrideController.calls.isEmpty(), () -> "decision executed " + OverrideController.calls);

        GrailsRefreshSequencer.clearPreviousClassBytes();
        lifecycleValue = "old";
        GrailsRefreshSequencer.rememberPreviousClassBytes(PostConstructService.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(PostConstructService.class), "evidence", "service-v0"));
        lifecycleCalls.clear();
        final RecordingRuntime service = new RecordingRuntime();
        final PostRedefinitionOutcome serviceOutcome = handlerFor(service,
            "grails-app/services/demo/PostConstructService.groovy",
            GrailsArtefactType.SERVICE, PostConstructService.class).afterRedefinition(List.of(Path.of(
            "grails-app/services/demo/PostConstructService.groovy")));
        assertTrue(serviceOutcome.success(), serviceOutcome::detail);
        assertFalse(serviceOutcome.contextRebuildRequired(), serviceOutcome::detail);
        assertEquals(List.of("remove:PostConstructService"), service.invocations, serviceOutcome::detail);
        assertTrue(lifecycleCalls.isEmpty(), () -> "decision executed " + lifecycleCalls);
    }

    @Test
    void settingsActionConstantEditRequiresContextRebuild() {
        GrailsRefreshSequencer.clearPreviousClassBytes();
        SettingsActionController.calls.clear();
        GrailsRefreshSequencer.rememberPreviousClassBytes(SettingsActionController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(SettingsActionController.class), "evidence", "controller-v0"));
        final RecordingRuntime evidenceRuntime = new RecordingRuntime();
        final PostRedefinitionOutcome evidenceOutcome = handlerFor(evidenceRuntime,
            "grails-app/controllers/demo/SettingsActionController.groovy",
            GrailsArtefactType.CONTROLLER, SettingsActionController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/SettingsActionController.groovy")));
        assertFalse(evidenceOutcome.success(), evidenceOutcome::detail);
        assertTrue(evidenceOutcome.contextRebuildRequired(),
            () -> "evidence body edit must request a rebuild: " + evidenceOutcome.detail()
                + " invocations=" + evidenceRuntime.invocations);
        assertTrue(evidenceRuntime.invocations.isEmpty(), evidenceOutcome::detail);
        assertTrue(SettingsActionController.calls.isEmpty(),
            () -> "decision executed application code: " + SettingsActionController.calls);

        GrailsRefreshSequencer.clearPreviousClassBytes();
        SettingsActionController.calls.clear();
        GrailsRefreshSequencer.rememberPreviousClassBytes(SettingsActionController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(SettingsActionController.class), "index", "index-v0"));
        final RecordingRuntime indexRuntime = new RecordingRuntime();
        final PostRedefinitionOutcome indexOutcome = handlerFor(indexRuntime,
            "grails-app/controllers/demo/SettingsActionController.groovy",
            GrailsArtefactType.CONTROLLER, SettingsActionController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/SettingsActionController.groovy")));
        assertFalse(indexOutcome.success(), indexOutcome::detail);
        assertTrue(indexOutcome.contextRebuildRequired(),
            () -> "index body edit must request a rebuild: " + indexOutcome.detail()
                + " invocations=" + indexRuntime.invocations);
        assertTrue(indexRuntime.invocations.isEmpty(), indexOutcome::detail);
        assertTrue(SettingsActionController.calls.isEmpty(),
            () -> "decision executed application code: " + SettingsActionController.calls);
    }

    @Test
    void closureNamespaceEvidenceChangeRequiresContextRebuildWhenCompanionIsUnchanged() throws Exception {
        final Map<String, byte[]> current = closureNamespace("kept");
        final Class<?> type = new MapLoader(current).load("ClosureNamespaceController");
        ControllerRefreshEvidence.rememberCompanionSnapshots(type);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(
                classBytes(current, "ClosureNamespaceController"), "evidence", "controller-v0"));
        clearGroovyCalls(type);
        final RecordingRuntime runtime = new RecordingRuntime();

        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ClosureNamespaceController.groovy",
            GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ClosureNamespaceController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed " + groovyCalls(type));
        assertFalse(outcome.success(), outcome::detail);
        assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        assertTrue(runtime.invocations.isEmpty(), outcome::detail);
    }

    @Test
    void methodHandleInitializerMustNotSkipWhenOnlyHelperChanges() {
        MethodHandleInitController.value = "old";
        final MethodHandleInitController existing = new MethodHandleInitController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(MethodHandleInitController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(MethodHandleInitController.class), "helper", "old"));
        MethodHandleInitController.value = "new";
        final MethodHandleInitController fresh = new MethodHandleInitController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        MethodHandleInitController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/MethodHandleInitController.groovy",
            GrailsArtefactType.CONTROLLER, MethodHandleInitController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/MethodHandleInitController.groovy")));

        assertTrue(MethodHandleInitController.calls.isEmpty(),
            () -> "decision executed application code: " + MethodHandleInitController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while method-handle initialization keeps the old instance: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "method-handle initializer looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void jdkCallReceivingControllerMustNotSkipWhenToStringChanges() {
        ValueOfController.value = "old";
        final ValueOfController existing = new ValueOfController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ValueOfController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ValueOfController.class), "toString", "old"));
        ValueOfController.value = "new";
        final ValueOfController fresh = new ValueOfController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        ValueOfController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ValueOfController.groovy",
            GrailsArtefactType.CONTROLLER, ValueOfController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ValueOfController.groovy")));

        assertTrue(ValueOfController.calls.isEmpty(),
            () -> "decision executed application code: " + ValueOfController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while String.valueOf(this) keeps the old instance: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "JDK call that receives the controller looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void companionCaptureValueOfMustNotSkipWhenOnlyMessageChanges() {
        CompanionCaptureController.value = "old";
        final CompanionCaptureController existing = new CompanionCaptureController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(CompanionCaptureController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(CompanionCaptureController.class), "message", "old"));
        ControllerRefreshEvidence.rememberCompanionSnapshots(CompanionCaptureController.class);
        CompanionCaptureController.value = "new";
        final CompanionCaptureController fresh = new CompanionCaptureController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        CompanionCaptureController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/CompanionCaptureController.groovy",
            GrailsArtefactType.CONTROLLER, CompanionCaptureController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/CompanionCaptureController.groovy")));

        assertTrue(CompanionCaptureController.calls.isEmpty(),
            () -> "decision executed application code: " + CompanionCaptureController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while Capture.valueOf keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "companion String.valueOf(owner) looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:CompanionCaptureController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void groovyInvokeMethodMustNotSkipWhenOnlyMessageChanges() {
        InvokerMessageController.value = "old";
        final InvokerMessageController existing = new InvokerMessageController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(InvokerMessageController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(InvokerMessageController.class), "message", "old"));
        InvokerMessageController.value = "new";
        final InvokerMessageController fresh = new InvokerMessageController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        InvokerMessageController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/InvokerMessageController.groovy",
            GrailsArtefactType.CONTROLLER, InvokerMessageController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/InvokerMessageController.groovy")));

        assertTrue(InvokerMessageController.calls.isEmpty(),
            () -> "decision executed application code: " + InvokerMessageController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while InvokerHelper.invokeMethod keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "Groovy invokeMethod(this, \"message\") looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void objectParameterCaptureMustNotSkipWhenOnlyMessageChanges() {
        ObjectCaptureController.value = "old";
        final ObjectCaptureController existing = new ObjectCaptureController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ObjectCaptureController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ObjectCaptureController.class), "message", "old"));
        ControllerRefreshEvidence.rememberCompanionSnapshots(ObjectCaptureController.class);
        ObjectCaptureController.value = "new";
        final ObjectCaptureController fresh = new ObjectCaptureController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        ObjectCaptureController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ObjectCaptureController.groovy",
            GrailsArtefactType.CONTROLLER, ObjectCaptureController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ObjectCaptureController.groovy")));

        assertTrue(ObjectCaptureController.calls.isEmpty(),
            () -> "decision executed application code: " + ObjectCaptureController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while Capture.capture(Object) keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "Object parameter alias looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void sameClassCaptureMustNotSkipWhenOnlyGetMessageChanges() {
        SameClassCaptureController.value = "old";
        final SameClassCaptureController existing = new SameClassCaptureController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(SameClassCaptureController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(SameClassCaptureController.class), "getMessage", "old"));
        SameClassCaptureController.value = "new";
        final SameClassCaptureController fresh = new SameClassCaptureController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        SameClassCaptureController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/SameClassCaptureController.groovy",
            GrailsArtefactType.CONTROLLER, SameClassCaptureController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/SameClassCaptureController.groovy")));

        assertTrue(SameClassCaptureController.calls.isEmpty(),
            () -> "decision executed application code: " + SameClassCaptureController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while capture(this) keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "same-class capture(Object) passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void inheritedDefaultLifecycleMustNotSkipWhenOnlyMessageChanges() throws Exception {
        DefaultLifecycleController.value = "old";
        final DefaultLifecycleController existing = new DefaultLifecycleController();
        existing.afterPropertiesSet();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(DefaultLifecycleController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(DefaultLifecycleController.class), "message", "old"));
        DefaultLifecycleController.value = "new";
        final DefaultLifecycleController fresh = new DefaultLifecycleController();
        fresh.afterPropertiesSet();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        DefaultLifecycleController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/DefaultLifecycleController.groovy",
            GrailsArtefactType.CONTROLLER, DefaultLifecycleController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/DefaultLifecycleController.groovy")));

        assertTrue(DefaultLifecycleController.calls.isEmpty(),
            () -> "decision executed application code: " + DefaultLifecycleController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a default afterPropertiesSet keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "inherited default afterPropertiesSet looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void interfaceDefaultBodyChangeMustNotSkipWhenSetterIsUnchanged() throws Exception {
        final InterfaceDefaultController existing = new InterfaceDefaultController();
        existing.afterPropertiesSet();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.snapshotPrevious(InterfaceDefaultController.class);
        final Class<?> lifecycle = ReloadableLifecycle.class;
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(lifecycle);
        final byte[] current = replaceMethodConstant(previous, "afterPropertiesSet", "old", "new");
        assertNotEquals(methodBody(previous, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "default afterPropertiesSet must change");
        assertEquals(methodBody(previous, "setCached"), methodBody(current, "setCached"),
            "setter must stay unchanged");
        final byte[] controllerBytes = ControllerRefreshEvidence.snapshotBytes(InterfaceDefaultController.class);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(lifecycle, current));
        try {
            publishDefined(lifecycle, current);
            assertArrayEquals(controllerBytes, ControllerRefreshEvidence.snapshotBytes(InterfaceDefaultController.class),
                "controller setter must stay unchanged");
            final InterfaceDefaultController fresh = new InterfaceDefaultController();
            fresh.afterPropertiesSet();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            InterfaceDefaultController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/InterfaceDefaultController.groovy",
                GrailsArtefactType.CONTROLLER, InterfaceDefaultController.class).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/InterfaceDefaultController.groovy")));

            assertTrue(InterfaceDefaultController.calls.isEmpty(),
                () -> "decision executed application code: " + InterfaceDefaultController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while a default afterPropertiesSet keeps the old value: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "reloaded interface default afterPropertiesSet looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:InterfaceDefaultController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(lifecycle, previous));
            publishDefined(lifecycle, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InterfaceDefaultController.calls.clear();
        }
    }

    @Test
    void arrayCompanionCaptureMustNotSkipWhenOnlyGetMessageChanges() {
        ArrayCompanionController.value = "old";
        final ArrayCompanionController existing = new ArrayCompanionController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ArrayCompanionController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ArrayCompanionController.class), "getMessage", "old"));
        ControllerRefreshEvidence.rememberCompanionSnapshots(ArrayCompanionController.class);
        ArrayCompanionController.value = "new";
        final ArrayCompanionController fresh = new ArrayCompanionController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        ArrayCompanionController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ArrayCompanionController.groovy",
            GrailsArtefactType.CONTROLLER, ArrayCompanionController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ArrayCompanionController.groovy")));

        assertTrue(ArrayCompanionController.calls.isEmpty(),
            () -> "decision executed application code: " + ArrayCompanionController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while an array alias keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "companion array load of the controller looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void compileDynamicClosureMustNotSkipWhenOnlyHelperChanges() throws Exception {
        final Map<String, byte[]> classes = compileGroovy("DynamicHelperController.groovy", """
            class DynamicHelperController {
                static final java.util.List calls = []
                static String value = 'old'
                final String cached = ({ -> helper() }).call()
                String helper() { return value }
                String call() { return 'stable' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return helper() }
            }
            """);
        final MapLoader loader = new MapLoader(classes);
        final Class<?> type = loader.load("DynamicHelperController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        GrailsRefreshSequencer.rememberPreviousClassBytes(type,
            ControllerRefreshEvidence.returningConstant(classBytes(classes, "DynamicHelperController"), "helper", "old"));
        ControllerRefreshEvidence.rememberCompanionSnapshots(type);
        final java.lang.reflect.Field value = type.getDeclaredField("value");
        value.setAccessible(true);
        value.set(null, "new");
        clearGroovyCalls(type);
        final Object fresh = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        assertEquals("new", cachedField(fresh));
        clearGroovyCalls(type);
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/DynamicHelperController.groovy",
            GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/DynamicHelperController.groovy")));

        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
            () -> "in-place success while a dynamic closure keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "CompileDynamic closure helper looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void closureBeanWrapperMustNotSkipWhenOnlyGetMessageChanges() {
        ClosureBeanController.value = "old";
        final ClosureBeanController existing = new ClosureBeanController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ClosureBeanController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ClosureBeanController.class), "getMessage", "old"));
        ControllerRefreshEvidence.rememberCompanionSnapshots(ClosureBeanController.class);
        ClosureBeanController.value = "new";
        final ClosureBeanController fresh = new ClosureBeanController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        ClosureBeanController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ClosureBeanController.groovy",
            GrailsArtefactType.CONTROLLER, ClosureBeanController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ClosureBeanController.groovy")));

        assertTrue(ClosureBeanController.calls.isEmpty(),
            () -> "decision executed application code: " + ClosureBeanController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a closure BeanWrapper keeps the old getter: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "closure BeanWrapper getMessage looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void constructorLambdaValueOfMustNotSkipWhenOnlyMessageChanges() {
        ConstructorLambdaController.value = "old";
        final ConstructorLambdaController existing = new ConstructorLambdaController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ConstructorLambdaController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ConstructorLambdaController.class), "message", "old"));
        ConstructorLambdaController.value = "new";
        final ConstructorLambdaController fresh = new ConstructorLambdaController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        ConstructorLambdaController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/ConstructorLambdaController.groovy",
            GrailsArtefactType.CONTROLLER, ConstructorLambdaController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ConstructorLambdaController.groovy")));

        assertTrue(ConstructorLambdaController.calls.isEmpty(),
            () -> "decision executed application code: " + ConstructorLambdaController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a constructor lambda keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "constructor lambda String.valueOf(this) looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:ConstructorLambdaController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void ownerMethodBetweenClosuresMustNotSkipWhenOnlyHelperChanges() throws Exception {
        final Map<String, byte[]> previous = ownerClosureCallingHelper("old");
        final Map<String, byte[]> current = ownerClosureCallingHelper("new");
        final byte[] previousOuter = classBytes(previous, "OwnerClosureController");
        final byte[] currentOuter = classBytes(current, "OwnerClosureController");
        final Map<String, byte[]> previousCompanions = nestedClasses(previous, "OwnerClosureController");
        final Map<String, byte[]> currentCompanions = nestedClasses(current, "OwnerClosureController");
        assertEquals(previousCompanions.keySet(), currentCompanions.keySet(),
            () -> "companion names changed: previous=" + previous.keySet() + " current=" + current.keySet());
        assertTrue(previousCompanions.size() >= 2,
            () -> "owner-method closures did not emit two companions: " + previous.keySet());
        assertTrue(previousCompanions.entrySet().stream().allMatch(entry ->
            Arrays.equals(entry.getValue(), currentCompanions.get(entry.getKey()))),
            "changing helper() must leave both closure companions byte-identical");
        assertEquals(methodBody(previousOuter, "<init>"), methodBody(currentOuter, "<init>"),
            "constructor body changed with helper()");
        assertEquals(methodBody(previousOuter, "first"), methodBody(currentOuter, "first"),
            "first() body changed with helper()");
        assertNotEquals(methodBody(previousOuter, "helper"), methodBody(currentOuter, "helper"),
            "helper() body must be the only owner change");
        final MapLoader loader = new MapLoader(previous);
        final Class<?> type = loader.load("OwnerClosureController");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", cachedField(existing));
        for (final Map.Entry<String, byte[]> entry : previous.entrySet()) {
            DefinedClassBytes.committed(Class.forName(entry.getKey(), false, loader), entry.getValue());
        }
        loader.publish(current);
        final Path path = Path.of("grails-app/controllers/demo/OwnerClosureController.groovy");
        final RecordingRuntime runtime = new RecordingRuntime();
        final GrailsPostRedefinitionHandler handler = handlerFor(runtime, path.toString(),
            GrailsArtefactType.CONTROLLER, type);
        handler.beforeRedefinition(List.of(path));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentOuter));
        clearGroovyCalls(type);
        final Object fresh = type.getDeclaredConstructor().newInstance();

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(path));

        assertEquals("old", cachedField(existing));
        assertEquals("new", cachedField(fresh));
        assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
        assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
            () -> "in-place success while an owner method sits between closures: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "owner-method closure helper stayed in place: " + outcome.detail()
                + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, previousOuter)
                + " invocations=" + runtime.invocations);
    }

    @Test
    void autowiredSetterMustNotSkipWhenOnlyHelperChanges() {
        AutowiredSetterController.value = "old";
        final AutowiredSetterController existing = new AutowiredSetterController();
        existing.setDependency("seed");
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(AutowiredSetterController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(AutowiredSetterController.class), "helper", "old"));
        AutowiredSetterController.value = "new";
        final AutowiredSetterController fresh = new AutowiredSetterController();
        fresh.setDependency("seed");
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        AutowiredSetterController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/AutowiredSetterController.groovy",
            GrailsArtefactType.CONTROLLER, AutowiredSetterController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/AutowiredSetterController.groovy")));

        assertTrue(AutowiredSetterController.calls.isEmpty(),
            () -> "decision executed application code: " + AutowiredSetterController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while the autowired setter keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "autowired setter looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void metaAutowiredMustNotSkipWhenOnlyMessageChanges() {
        MetaAutowiredController.value = "old";
        final MetaAutowiredController existing = new MetaAutowiredController();
        existing.configure();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(MetaAutowiredController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(MetaAutowiredController.class), "message", "old"));
        MetaAutowiredController.value = "new";
        final MetaAutowiredController fresh = new MetaAutowiredController();
        fresh.configure();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        MetaAutowiredController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/MetaAutowiredController.groovy",
            GrailsArtefactType.CONTROLLER, MetaAutowiredController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/MetaAutowiredController.groovy")));

        assertTrue(MetaAutowiredController.calls.isEmpty(),
            () -> "decision executed application code: " + MetaAutowiredController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a meta-autowired method keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "meta-autowired configure() was not an initialization root: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void applicationInitReceivingControllerMustNotSkipWhenOnlyHelperChanges() {
        CallbackInitController.value = "old";
        final CallbackInitController existing = new CallbackInitController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(CallbackInitController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(CallbackInitController.class), "helper", "old"));
        CallbackInitController.value = "new";
        final CallbackInitController fresh = new CallbackInitController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        CallbackInitController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/CallbackInitController.groovy",
            GrailsArtefactType.CONTROLLER, CallbackInitController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/CallbackInitController.groovy")));

        assertTrue(CallbackInitController.calls.isEmpty(),
            () -> "decision executed application code: " + CallbackInitController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while an application constructor keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "application <init> callback looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void superclassPrivateInitMustNotSkipWhenSubclassHelperChanges() {
        PrivateInitController.value = "old";
        final PrivateInitController existing = new PrivateInitController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(PrivateInitController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(PrivateInitController.class), "helper", "old"));
        PrivateInitController.value = "new";
        final PrivateInitController fresh = new PrivateInitController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        PrivateInitController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/PrivateInitController.groovy",
            GrailsArtefactType.CONTROLLER, PrivateInitController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/PrivateInitController.groovy")));

        assertTrue(PrivateInitController.calls.isEmpty(),
            () -> "decision executed application code: " + PrivateInitController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while superclass private init keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "superclass private init followed the subclass method: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void sameSourceSuperclassHelperMustNotHideBehindChildMethod() throws Exception {
        final Map<String, byte[]> classes = sameNameControllers();
        final MapLoader loader = new MapLoader(classes);
        final Class<?> base = loader.load("SameNameBase");
        final Class<?> type = loader.load("SameNameController");
        final byte[] previousBase = classBytes(classes, "SameNameBase");
        final byte[] currentBase = ControllerRefreshEvidence.returningConstant(previousBase, "helper", "new");
        assertTrue(methodBody(classBytes(classes, "SameNameController"), "helper").contains("ldc:stable"),
            "child helper must stay the unrelated method");
        assertTrue(methodBody(previousBase, "helper").contains("ldc:old"), "superclass helper starts at old");
        assertTrue(methodBody(currentBase, "helper").contains("ldc:new"), "superclass helper body must change");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", inheritedCached(existing));
        GrailsRefreshSequencer.snapshotPrevious(type);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(base, currentBase));
        try {
            publishDefined(base, currentBase);
            final Object fresh = type.getDeclaredConstructor().newInstance();
            assertEquals("old", inheritedCached(existing));
            assertEquals("new", inheritedCached(fresh));
            clearGroovyCalls(type);
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/SameNameController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/SameNameController.groovy")));

            assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
            assertFalse(outcome.success() && "old".equals(inheritedCached(existing))
                && "new".equals(inheritedCached(fresh)),
                () -> "in-place success while a superclass helper keeps the old value: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "child method hid the superclass helper: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(base, previousBase));
            publishDefined(base, previousBase);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void sameSourceUnchangedSuperclassHelperRequiresRebuildForEvidenceBody() throws Exception {
        final Map<String, byte[]> classes = sameNameControllers();
        final MapLoader loader = new MapLoader(classes);
        loader.load("SameNameBase");
        final Class<?> type = loader.load("SameNameController");
        final byte[] previousController = classBytes(classes, "SameNameController");
        final byte[] currentController = ControllerRefreshEvidence.returningConstant(
            previousController, "evidence", "new");
        assertEquals(methodBody(previousController, "helper"), methodBody(currentController, "helper"),
            "child helper must stay unchanged");
        assertNotEquals(methodBody(previousController, "evidence"), methodBody(currentController, "evidence"),
            "only evidence() should change");
        GrailsRefreshSequencer.snapshotPrevious(type);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentController));
        try {
            publishDefined(type, currentController);
            clearGroovyCalls(type);
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/SameNameController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/SameNameController.groovy")));

            assertTrue(groovyCalls(type).isEmpty(), () -> "decision executed application code: " + groovyCalls(type));
            assertFalse(outcome.success(), outcome::detail);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "controller evidence body edit must request a rebuild: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(runtime.invocations.isEmpty(), outcome::detail);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, previousController));
            publishDefined(type, previousController);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void identityValueOfMustNotReportInPlaceSuccessWhenOnlyToStringChanges() {
        IdentityValueController.value = "old";
        final IdentityValueController existing = new IdentityValueController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(IdentityValueController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(IdentityValueController.class), "toString", "old"));
        IdentityValueController.value = "new";
        final IdentityValueController fresh = new IdentityValueController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        IdentityValueController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/IdentityValueController.groovy",
            GrailsArtefactType.CONTROLLER, IdentityValueController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/IdentityValueController.groovy")));

        assertTrue(IdentityValueController.calls.isEmpty(),
            () -> "decision executed application code: " + IdentityValueController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while String.valueOf(identity()) keeps the old instance: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "identity() passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void messageIdentityValueOfMustNotSkipWhenOnlyMessageChanges() {
        MessageIdentityController.value = "old";
        final MessageIdentityController existing = new MessageIdentityController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(MessageIdentityController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(MessageIdentityController.class), "message", "old"));
        MessageIdentityController.value = "new";
        final MessageIdentityController fresh = new MessageIdentityController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        MessageIdentityController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/MessageIdentityController.groovy",
            GrailsArtefactType.CONTROLLER, MessageIdentityController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/MessageIdentityController.groovy")));

        assertTrue(MessageIdentityController.calls.isEmpty(),
            () -> "decision executed application code: " + MessageIdentityController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while String.valueOf(identity()) keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "identity() returned to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void stringBuilderCharAtMustNotReportInPlaceSuccess() {
        CharAtController.value = "old";
        final CharAtController existing = new CharAtController();
        assertEquals("o", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(CharAtController.class,
            returningCharConstant(ControllerRefreshEvidence.resourceBytes(CharAtController.class), "charAt", 'o'));
        CharAtController.value = "new";
        final CharAtController fresh = new CharAtController();
        assertEquals("o", existing.cached());
        assertEquals("n", fresh.cached());
        CharAtController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/CharAtController.groovy",
            GrailsArtefactType.CONTROLLER, CharAtController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/CharAtController.groovy")));

        assertTrue(CharAtController.calls.isEmpty(),
            () -> "decision executed application code: " + CharAtController.calls);
        assertFalse(outcome.success() && "o".equals(existing.cached()) && "n".equals(fresh.cached()),
            () -> "in-place success while StringBuilder(this) keeps the old charAt: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "CharSequence charAt change looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void nestedInitializerValueOfMustNotReportInPlaceSuccessWhenOnlyToStringChanges() {
        NestedStringController.value = "old";
        final NestedStringController existing = new NestedStringController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(NestedStringController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(NestedStringController.class), "toString", "old"));
        NestedStringController.value = "new";
        final NestedStringController fresh = new NestedStringController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        NestedStringController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/NestedStringController.groovy",
            GrailsArtefactType.CONTROLLER, NestedStringController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/NestedStringController.groovy")));

        assertTrue(NestedStringController.calls.isEmpty(),
            () -> "decision executed application code: " + NestedStringController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a nested Initializer stores String.valueOf: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "nested Initializer valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void beanNameAwareMustNotSkipWhenOnlyHelperChanges() {
        BeanNameController.value = "old";
        final BeanNameController existing = new BeanNameController();
        existing.setBeanName("seed");
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(BeanNameController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(BeanNameController.class), "helper", "old"));
        BeanNameController.value = "new";
        final BeanNameController fresh = new BeanNameController();
        fresh.setBeanName("seed");
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        BeanNameController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/BeanNameController.groovy",
            GrailsArtefactType.CONTROLLER, BeanNameController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/BeanNameController.groovy")));

        assertTrue(BeanNameController.calls.isEmpty(),
            () -> "decision executed application code: " + BeanNameController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while setBeanName keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "BeanNameAware.setBeanName looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void packagePrivateSuperInitIsNotPublicSubclassInit() {
        PackageInitController.value = "old";
        final PackageInitController existing = new PackageInitController();
        assertEquals("old", existing.cached());
        assertTrue(PackageInitController.calls.contains("toString"));
        assertFalse(PackageInitController.calls.contains("public-init"));
        GrailsRefreshSequencer.rememberPreviousClassBytes(PackageInitController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(PackageInitController.class), "toString", "old"));
        PackageInitController.value = "new";
        final PackageInitController fresh = new PackageInitController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        PackageInitController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/PackageInitController.groovy",
            GrailsArtefactType.CONTROLLER, PackageInitController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/PackageInitController.groovy")));

        assertTrue(PackageInitController.calls.isEmpty(),
            () -> "decision executed application code: " + PackageInitController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while package-private init keeps the old instance: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "package-private superclass init was treated as the public subclass init: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void crossPackagePackagePrivateSeedIsNotOverriddenBySubclass() throws Exception {
        final Map<String, byte[]> classes = crossPackagePackagePrivateControllers();
        final MapLoader loader = new MapLoader(classes);
        final Class<?> base = loader.load("ReviewBase");
        final Class<?> type = loader.load("ReviewController");
        final byte[] previousBase = classBytes(classes, "ReviewBase");
        final byte[] previousController = classBytes(classes, "ReviewController");
        final byte[] currentBase = ControllerRefreshEvidence.returningConstant(previousBase, "seed", "new");
        final byte[] currentController = ControllerRefreshEvidence.returningConstant(
            previousController, "evidence", "new");
        assertTrue(methodBody(previousBase, "seed").contains("ldc:old"), "superclass seed starts at old");
        assertTrue(methodBody(currentBase, "seed").contains("ldc:new"), "superclass seed body must change");
        assertEquals(methodBody(previousController, "seed"), methodBody(currentController, "seed"),
            "controller seed must stay the unrelated method");
        assertTrue(methodBody(currentController, "seed").contains("ldc:unrelated"));
        assertNotEquals(methodBody(previousController, "evidence"), methodBody(currentController, "evidence"),
            "evidence() body must change");
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", invokeNoArgs(existing, "index"));
        GrailsRefreshSequencer.snapshotPrevious(type);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(
            new ClassDefinition(base, currentBase),
            new ClassDefinition(type, currentController));
        try {
            publishDefined(base, currentBase);
            publishDefined(type, currentController);
            final Map<String, byte[]> redefined = new LinkedHashMap<>(classes);
            redefined.put(base.getName(), currentBase);
            redefined.put(type.getName(), currentController);
            loader.publish(redefined);
            final Object fresh = type.getDeclaredConstructor().newInstance();
            assertEquals("old", invokeNoArgs(existing, "index"));
            assertEquals("new", invokeNoArgs(fresh, "index"));
            assertEquals("unrelated", invokeNoArgs(fresh, "seed"));
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/ReviewController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/ReviewController.groovy")));

            assertFalse(outcome.success() && "old".equals(invokeNoArgs(existing, "index"))
                && "new".equals(invokeNoArgs(fresh, "index")),
                () -> "in-place success while package-private seed keeps the old instance: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "package-private superclass seed was hidden by the other package: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(
                new ClassDefinition(base, previousBase),
                new ClassDefinition(type, previousController));
            publishDefined(base, previousBase);
            publishDefined(type, previousController);
            loader.publish(classes);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void widenedPackagePrivateOverrideRequiresContextRebuild() throws Exception {
        final Map<String, byte[]> classes = widenedPackagePrivateControllers();
        final MapLoader loader = new MapLoader(classes);
        final Class<?> base = loader.load("ReviewBase");
        final Class<?> bridge = loader.load("ReviewBridge");
        final Class<?> type = loader.load("ReviewController");
        assertEquals(base, bridge.getSuperclass());
        assertEquals(bridge, type.getSuperclass());
        final byte[] previousController = classBytes(classes, "ReviewController");
        final byte[] currentController = ControllerRefreshEvidence.returningConstant(
            previousController, "evidence", "new");
        assertTrue(methodBody(classBytes(classes, "ReviewBase"), "evidence").contains("ldc:base"));
        assertTrue(methodBody(classBytes(classes, "ReviewBridge"), "evidence").contains("ldc:bridge"));
        assertTrue(methodBody(previousController, "evidence").contains("ldc:old"),
            "controller evidence starts at old");
        assertTrue(methodBody(currentController, "evidence").contains("ldc:new"),
            "only the controller evidence body changes");
        assertEquals(methodBody(previousController, "index"), methodBody(currentController, "index"));
        final Object existing = type.getDeclaredConstructor().newInstance();
        assertEquals("old", invokeNoArgs(existing, "index"));
        GrailsRefreshSequencer.snapshotPrevious(type);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, currentController));
        try {
            publishDefined(type, currentController);
            final Map<String, byte[]> redefined = new LinkedHashMap<>(classes);
            redefined.put(type.getName(), currentController);
            loader.publish(redefined);
            final Object fresh = type.getDeclaredConstructor().newInstance();
            assertEquals("old", invokeNoArgs(existing, "index"));
            assertEquals("new", invokeNoArgs(fresh, "index"));
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/ReviewController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/ReviewController.groovy")));

            assertFalse(outcome.success() && "old".equals(invokeNoArgs(existing, "index"))
                && "new".equals(invokeNoArgs(fresh, "index")),
                () -> "in-place success while the widened override keeps the old instance: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "public override of the widened package-private method was skipped: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, previousController));
            publishDefined(type, previousController);
            loader.publish(classes);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void unannotatedSetterMustNotSkipWhenOnlyHelperChanges() {
        PlainSetterController.value = "old";
        final PlainSetterController existing = new PlainSetterController();
        existing.setDependency("seed");
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(PlainSetterController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(PlainSetterController.class), "helper", "old"));
        PlainSetterController.value = "new";
        final PlainSetterController fresh = new PlainSetterController();
        fresh.setDependency("seed");
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        PlainSetterController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/PlainSetterController.groovy",
            GrailsArtefactType.CONTROLLER, PlainSetterController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/PlainSetterController.groovy")));

        assertTrue(PlainSetterController.calls.isEmpty(),
            () -> "decision executed application code: " + PlainSetterController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while an unannotated setter keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "unannotated setDependency looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void publicNoInvokeSetterFieldWriteMustNotSkip() throws Exception {
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(PublicFieldSetterController.class);
        final byte[] current = replaceMethodConstant(previous, "setDependency", "old", "new");
        assertNotEquals(methodBody(previous, "setDependency"), methodBody(current, "setDependency"),
            "setter constant did not change");
        final PublicFieldSetterController existing = new PublicFieldSetterController();
        existing.setDependency("ignored");
        assertEquals("old", cachedField(existing));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(PublicFieldSetterController.class, current));
        try {
            publishDefined(PublicFieldSetterController.class, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(PublicFieldSetterController.class, previous);
            final PublicFieldSetterController fresh = new PublicFieldSetterController();
            fresh.setDependency("ignored");
            assertEquals("old", cachedField(existing));
            assertEquals("new", cachedField(fresh));
            PublicFieldSetterController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final Path path = Path.of("grails-app/controllers/demo/PublicFieldSetterController.groovy");
            final PostRedefinitionOutcome outcome = handlerFor(runtime, path.toString(),
                GrailsArtefactType.CONTROLLER, PublicFieldSetterController.class).afterRedefinition(List.of(path));

            assertTrue(PublicFieldSetterController.calls.isEmpty(),
                () -> "decision executed application code: " + PublicFieldSetterController.calls);
            assertEquals("old", cachedField(existing));
            assertEquals("new", cachedField(fresh));
            assertFalse(outcome.success() && "old".equals(cachedField(existing)) && "new".equals(cachedField(fresh)),
                () -> "in-place success while a public field write keeps the old singleton: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "public setDependency field write skipped notification and requested no rebuild: "
                    + outcome.detail() + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:PublicFieldSetterController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(PublicFieldSetterController.class, previous));
            publishDefined(PublicFieldSetterController.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void arrayStoreSetterMustNotSkip() throws Exception {
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(ArrayStoreSetterController.class);
        final byte[] current = replaceMethodConstant(previous, "setDependency", "old", "new");
        assertNotEquals(methodBody(previous, "setDependency"), methodBody(current, "setDependency"),
            "array-store setter constant did not change");
        final ArrayStoreSetterController existing = new ArrayStoreSetterController();
        existing.setDependency("ignored");
        assertEquals("old", cachedArrayElement(existing));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(ArrayStoreSetterController.class, current));
        try {
            publishDefined(ArrayStoreSetterController.class, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(ArrayStoreSetterController.class, previous);
            final ArrayStoreSetterController fresh = new ArrayStoreSetterController();
            fresh.setDependency("ignored");
            assertEquals("old", cachedArrayElement(existing));
            assertEquals("new", cachedArrayElement(fresh));
            ArrayStoreSetterController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final Path path = Path.of("grails-app/controllers/demo/ArrayStoreSetterController.groovy");
            final PostRedefinitionOutcome outcome = handlerFor(runtime, path.toString(),
                GrailsArtefactType.CONTROLLER, ArrayStoreSetterController.class).afterRedefinition(List.of(path));

            assertTrue(ArrayStoreSetterController.calls.isEmpty(),
                () -> "decision executed application code: " + ArrayStoreSetterController.calls);
            assertEquals("old", cachedArrayElement(existing));
            assertEquals("new", cachedArrayElement(fresh));
            assertFalse(outcome.success() && "old".equals(cachedArrayElement(existing))
                && "new".equals(cachedArrayElement(fresh)),
                () -> "in-place success while an array store keeps the old singleton: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "public setDependency array store skipped notification and requested no rebuild: "
                    + outcome.detail() + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:ArrayStoreSetterController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(ArrayStoreSetterController.class, previous));
            publishDefined(ArrayStoreSetterController.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void lostFlowBeforeValueOfMustNotSkipWhenOnlyHelperChanges() {
        LostFlowHelperController.value = "old";
        final LostFlowHelperController existing = new LostFlowHelperController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(LostFlowHelperController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(LostFlowHelperController.class), "helper", "old"));
        LostFlowHelperController.value = "new";
        final LostFlowHelperController fresh = new LostFlowHelperController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        LostFlowHelperController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/LostFlowHelperController.groovy",
            GrailsArtefactType.CONTROLLER, LostFlowHelperController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/LostFlowHelperController.groovy")));

        assertTrue(LostFlowHelperController.calls.isEmpty(),
            () -> "decision executed application code: " + LostFlowHelperController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while lost flow hid String.valueOf(this): " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "lost flow before String.valueOf looked like no callback: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void excludedFrameworkCallMustNotSkipWhenOnlyGetterChanges() {
        BeanWrapperMessageController.value = "old";
        final BeanWrapperMessageController existing = new BeanWrapperMessageController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(BeanWrapperMessageController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(BeanWrapperMessageController.class), "getMessage", "old"));
        BeanWrapperMessageController.value = "new";
        final BeanWrapperMessageController fresh = new BeanWrapperMessageController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        BeanWrapperMessageController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/BeanWrapperMessageController.groovy",
            GrailsArtefactType.CONTROLLER, BeanWrapperMessageController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/BeanWrapperMessageController.groovy")));

        assertTrue(BeanWrapperMessageController.calls.isEmpty(),
            () -> "decision executed application code: " + BeanWrapperMessageController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a framework call keeps the old getter: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "excluded framework call looked side-effect-free: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void unloadedUnprovableConstructorBodyEditDoesNotRebuild(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = directory.resolve("grails-app").resolve("controllers").toAbsolutePath().normalize();
        final Path source = sourceRoot.resolve("demo").resolve("UnloadedController.java");
        final Path output = directory.resolve("classes").toAbsolutePath().normalize();
        Files.createDirectories(source.getParent());
        Files.createDirectories(output);
        final String original = """
            package demo;
            import java.lang.invoke.MethodHandles;
            import java.lang.invoke.MethodType;
            public class UnloadedController {
                public UnloadedController() {
                    try {
                        MethodHandles.lookup()
                            .findStatic(UnloadedController.class, "helper", MethodType.methodType(String.class))
                            .invoke();
                    } catch (Throwable failure) {
                        throw new IllegalStateException(failure);
                    }
                }
                public static String helper() { return "helper"; }
                public String evidence() { return "evidence-old"; }
            }
            """;
        Files.writeString(source, original);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final var compiled = compiler.compile(List.of(source), output);
            assertTrue(compiled.success(), () -> compiled.diagnostics().toString());
        }
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, GrailsPostRedefinitionHandlerTest.class.getClassLoader());
             ReloadEngine engine = new ReloadEngine(
                new EngineConfig(List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new ReloadListener() { },
                changed -> RebuildOutcome.failure(Duration.ZERO, "unloaded source must not rebuild the context"),
                changed -> EvictionOutcome.success(0, Duration.ZERO, "no resources"),
                new GrailsPostRedefinitionHandler(
                    new GrailsRefreshSequencer(),
                    new SuccessfulRuntime(),
                    sources -> sources.stream().map(path -> new GrailsRefreshSequencer.ChangedArtefact(
                        path,
                        GrailsArtefactType.CONTROLLER,
                        GrailsReloadAttacher.applicationClassIfLoaded(path, List.of(sourceRoot), loader),
                        false,
                        false)).toList()))) {
            assertTrue(new RedefinitionService().findLoadedClass("demo.UnloadedController", loader).isEmpty(),
                "fixture class was already loaded");
            Files.writeString(source, original.replace("evidence-old", "evidence-new"));

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertTrue(new RedefinitionService().findLoadedClass("demo.UnloadedController", loader).isEmpty(),
                () -> "beforeRedefinition defined an unloaded class: " + outcome.detail());
            assertEquals(ReloadTier.IN_PLACE, outcome.tier(), outcome::detail);
            assertTrue(outcome.applied(), outcome::detail);
            assertTrue(outcome.detail().contains("no affected classes are currently loaded"), outcome::detail);
        }
    }

    @Test
    void unloadedNestedInitializerMustNotStayLiveWhenReloadIsRejected(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = directory.resolve("grails-app").resolve("controllers").toAbsolutePath().normalize();
        final Path source = sourceRoot.resolve("demo").resolve("NestedInitController.java");
        final Path output = directory.resolve("classes").toAbsolutePath().normalize();
        Files.createDirectories(source.getParent());
        Files.createDirectories(output);
        final String original = """
            package demo;
            public class NestedInitController {
                public static String helper() { return "helper-old"; }
                public final String cached;
                public NestedInitController() {
                    helper();
                    cached = new Initializer().value();
                }
                public static final class Initializer {
                    public String value() { return "value-old"; }
                }
                public String evidence() { return "evidence"; }
            }
            """;
        Files.writeString(source, original);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final var compiled = compiler.compile(List.of(source), output);
            assertTrue(compiled.success(), () -> compiled.diagnostics().toString());
        }
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, GrailsPostRedefinitionHandlerTest.class.getClassLoader());
             ReloadEngine engine = new ReloadEngine(
                new EngineConfig(List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new ReloadListener() { },
                changed -> RebuildOutcome.failure(Duration.ZERO, "rejected nested initializer must not stay live"),
                changed -> EvictionOutcome.success(0, Duration.ZERO, "no resources"),
                new GrailsPostRedefinitionHandler(
                    new GrailsRefreshSequencer(),
                    new SuccessfulRuntime(),
                    sources -> sources.stream().map(path -> new GrailsRefreshSequencer.ChangedArtefact(
                        path,
                        GrailsArtefactType.CONTROLLER,
                        GrailsReloadAttacher.applicationClassIfLoaded(path, List.of(sourceRoot), loader),
                        false,
                        false)).toList()))) {
            final Class<?> outer = Class.forName("demo.NestedInitController", false, loader);
            assertTrue(new RedefinitionService().findLoadedClass("demo.NestedInitController$Initializer", loader).isEmpty(),
                "nested initializer was already loaded");
            Files.writeString(source, original.replace("helper-old", "helper-new").replace("value-old", "value-new"));

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied(), outcome::detail);
            assertTrue(new RedefinitionService().findLoadedClass("demo.NestedInitController$Initializer", loader).isEmpty(),
                () -> "beforeRedefinition defined the unloaded initializer: " + outcome.detail());
            final Object constructed = outer.getDeclaredConstructor().newInstance();
            assertEquals("value-old", cachedField(constructed),
                () -> "rejected initializer stayed live while applied is false: " + outcome.detail());
        }
    }

    @Test
    void stringConcatEvidenceRedefinitionMustNotSkip() throws Exception {
        final Class<?> type = StringConcatEvidenceController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = constructorConcatenatesThis(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final StringConcatEvidenceController existing = new StringConcatEvidenceController();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "evidence", "new");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final StringConcatEvidenceController fresh = new StringConcatEvidenceController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/StringConcatEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/StringConcatEvidenceController.groovy")));

            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while string concat keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "StringConcatFactory.makeConcatWithConstants(this) looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:StringConcatEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void joinedThisAndNullConcatMustNotSkip() throws Exception {
        final Class<?> type = StringConcatEvidenceController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = constructorJoinsThisOrNull(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final StringConcatEvidenceController existing = new StringConcatEvidenceController();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "evidence", "new");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final StringConcatEvidenceController fresh = new StringConcatEvidenceController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/StringConcatEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/StringConcatEvidenceController.groovy")));

            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while a joined concat keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "joined this/null concat looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:StringConcatEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void backwardAliasConcatMustNotSkip() throws Exception {
        LoopAliasController.value = "old";
        final Class<?> type = LoopAliasController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = constructorLoopsAlias(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final LoopAliasController existing = new LoopAliasController();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "helper", "new");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final LoopAliasController fresh = new LoopAliasController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            LoopAliasController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/LoopAliasController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/LoopAliasController.groovy")));

            assertTrue(LoopAliasController.calls.isEmpty(),
                () -> "decision executed application code: " + LoopAliasController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while the second loop pass keeps the old helper: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "unrevisited loop alias looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:LoopAliasController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            LoopAliasController.value = "old";
        }
    }

    @Test
    void switchJoinDropsThisPredecessorMustNotSkip() throws Exception {
        SwitchJoinController.value = "old";
        final Class<?> type = SwitchJoinController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = constructorSwitchJoinsThisOrNull(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final SwitchJoinController existing = new SwitchJoinController();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "helper", "new");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final SwitchJoinController fresh = new SwitchJoinController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            SwitchJoinController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/SwitchJoinController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/SwitchJoinController.groovy")));

            assertTrue(SwitchJoinController.calls.isEmpty(),
                () -> "decision executed application code: " + SwitchJoinController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while a switch join keeps the old helper: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "overwritten switch predecessor looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:SwitchJoinController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SwitchJoinController.value = "old";
        }
    }

    @Test
    void parseCatchConstructorRequestsContextRebuild() throws Exception {
        final Class<?> type = ParseCatchController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] shaped = constructorParsesAndCatches(original);
        final byte[] current = ControllerRefreshEvidence.returningConstant(shaped, "evidence", "new");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, shaped);
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/ParseCatchController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/ParseCatchController.groovy")));

            assertFalse(outcome.success(), outcome::detail);
            assertTrue(outcome.contextRebuildRequired(), outcome::detail);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void catchAliasBeforeNullStoreMustNotSkip() throws Exception {
        final Class<?> type = CatchAliasController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = constructorCatchReadsAlias(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final CatchAliasController existing = new CatchAliasController();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "evidence", "new");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final CatchAliasController fresh = new CatchAliasController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            CatchAliasController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/CatchAliasController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/CatchAliasController.groovy")));

            assertTrue(CatchAliasController.calls.isEmpty(),
                () -> "decision executed application code: " + CatchAliasController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while the catch reads the pre-throw alias: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "catch alias looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:CatchAliasController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CatchAliasController.calls.clear();
        }
    }

    @Test
    void thrownThisInCatchMustNotSkipEvidenceEdit() throws Exception {
        final Class<?> type = ThrownThisController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ThrownThisController existing = new ThrownThisController();
        assertEquals("old", existing.cached());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final ThrownThisController fresh = new ThrownThisController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            ThrownThisController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/ThrownThisController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/ThrownThisController.groovy")));

            assertTrue(ThrownThisController.calls.isEmpty(),
                () -> "decision executed application code: " + ThrownThisController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while the thrown controller keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "throw this looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:ThrownThisController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ThrownThisController.calls.clear();
        }
    }

    @Test
    void fillInStackTraceOverrideMustNotSkipEvidenceEdit() throws Exception {
        final Class<?> type = StackTraceEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        assertEquals("183:java/lang/RuntimeException.<init>()V;177;", methodBody(original, "<init>"),
            "implicit constructor must only delegate to RuntimeException.<init>");
        final StackTraceEvidenceController existing = new StackTraceEvidenceController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final StackTraceEvidenceController fresh = new StackTraceEvidenceController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            StackTraceEvidenceController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/StackTraceEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/StackTraceEvidenceController.groovy")));

            assertTrue(StackTraceEvidenceController.calls.isEmpty(),
                () -> "decision executed application code: " + StackTraceEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertFalse(outcome.success() && "old".equals(existing.index()) && "new".equals(fresh.index()),
                () -> "in-place success while fillInStackTrace keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "RuntimeException.<init> callback looked safe: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:StackTraceEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StackTraceEvidenceController.calls.clear();
        }
    }

    @Test
    void interfaceReceiverEvidenceMustNotStayInPlace() throws Exception {
        final Class<?> type = InterfaceMessageController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final String constructor = methodBody(original, "<init>");
        assertTrue(constructor.contains("183:java/lang/Object.<init>()V"),
            () -> "Object.<init> was not the superclass call: " + constructor);
        assertTrue(constructor.contains(
            "185:org/springframework/context/MessageSourceResolvable.getDefaultMessage()Ljava/lang/String;"),
            () -> "constructor did not call the interface method: " + constructor);
        final InterfaceMessageController existing = new InterfaceMessageController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(constructor, methodBody(current, "<init>"), "constructor must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final InterfaceMessageController fresh = new InterfaceMessageController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            InterfaceMessageController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/InterfaceMessageController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/InterfaceMessageController.groovy")));

            assertTrue(InterfaceMessageController.calls.isEmpty(),
                () -> "decision executed application code: " + InterfaceMessageController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertFalse(outcome.success() && "old".equals(existing.index()) && "new".equals(fresh.index()),
                () -> "in-place success while the interface receiver keeps old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "interface implementation stayed in place: " + outcome.detail()
                    + " initializerChanged=" + ControllerRefreshEvidence.initializerChanged(type, original)
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:InterfaceMessageController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InterfaceMessageController.calls.clear();
        }
    }

    @Test
    void injectedSelfValueOfMustNotSkipWhenOnlyMessageChanges() {
        InjectedSelfController.value = "old";
        final InjectedSelfController existing = new InjectedSelfController();
        existing.setSelf(existing);
        existing.afterPropertiesSet();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(InjectedSelfController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(InjectedSelfController.class), "message", "old"));
        InjectedSelfController.value = "new";
        final InjectedSelfController fresh = new InjectedSelfController();
        fresh.setSelf(fresh);
        fresh.afterPropertiesSet();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        InjectedSelfController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/InjectedSelfController.groovy",
            GrailsArtefactType.CONTROLLER, InjectedSelfController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/InjectedSelfController.groovy")));

        assertTrue(InjectedSelfController.calls.isEmpty(),
            () -> "decision executed application code: " + InjectedSelfController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while String.valueOf(self) keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "injected field passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:InjectedSelfController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void staticObjectValueOfMustNotSkipWhenOnlyEvidenceChanges() throws Exception {
        final Class<?> type = StaticObjectEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final String initializer = methodBody(original, "afterPropertiesSet");
        assertTrue(initializer.contains("178:"),
            () -> "afterPropertiesSet must load the static field: " + initializer);
        StaticObjectEvidenceController.self = null;
        final StaticObjectEvidenceController existing = new StaticObjectEvidenceController();
        StaticObjectEvidenceController.self = existing;
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(initializer, methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final StaticObjectEvidenceController fresh = new StaticObjectEvidenceController();
            StaticObjectEvidenceController.self = fresh;
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            StaticObjectEvidenceController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/StaticObjectEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/StaticObjectEvidenceController.groovy")));

            assertTrue(StaticObjectEvidenceController.calls.isEmpty(),
                () -> "decision executed application code: " + StaticObjectEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertFalse(outcome.success() && "old".equals(existing.index()) && "new".equals(fresh.index()),
                () -> "in-place success while GETSTATIC self keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "static Object passed to String.valueOf looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:StaticObjectEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StaticObjectEvidenceController.calls.clear();
            StaticObjectEvidenceController.self = null;
        }
    }

    @Test
    void peerArrayValueOfMustNotSkipWhenOnlyEvidenceChanges() throws Exception {
        final Class<?> type = PeerArrayEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final String setter = methodBody(original, "setPeers");
        assertTrue(setter.startsWith("50;") || setter.contains(";50;"),
            () -> "setPeers must load an array element: " + setter);
        final PeerArrayEvidenceController existing = new PeerArrayEvidenceController();
        existing.setPeers(new Object[] {existing});
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(setter, methodBody(current, "setPeers"), "setPeers must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final PeerArrayEvidenceController fresh = new PeerArrayEvidenceController();
            fresh.setPeers(new Object[] {fresh});
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            PeerArrayEvidenceController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/PeerArrayEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/PeerArrayEvidenceController.groovy")));

            assertTrue(PeerArrayEvidenceController.calls.isEmpty(),
                () -> "decision executed application code: " + PeerArrayEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertFalse(outcome.success() && "old".equals(existing.index()) && "new".equals(fresh.index()),
                () -> "in-place success while peers[0] keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "array element passed to String.valueOf looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:PeerArrayEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            PeerArrayEvidenceController.calls.clear();
        }
    }

    @Test
    void removedConstructorStoreWithoutPreviousBytesMustNotSkip() throws Exception {
        final Class<?> type = RemovedStoreController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final RemovedStoreController existing = new RemovedStoreController();
        assertEquals("old", existing.cached());
        final byte[] current = constructorDropsFieldStores(original);
        assertFalse(methodBody(current, "<init>").contains("PUTFIELD")
                || methodBody(current, "<init>").contains("cached"),
            () -> "rewritten constructor still stores cached: " + methodBody(current, "<init>"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            final RemovedStoreController fresh = new RemovedStoreController();
            assertEquals("old", existing.cached());
            assertNull(fresh.cached());
            RemovedStoreController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/RemovedStoreController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/RemovedStoreController.groovy")));

            assertTrue(RemovedStoreController.calls.isEmpty(),
                () -> "decision executed application code: " + RemovedStoreController.calls);
            assertEquals("old", existing.cached());
            assertNull(fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && fresh.cached() == null,
                () -> "in-place success while a removed constructor store keeps the old field: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired()
                    || runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
                () -> "missing previous bytes looked safe for a removed constructor store: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:RemovedStoreController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            RemovedStoreController.calls.clear();
        }
    }

    @Test
    void lifecycleConcatEvidenceRedefinitionMustNotSkip() throws Exception {
        final Class<?> type = LifecycleConcatEvidenceController.class;
        final String internal = type.getName().replace('.', '/');
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = afterPropertiesSetConcatenatesThis(original, internal);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            publishDefined(type, previous);
            final LifecycleConcatEvidenceController existing = new LifecycleConcatEvidenceController();
            existing.afterPropertiesSet();
            assertEquals("old", existing.cached());
            final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "evidence", "new");
            assertEquals(methodBody(previous, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
                "afterPropertiesSet must stay unchanged");
            assertNotEquals(methodBody(previous, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final LifecycleConcatEvidenceController fresh = new LifecycleConcatEvidenceController();
            fresh.afterPropertiesSet();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            LifecycleConcatEvidenceController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/LifecycleConcatEvidenceController.groovy",
                GrailsArtefactType.CONTROLLER, type).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/LifecycleConcatEvidenceController.groovy")));

            assertTrue(LifecycleConcatEvidenceController.calls.isEmpty(),
                () -> "decision executed application code: " + LifecycleConcatEvidenceController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while afterPropertiesSet keeps the old evidence: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "afterPropertiesSet StringConcatFactory.makeConcatWithConstants(this) looked unchanged: "
                    + outcome.detail() + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:LifecycleConcatEvidenceController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void unloadedSignatureParameterStaysUnloadedWhenReloadIsRejected(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = directory.resolve("grails-app").resolve("controllers").toAbsolutePath().normalize();
        final Path source = sourceRoot.resolve("demo").resolve("SignatureController.java");
        final Path output = directory.resolve("classes").toAbsolutePath().normalize();
        Files.createDirectories(source.getParent());
        Files.createDirectories(output);
        final String original = """
            package demo;
            public class SignatureController {
                public String evidence(Companion ignored) { return "evidence-old"; }
                public String show(Param param) { return "show-old"; }
            }
            class Companion {
                public String body() { return "companion-old"; }
            }
            class Param {
                public String body() { return "param-old"; }
            }
            """;
        Files.writeString(source, original);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final var compiled = compiler.compile(List.of(source), output);
            assertTrue(compiled.success(), () -> compiled.diagnostics().toString());
        }
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, GrailsPostRedefinitionHandlerTest.class.getClassLoader());
             ReloadEngine engine = new ReloadEngine(
                new EngineConfig(List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), loader),
                new ReloadListener() { },
                changed -> RebuildOutcome.failure(Duration.ZERO, "rejected signature must not define parameter types"),
                changed -> EvictionOutcome.success(0, Duration.ZERO, "no resources"),
                new GrailsPostRedefinitionHandler(
                    new GrailsRefreshSequencer(),
                    new SuccessfulRuntime() {
                        @Override
                        public GrailsOperationResult removeMetaClass(final Class<?> type) {
                            return GrailsOperationResult.failed("later signature failure");
                        }
                    },
                    sources -> sources.stream().map(path -> new GrailsRefreshSequencer.ChangedArtefact(
                        path,
                        GrailsArtefactType.CONTROLLER,
                        GrailsReloadAttacher.applicationClassIfLoaded(path, List.of(sourceRoot), loader),
                        false,
                        false)).toList()))) {
            final Class<?> controller = Class.forName("demo.SignatureController", false, loader);
            assertNotNull(controller);
            assertTrue(new RedefinitionService().findLoadedClass("demo.Companion", loader).isEmpty(),
                "companion parameter was already loaded");
            assertTrue(new RedefinitionService().findLoadedClass("demo.Param", loader).isEmpty(),
                "action parameter was already loaded");
            Files.writeString(source, original
                .replace("evidence-old", "evidence-new")
                .replace("show-old", "show-new")
                .replace("companion-old", "companion-new")
                .replace("param-old", "param-new"));

            final ReloadOutcome outcome = engine.reloadNow(List.of(source));

            assertFalse(outcome.applied(), outcome::detail);
            assertOldOrUnloaded(loader, "demo.Companion", "companion-old", outcome);
            assertOldOrUnloaded(loader, "demo.Param", "param-old", outcome);
        }
    }

    @Test
    void superclassHelperOnlyChangeMustNotReportInPlaceSuccess() throws Exception {
        final StaleController existing = new StaleController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.snapshotPrevious(StaleController.class);
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(Base.class);
        final byte[] current = ControllerRefreshEvidence.returningConstant(previous, "message", "new");
        assertEquals(methodBody(previous, "<init>"), methodBody(current, "<init>"), "superclass constructor must stay unchanged");
        assertNotEquals(methodBody(previous, "message"), methodBody(current, "message"), "superclass helper did not change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(Base.class, current));
        try {
            publishDefined(Base.class, current);
            final StaleController fresh = new StaleController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/StaleController.groovy",
                GrailsArtefactType.CONTROLLER, StaleController.class).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/StaleController.groovy")));

            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while the superclass helper keeps the old instance: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "application superclass helper looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:StaleController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(Base.class, previous));
            publishDefined(Base.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void superclassInitializerChangeMustNotReportInPlaceSuccess() throws Exception {
        final SharedInitController existing = new SharedInitController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.snapshotPrevious(SharedInitController.class);
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(SharedInitSuper.class);
        final byte[] current = replaceConstructorString(previous, "old", "new");
        assertNotEquals(methodBody(previous, "<init>"), methodBody(current, "<init>"), "superclass init did not change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(SharedInitSuper.class, current));
        try {
            publishDefined(SharedInitSuper.class, current);
            final SharedInitController fresh = new SharedInitController();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            final RecordingRuntime runtime = new RecordingRuntime();
            final PostRedefinitionOutcome outcome = handlerFor(runtime,
                "grails-app/controllers/demo/SharedInitController.groovy",
                GrailsArtefactType.CONTROLLER, SharedInitController.class).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/SharedInitController.groovy")));

            assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
                () -> "in-place success while the superclass constructor keeps the old instance: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "application superclass initializer looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:SharedInitController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(SharedInitSuper.class, previous));
            publishDefined(SharedInitSuper.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void beanNameConcatRecipeMustNotLookUnchanged() throws Exception {
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(ConcatBeanNameController.class);
        final byte[] current = replaceBootstrapPrefix(previous, "setBeanName", "old-", "new-");
        assertNotEquals(methodBody(previous, "setBeanName"), methodBody(current, "setBeanName"),
            "concat recipe did not change");
        final ConcatBeanNameController existing = new ConcatBeanNameController();
        existing.setBeanName("seed");
        assertEquals("old-seed", cachedField(existing));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(ConcatBeanNameController.class, current));
        try {
            publishDefined(ConcatBeanNameController.class, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(ConcatBeanNameController.class, previous);
            final ConcatBeanNameController fresh = new ConcatBeanNameController();
            fresh.setBeanName("seed");
            assertEquals("old-seed", cachedField(existing));
            assertEquals("new-seed", cachedField(fresh));
            ConcatBeanNameController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final Path path = Path.of("grails-app/controllers/demo/ConcatBeanNameController.groovy");
            final PostRedefinitionOutcome outcome = handlerFor(runtime, path.toString(),
                GrailsArtefactType.CONTROLLER, ConcatBeanNameController.class).afterRedefinition(List.of(path));

            assertTrue(ConcatBeanNameController.calls.isEmpty(),
                () -> "decision executed application code: " + ConcatBeanNameController.calls);
            assertEquals("old-seed", cachedField(existing));
            assertEquals("new-seed", cachedField(fresh));
            assertFalse(outcome.success()
                && "old-seed".equals(cachedField(existing)) && "new-seed".equals(cachedField(fresh)),
                () -> "in-place success while setBeanName concat keeps the old singleton: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "setBeanName concat recipe looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:ConcatBeanNameController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(ConcatBeanNameController.class, previous));
            publishDefined(ConcatBeanNameController.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void beanNameNullCheckInversionMustNotLookUnchanged() throws Exception {
        final byte[] previous = ControllerRefreshEvidence.resourceBytes(NullCheckBeanNameController.class);
        final byte[] current = invertNullJump(previous, "setBeanName");
        assertFalse(Arrays.equals(previous, current), "null check was not inverted");
        final NullCheckBeanNameController existing = new NullCheckBeanNameController();
        existing.setBeanName(null);
        assertEquals("absent", cachedField(existing));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(NullCheckBeanNameController.class, current));
        try {
            publishDefined(NullCheckBeanNameController.class, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(NullCheckBeanNameController.class, previous);
            final NullCheckBeanNameController fresh = new NullCheckBeanNameController();
            fresh.setBeanName(null);
            assertEquals("absent", cachedField(existing));
            assertEquals("present", cachedField(fresh));
            NullCheckBeanNameController.calls.clear();
            final RecordingRuntime runtime = new RecordingRuntime();
            final Path path = Path.of("grails-app/controllers/demo/NullCheckBeanNameController.groovy");
            final PostRedefinitionOutcome outcome = handlerFor(runtime, path.toString(),
                GrailsArtefactType.CONTROLLER, NullCheckBeanNameController.class).afterRedefinition(List.of(path));

            assertTrue(NullCheckBeanNameController.calls.isEmpty(),
                () -> "decision executed application code: " + NullCheckBeanNameController.calls);
            assertEquals("absent", cachedField(existing));
            assertEquals("present", cachedField(fresh));
            assertFalse(outcome.success()
                && "absent".equals(cachedField(existing)) && "present".equals(cachedField(fresh)),
                () -> "in-place success while inverted setBeanName keeps the old singleton: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertTrue(outcome.contextRebuildRequired(),
                () -> "setBeanName null-check inversion looked unchanged: " + outcome.detail()
                    + " invocations=" + runtime.invocations);
            assertNotEquals(List.of("remove:NullCheckBeanNameController"), runtime.invocations,
                () -> "only removeMetaClass ran: " + outcome.detail());
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(NullCheckBeanNameController.class, previous));
            publishDefined(NullCheckBeanNameController.class, previous);
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void nanoTimeBeforeValueOfMustNotSkipWhenOnlyToStringChanges() {
        NanoTimeValueController.value = "old";
        final NanoTimeValueController existing = new NanoTimeValueController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(NanoTimeValueController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(NanoTimeValueController.class), "toString", "old"));
        NanoTimeValueController.value = "new";
        final NanoTimeValueController fresh = new NanoTimeValueController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        NanoTimeValueController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/NanoTimeValueController.groovy",
            GrailsArtefactType.CONTROLLER, NanoTimeValueController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/NanoTimeValueController.groovy")));

        assertTrue(NanoTimeValueController.calls.isEmpty(),
            () -> "decision executed application code: " + NanoTimeValueController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while nanoTime hid String.valueOf(this): " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "nanoTime before String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void aliasedSelfValueOfMustNotSkipWhenOnlyToStringChanges() {
        AliasValueController.value = "old";
        final AliasValueController existing = new AliasValueController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(AliasValueController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(AliasValueController.class), "toString", "old"));
        AliasValueController.value = "new";
        final AliasValueController fresh = new AliasValueController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        AliasValueController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/AliasValueController.groovy",
            GrailsArtefactType.CONTROLLER, AliasValueController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/AliasValueController.groovy")));

        assertTrue(AliasValueController.calls.isEmpty(),
            () -> "decision executed application code: " + AliasValueController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while String.valueOf(self) keeps the old instance: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "aliased this passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
    }

    @Test
    void propertyAccessorGetMessageMustNotSkipWhenOnlyGetterChanges() {
        PropertyAccessController.value = "old";
        final PropertyAccessController existing = new PropertyAccessController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(PropertyAccessController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(PropertyAccessController.class), "getMessage", "old"));
        PropertyAccessController.value = "new";
        final PropertyAccessController fresh = new PropertyAccessController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        PropertyAccessController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/PropertyAccessController.groovy",
            GrailsArtefactType.CONTROLLER, PropertyAccessController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/PropertyAccessController.groovy")));

        assertTrue(PropertyAccessController.calls.isEmpty(),
            () -> "decision executed application code: " + PropertyAccessController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while PropertyAccessorFactory keeps the old getter: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "forBeanPropertyAccess(this) looked side-effect-free: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:PropertyAccessController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void storedSelfValueOfMustNotSkipWhenOnlyMessageChanges() {
        FieldSelfController.value = "old";
        final FieldSelfController existing = new FieldSelfController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(FieldSelfController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(FieldSelfController.class), "message", "old"));
        FieldSelfController.value = "new";
        final FieldSelfController fresh = new FieldSelfController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        FieldSelfController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/FieldSelfController.groovy",
            GrailsArtefactType.CONTROLLER, FieldSelfController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/FieldSelfController.groovy")));

        assertTrue(FieldSelfController.calls.isEmpty(),
            () -> "decision executed application code: " + FieldSelfController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a field alias keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "field-stored this passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:FieldSelfController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());

        GrailsRefreshSequencer.clearPreviousClassBytes();
        ArraySelfController.value = "old";
        final ArraySelfController arrayExisting = new ArraySelfController();
        assertEquals("old", arrayExisting.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(ArraySelfController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ArraySelfController.class), "message", "old"));
        ArraySelfController.value = "new";
        final ArraySelfController arrayFresh = new ArraySelfController();
        assertEquals("old", arrayExisting.cached());
        assertEquals("new", arrayFresh.cached());
        ArraySelfController.calls.clear();
        final RecordingRuntime arrayRuntime = new RecordingRuntime();
        final PostRedefinitionOutcome arrayOutcome = handlerFor(arrayRuntime,
            "grails-app/controllers/demo/ArraySelfController.groovy",
            GrailsArtefactType.CONTROLLER, ArraySelfController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/ArraySelfController.groovy")));

        assertTrue(ArraySelfController.calls.isEmpty(),
            () -> "decision executed application code: " + ArraySelfController.calls);
        assertFalse(arrayOutcome.success() && "old".equals(arrayExisting.cached()) && "new".equals(arrayFresh.cached()),
            () -> "in-place success while an array alias keeps the old message: " + arrayOutcome.detail()
                + " invocations=" + arrayRuntime.invocations);
        assertTrue(arrayOutcome.contextRebuildRequired(),
            () -> "array-stored this passed to String.valueOf looked unchanged: " + arrayOutcome.detail()
                + " invocations=" + arrayRuntime.invocations);
        assertNotEquals(List.of("remove:ArraySelfController"), arrayRuntime.invocations,
            () -> "only removeMetaClass ran: " + arrayOutcome.detail());
    }

    @Test
    void initializeLostFlowMustNotSkipWhenOnlyMessageChanges() {
        LostInitializeController.value = "old";
        final LostInitializeController existing = new LostInitializeController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(LostInitializeController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(LostInitializeController.class), "message", "old"));
        LostInitializeController.value = "new";
        final LostInitializeController fresh = new LostInitializeController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        LostInitializeController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/LostInitializeController.groovy",
            GrailsArtefactType.CONTROLLER, LostInitializeController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/LostInitializeController.groovy")));

        assertTrue(LostInitializeController.calls.isEmpty(),
            () -> "decision executed application code: " + LostInitializeController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while initialize() hid String.valueOf(this): " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "lost flow in initialize() looked like no callback: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:LostInitializeController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void joinedLocalSelfMustNotSkipWhenOnlyMessageChanges() {
        JoinedSelfController.value = "old";
        final JoinedSelfController existing = new JoinedSelfController();
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(JoinedSelfController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(JoinedSelfController.class), "message", "old"));
        JoinedSelfController.value = "new";
        final JoinedSelfController fresh = new JoinedSelfController();
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        JoinedSelfController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/JoinedSelfController.groovy",
            GrailsArtefactType.CONTROLLER, JoinedSelfController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/JoinedSelfController.groovy")));

        assertTrue(JoinedSelfController.calls.isEmpty(),
            () -> "decision executed application code: " + JoinedSelfController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while a joined local keeps the old message: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "joined this passed to String.valueOf looked unchanged: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:JoinedSelfController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void setterReachedPublicHelperMustNotSkip() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(SetterRootController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(SetterRootController.class), "evidence", "controller-v0"));
        SetterRootController.calls.clear();
        final RecordingRuntime evidenceRuntime = new RecordingRuntime();
        final PostRedefinitionOutcome evidenceOutcome = handlerFor(evidenceRuntime,
            "grails-app/controllers/demo/SetterRootController.groovy",
            GrailsArtefactType.CONTROLLER, SetterRootController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/SetterRootController.groovy")));
        assertFalse(evidenceOutcome.success(), evidenceOutcome::detail);
        assertTrue(evidenceOutcome.contextRebuildRequired(), evidenceOutcome::detail);
        assertTrue(evidenceRuntime.invocations.isEmpty(), evidenceOutcome::detail);
        assertTrue(SetterRootController.calls.isEmpty(),
            () -> "decision executed application code: " + SetterRootController.calls);

        GrailsRefreshSequencer.clearPreviousClassBytes();
        SetterRootController.value = "old";
        final SetterRootController existing = new SetterRootController();
        existing.setDependency("seed");
        assertEquals("old", existing.cached());
        GrailsRefreshSequencer.rememberPreviousClassBytes(SetterRootController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(SetterRootController.class), "helper", "old"));
        SetterRootController.value = "new";
        final SetterRootController fresh = new SetterRootController();
        fresh.setDependency("seed");
        assertEquals("old", existing.cached());
        assertEquals("new", fresh.cached());
        SetterRootController.calls.clear();
        final RecordingRuntime runtime = new RecordingRuntime();
        final PostRedefinitionOutcome outcome = handlerFor(runtime,
            "grails-app/controllers/demo/SetterRootController.groovy",
            GrailsArtefactType.CONTROLLER, SetterRootController.class).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/SetterRootController.groovy")));

        assertTrue(SetterRootController.calls.isEmpty(),
            () -> "decision executed application code: " + SetterRootController.calls);
        assertFalse(outcome.success() && "old".equals(existing.cached()) && "new".equals(fresh.cached()),
            () -> "in-place success while an unannotated setter keeps the old helper: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertTrue(outcome.contextRebuildRequired(),
            () -> "public helper reached from setDependency looked like a pure action: " + outcome.detail()
                + " invocations=" + runtime.invocations);
        assertNotEquals(List.of("remove:SetterRootController"), runtime.invocations,
            () -> "only removeMetaClass ran: " + outcome.detail());
    }

    @Test
    void degradedRuntimeOperationFailsThePostRedefinitionOutcome() {
        final GrailsRuntime runtime = new SuccessfulRuntime() {
            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                return GrailsOperationResult.failed("metaclass unavailable");
            }
        };
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, String.class, false, false)));

        final PostRedefinitionOutcome outcome = handler.afterRedefinition(List.of(Path.of(
            "grails-app/services/example/ExistingService.java")));

        assertFalse(outcome.success());
        assertTrue(outcome.detail().contains("remove MetaClass"));
    }

    @Test
    void classNotificationFailuresAndDeliveriesRemainConservativelyUnsafe() {
        for (final String phase : List.of("delivered", "failed", "throws")) {
            final ClassChangeTrackingRuntime tracked = new ClassChangeTrackingRuntime(new SuccessfulRuntime() {
                @Override
                public GrailsOperationResult informOfClassChange(final Class<?> changed) {
                    return switch (phase) {
                        case "delivered" -> GrailsOperationResult.completed(1);
                        case "failed" -> GrailsOperationResult.failed("recipient may have mutated");
                        case "throws" -> throw new IllegalStateException("recipient threw after mutation");
                        default -> throw new AssertionError(phase);
                    };
                }
            });
            if (phase.equals("throws")) {
                assertThrows(IllegalStateException.class, () -> tracked.informOfClassChange(String.class));
            } else {
                tracked.informOfClassChange(String.class);
            }
            assertTrue(tracked.attempted(), phase);
        }
    }

    @Test
    void laterZeroRecipientSuccessDoesNotEraseEarlierDelivery() {
        final ClassChangeTrackingRuntime tracked = new ClassChangeTrackingRuntime(new SuccessfulRuntime() {
            @Override
            public GrailsOperationResult informOfClassChange(final Class<?> changed) {
                return GrailsOperationResult.completed(changed == String.class ? 1 : 0);
            }
        });

        tracked.informOfClassChange(String.class);
        tracked.informOfClassChange(Integer.class);

        assertTrue(tracked.attempted());
    }

    private static final List<String> lifecycleCalls = new ArrayList<>();
    private static String lifecycleValue = "old";

    private interface CachedProbe {
        void initialize();

        String cached();
    }

    private static CachedProbe newProbe(final Class<? extends CachedProbe> type) {
        try {
            final var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static class ApplicationBase {
        private final String cached;

        ApplicationBase() {
            cached = initialMessage();
        }

        String initialMessage() {
            return "base";
        }

        final String message() {
            return cached;
        }
    }

    private static final class OverrideController extends ApplicationBase {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";

        @Override
        String initialMessage() {
            calls.add("initialMessage");
            return value;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "override";
        }
    }

    private static class HelperBase {
        private final String cached;

        HelperBase() {
            cached = initialMessage();
        }

        String initialMessage() {
            return "base";
        }

        final String cached() {
            return cached;
        }
    }

    private static final class LeafHelperController extends HelperBase {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";

        @Override
        String initialMessage() {
            calls.add("initialMessage");
            return helper();
        }

        private static String helper() {
            calls.add("helper");
            return value;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "leaf-helper";
        }
    }

    private static final class PostConstructService implements CachedProbe {
        private String cached;

        @Override
        @PostConstruct
        public void initialize() {
            cached = helper();
        }

        private String helper() {
            lifecycleCalls.add("helper");
            return lifecycleValue;
        }

        @Override
        public String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "service-v1";
        }

        @Override
        public String toString() {
            lifecycleCalls.add("toString");
            return "post-construct";
        }
    }

    private static final class AfterPropertiesSetService implements CachedProbe {
        private String cached;

        @Override
        public void initialize() {
            afterPropertiesSet();
        }

        public void afterPropertiesSet() {
            cached = helper();
        }

        private String helper() {
            lifecycleCalls.add("helper");
            return lifecycleValue;
        }

        @Override
        public String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "service-v1";
        }

        @Override
        public String toString() {
            lifecycleCalls.add("toString");
            return "after-properties-set";
        }
    }

    private static GrailsPostRedefinitionHandler handlerFor(
        final RecordingRuntime runtime,
        final String path,
        final GrailsArtefactType type,
        final Class<?> loaded
    ) {
        return new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                Path.of(path), type, loaded, false, false)));
    }

    private static Map<String, byte[]> closureNamespace(final String literal) throws Exception {
        return compileGroovy("""
            import groovy.transform.CompileStatic
            @CompileStatic
            class ClosureNamespaceController {
                static final java.util.List calls = []
                static String getNamespace() {
                    calls.add('getNamespace')
                    return ({ -> '%s' }).call()
                }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'closure-namespace' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> closureCallingHelper(final String literal) throws Exception {
        return compileGroovy("ClosureHelperController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class ClosureHelperController {
                static final java.util.List calls = []
                final String cached = ({ -> helper() }).call()
                static String helper() { return '%s' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'closure-helper' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> nestedClosureCallingHelper(final String literal) throws Exception {
        return compileGroovy("NestedClosureHelperController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class NestedClosureHelperController {
                static final java.util.List calls = []
                final String cached = ({ -> ({ -> helper() }).call() }).call()
                static String helper() { return '%s' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'nested-closure-helper' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> ownerClosureCallingHelper(final String literal) throws Exception {
        return compileGroovy("OwnerClosureController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class OwnerClosureController {
                static final java.util.List calls = []
                final String cached = ({ -> first() }).call()
                static String first() { return ({ -> helper() }).call() }
                static String helper() { return '%s' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'owner-closure' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> reflectiveInitializer(final String literal) throws Exception {
        return compileGroovy("ReflectiveInitController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class ReflectiveInitController {
                static final java.util.List calls = []
                final String cached = (String) ReflectiveInitController.class.getDeclaredMethod('helper').invoke(null)
                static String helper() { return '%s' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'reflective-init' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> reflectiveNamespace(final String literal) throws Exception {
        return compileGroovy("ReflectiveNamespaceController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class ReflectiveNamespaceController {
                static final java.util.List calls = []
                static String getNamespace() {
                    calls.add('getNamespace')
                    return (String) ReflectiveNamespaceController.class.getDeclaredMethod('helper').invoke(null)
                }
                static String helper() { return '%s' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'reflective-namespace' }
            }
            """.formatted(literal));
    }

    private static byte[] replaceConstructorString(final byte[] original, final String from, final String to) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitLdcInsn(final Object value) {
                        super.visitLdcInsn(from.equals(value) ? to : value);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] constructorConcatenatesThis(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        final Handle bootstrap = new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/StringConcatFactory",
            "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            false);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitInvokeDynamicInsn(
                    "makeConcatWithConstants",
                    "(L" + internalName + ";)Ljava/lang/String;",
                    bootstrap,
                    "\u0001");
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(3, 1);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static Handle stringConcatBootstrap() {
        return new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/StringConcatFactory",
            "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            false);
    }

    private static byte[] constructorJoinsThisOrNull(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        final Handle bootstrap = stringConcatBootstrap();
        final Label isNull = new Label();
        final Label join = new Label();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitInsn(Opcodes.ICONST_1);
                delegate.visitJumpInsn(Opcodes.IFEQ, isNull);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitJumpInsn(Opcodes.GOTO, join);
                delegate.visitLabel(isNull);
                delegate.visitInsn(Opcodes.ACONST_NULL);
                delegate.visitLabel(join);
                delegate.visitInvokeDynamicInsn(
                    "makeConcatWithConstants",
                    "(Ljava/lang/Object;)Ljava/lang/String;",
                    bootstrap,
                    "\u0001");
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 1);
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(2, 2);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] constructorLoopsAlias(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        final Handle bootstrap = stringConcatBootstrap();
        final Label loop = new Label();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitInsn(Opcodes.ACONST_NULL);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitInsn(Opcodes.ICONST_0);
                delegate.visitVarInsn(Opcodes.ISTORE, 2);
                delegate.visitLabel(loop);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 1);
                delegate.visitInvokeDynamicInsn(
                    "makeConcatWithConstants",
                    "(Ljava/lang/Object;)Ljava/lang/String;",
                    bootstrap,
                    "\u0001");
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitIincInsn(2, 1);
                delegate.visitVarInsn(Opcodes.ILOAD, 2);
                delegate.visitInsn(Opcodes.ICONST_2);
                delegate.visitJumpInsn(Opcodes.IF_ICMPLT, loop);
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(2, 3);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] constructorSwitchJoinsThisOrNull(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        final Label caseZero = new Label();
        final Label otherwise = new Label();
        final Label join = new Label();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitInsn(Opcodes.ICONST_0);
                delegate.visitTableSwitchInsn(0, 0, otherwise, caseZero);
                delegate.visitLabel(caseZero);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitJumpInsn(Opcodes.GOTO, join);
                delegate.visitLabel(otherwise);
                delegate.visitInsn(Opcodes.ACONST_NULL);
                delegate.visitJumpInsn(Opcodes.GOTO, join);
                delegate.visitLabel(join);
                delegate.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "java/lang/String",
                    "valueOf",
                    "(Ljava/lang/Object;)Ljava/lang/String;",
                    false);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 1);
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(2, 2);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] constructorParsesAndCatches(final byte[] original) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        final Label start = new Label();
        final Label end = new Label();
        final Label handler = new Label();
        final Label done = new Label();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitTryCatchBlock(start, end, handler, "java/lang/NumberFormatException");
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitLabel(start);
                delegate.visitLdcInsn("1");
                delegate.visitMethodInsn(
                    Opcodes.INVOKESTATIC, "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I", false);
                delegate.visitInsn(Opcodes.POP);
                delegate.visitLabel(end);
                delegate.visitJumpInsn(Opcodes.GOTO, done);
                delegate.visitLabel(handler);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitLabel(done);
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(2, 2);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] constructorCatchReadsAlias(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        final Label start = new Label();
        final Label end = new Label();
        final Label handler = new Label();
        final Label after = new Label();
        final Label done = new Label();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitTryCatchBlock(start, end, handler, "java/lang/NumberFormatException");
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitLabel(start);
                delegate.visitLdcInsn("x");
                delegate.visitMethodInsn(
                    Opcodes.INVOKESTATIC, "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I", false);
                delegate.visitInsn(Opcodes.POP);
                delegate.visitInsn(Opcodes.ACONST_NULL);
                delegate.visitVarInsn(Opcodes.ASTORE, 1);
                delegate.visitLabel(end);
                delegate.visitJumpInsn(Opcodes.GOTO, after);
                delegate.visitLabel(handler);
                delegate.visitVarInsn(Opcodes.ASTORE, 2);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 1);
                delegate.visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false);
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitJumpInsn(Opcodes.GOTO, done);
                delegate.visitLabel(after);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitLdcInsn("unset");
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitLabel(done);
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(2, 3);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] afterPropertiesSetConcatenatesThis(final byte[] original, final String internalName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        final Handle bootstrap = new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/StringConcatFactory",
            "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            false);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"afterPropertiesSet".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitInvokeDynamicInsn(
                    "makeConcatWithConstants",
                    "(L" + internalName + ";)Ljava/lang/String;",
                    bootstrap,
                    "\u0001");
                delegate.visitFieldInsn(Opcodes.PUTFIELD, internalName, "cached", "Ljava/lang/String;");
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(3, 1);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void assertOldOrUnloaded(
        final ClassLoader loader,
        final String binaryName,
        final String oldBody,
        final ReloadOutcome outcome
    ) throws Exception {
        final var loaded = new RedefinitionService().findLoadedClass(binaryName, loader);
        if (loaded.isEmpty()) {
            return;
        }
        final var constructor = loaded.get().getDeclaredConstructor();
        constructor.setAccessible(true);
        final Object instance = constructor.newInstance();
        final var body = loaded.get().getDeclaredMethod("body");
        body.setAccessible(true);
        assertEquals(oldBody, body.invoke(instance),
            () -> binaryName + " stayed at the rejected generation: " + outcome.detail());
    }

    private static void publishDefined(final Class<?> type, final byte[] bytes) {
        final DefinedClassBytes.CommitStatus status = DefinedClassBytes.commitBatch(
            Map.of(type, bytes), Map.of(type, DefinedClassBytes.invalidationEpoch(type)));
        assertEquals(DefinedClassBytes.CommitStatus.COMMITTED, status);
    }

    private static byte[] replaceMethodConstant(
        final byte[] original,
        final String methodName,
        final String from,
        final String to
    ) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitLdcInsn(final Object value) {
                        super.visitLdcInsn(from.equals(value) ? to : value);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] replaceBootstrapPrefix(
        final byte[] original,
        final String methodName,
        final String fromPrefix,
        final String toPrefix
    ) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitInvokeDynamicInsn(
                        final String method,
                        final String methodDescriptor,
                        final Handle bootstrap,
                        final Object... arguments
                    ) {
                        final Object[] copy = arguments.clone();
                        for (int index = 0; index < copy.length; index++) {
                            if (copy[index] instanceof String text && text.startsWith(fromPrefix)) {
                                copy[index] = toPrefix + text.substring(fromPrefix.length());
                            }
                        }
                        super.visitInvokeDynamicInsn(method, methodDescriptor, bootstrap, copy);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] invertNullJump(final byte[] original, final String methodName) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitJumpInsn(final int opcode, final Label label) {
                        final int flipped = switch (opcode) {
                            case Opcodes.IFNULL -> Opcodes.IFNONNULL;
                            case Opcodes.IFNONNULL -> Opcodes.IFNULL;
                            default -> opcode;
                        };
                        super.visitJumpInsn(flipped, label);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static Map<String, byte[]> closureInitializer(final String literal) throws Exception {
        return compileGroovy("ClosureInitController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class ClosureInitController {
                static final java.util.List calls = []
                final String cached = ({ -> '%s' }).call()
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'closure-init' }
            }
            """.formatted(literal));
    }

    private static Map<String, byte[]> nestedClasses(final Map<String, byte[]> classes, final String outerSimpleName) {
        final Map<String, byte[]> nested = new LinkedHashMap<>();
        for (final Map.Entry<String, byte[]> entry : classes.entrySet()) {
            if (entry.getKey().contains(outerSimpleName + "$")) {
                nested.put(entry.getKey(), entry.getValue());
            }
        }
        return nested;
    }

    private static Map<String, byte[]> compileGroovy(final String source) throws Exception {
        return compileGroovy("ClosureNamespaceController.groovy", source);
    }

    private static Map<String, byte[]> crossPackagePackagePrivateControllers() {
        final Map<String, byte[]> classes = new LinkedHashMap<>();
        classes.put("hidden.ReviewBase", reviewBase());
        classes.put("demo.ReviewController", reviewController());
        return classes;
    }

    private static byte[] reviewBase() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
            "hidden/ReviewBase", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PROTECTED, "cached", "Ljava/lang/String;", null, null).visitEnd();
        final MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitInsn(Opcodes.DUP);
        init.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL, "hidden/ReviewBase", "seed", "()Ljava/lang/String;", false);
        init.visitFieldInsn(Opcodes.PUTFIELD, "hidden/ReviewBase", "cached", "Ljava/lang/String;");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(2, 1);
        init.visitEnd();
        final MethodVisitor seed = writer.visitMethod(0, "seed", "()Ljava/lang/String;", null, null);
        seed.visitCode();
        seed.visitLdcInsn("old");
        seed.visitInsn(Opcodes.ARETURN);
        seed.visitMaxs(1, 1);
        seed.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] reviewController() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
            "demo/ReviewController", null, "hidden/ReviewBase", null);
        final MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "hidden/ReviewBase", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        final MethodVisitor seed = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "seed", "()Ljava/lang/String;", null, null);
        seed.visitCode();
        seed.visitLdcInsn("unrelated");
        seed.visitInsn(Opcodes.ARETURN);
        seed.visitMaxs(1, 1);
        seed.visitEnd();
        final MethodVisitor evidence = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "evidence", "()Ljava/lang/String;", null, null);
        evidence.visitCode();
        evidence.visitLdcInsn("old");
        evidence.visitInsn(Opcodes.ARETURN);
        evidence.visitMaxs(1, 1);
        evidence.visitEnd();
        final MethodVisitor index = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "index", "()Ljava/lang/String;", null, null);
        index.visitCode();
        index.visitVarInsn(Opcodes.ALOAD, 0);
        index.visitFieldInsn(Opcodes.GETFIELD, "hidden/ReviewBase", "cached", "Ljava/lang/String;");
        index.visitInsn(Opcodes.ARETURN);
        index.visitMaxs(1, 1);
        index.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static Map<String, byte[]> widenedPackagePrivateControllers() {
        final Map<String, byte[]> classes = new LinkedHashMap<>();
        classes.put("p.ReviewBase", widenedReviewBase());
        classes.put("p.ReviewBridge", widenedReviewBridge());
        classes.put("demo.ReviewController", widenedReviewController());
        return classes;
    }

    private static byte[] widenedReviewBase() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
            "p/ReviewBase", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PROTECTED, "cached", "Ljava/lang/String;", null, null).visitEnd();
        final MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitInsn(Opcodes.DUP);
        init.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL, "p/ReviewBase", "evidence", "()Ljava/lang/String;", false);
        init.visitFieldInsn(Opcodes.PUTFIELD, "p/ReviewBase", "cached", "Ljava/lang/String;");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(2, 1);
        init.visitEnd();
        final MethodVisitor evidence = writer.visitMethod(0, "evidence", "()Ljava/lang/String;", null, null);
        evidence.visitCode();
        evidence.visitLdcInsn("base");
        evidence.visitInsn(Opcodes.ARETURN);
        evidence.visitMaxs(1, 1);
        evidence.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] widenedReviewBridge() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
            "p/ReviewBridge", null, "p/ReviewBase", null);
        final MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "p/ReviewBase", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        final MethodVisitor evidence = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "evidence", "()Ljava/lang/String;", null, null);
        evidence.visitCode();
        evidence.visitLdcInsn("bridge");
        evidence.visitInsn(Opcodes.ARETURN);
        evidence.visitMaxs(1, 1);
        evidence.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] widenedReviewController() {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
            "demo/ReviewController", null, "p/ReviewBridge", null);
        final MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "p/ReviewBridge", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        final MethodVisitor evidence = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "evidence", "()Ljava/lang/String;", null, null);
        evidence.visitCode();
        evidence.visitLdcInsn("old");
        evidence.visitInsn(Opcodes.ARETURN);
        evidence.visitMaxs(1, 1);
        evidence.visitEnd();
        final MethodVisitor index = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "index", "()Ljava/lang/String;", null, null);
        index.visitCode();
        index.visitVarInsn(Opcodes.ALOAD, 0);
        index.visitFieldInsn(Opcodes.GETFIELD, "p/ReviewBase", "cached", "Ljava/lang/String;");
        index.visitInsn(Opcodes.ARETURN);
        index.visitMaxs(1, 1);
        index.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static Map<String, byte[]> sameNameControllers() throws Exception {
        return compileGroovy("SameNameController.groovy", """
            import groovy.transform.CompileStatic
            @CompileStatic
            class SameNameBase {
                private String cached
                SameNameBase() { cached = helper() }
                private String helper() { return 'old' }
            }
            @CompileStatic
            class SameNameController extends SameNameBase {
                static final java.util.List calls = []
                String helper() { return 'stable' }
                String evidence() { return 'controller-v1' }
                String toString() { calls.add('toString'); return 'same-name' }
            }
            """);
    }

    private static Map<String, byte[]> compileGroovy(final String fileName, final String source) throws Exception {
        final CompilationUnit unit = new CompilationUnit();
        unit.addSource(fileName, source);
        unit.compile();
        final Map<String, byte[]> classes = new LinkedHashMap<>();
        for (final GroovyClass groovyClass : unit.getClasses()) {
            classes.put(groovyClass.getName().replace('/', '.'), groovyClass.getBytes());
        }
        return classes;
    }

    private static byte[] classBytes(final Map<String, byte[]> classes, final String simpleName) {
        for (final Map.Entry<String, byte[]> entry : classes.entrySet()) {
            if (entry.getKey().endsWith(simpleName) && !entry.getKey().contains("$")) {
                return entry.getValue();
            }
        }
        throw new IllegalStateException("Groovy compilation did not emit " + simpleName);
    }

    private static byte[] constructorDropsFieldStores(final byte[] original) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name) || !"()V".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitVarInsn(Opcodes.ALOAD, 0);
                delegate.visitMethodInsn(
                    Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                delegate.visitInsn(Opcodes.RETURN);
                delegate.visitMaxs(1, 1);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static String methodBody(final byte[] bytes, final String methodName) {
        final StringBuilder body = new StringBuilder();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                if (!methodName.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(final int opcode) {
                        body.append(opcode).append(';');
                    }

                    @Override
                    public void visitMethodInsn(
                        final int opcode,
                        final String owner,
                        final String method,
                        final String methodDescriptor,
                        final boolean interfaceMethod
                    ) {
                        body.append(opcode).append(':').append(owner).append('.').append(method)
                            .append(methodDescriptor).append(';');
                    }

                    @Override
                    public void visitTypeInsn(final int opcode, final String type) {
                        body.append(opcode).append(':').append(type).append(';');
                    }

                    @Override
                    public void visitFieldInsn(
                        final int opcode,
                        final String owner,
                        final String field,
                        final String fieldDescriptor
                    ) {
                        body.append(opcode).append(':').append(owner).append('.').append(field)
                            .append(fieldDescriptor).append(';');
                    }

                    @Override
                    public void visitInvokeDynamicInsn(
                        final String method,
                        final String methodDescriptor,
                        final Handle bootstrap,
                        final Object... arguments
                    ) {
                        body.append("indy:").append(method).append(methodDescriptor).append('@')
                            .append(bootstrap).append(java.util.Arrays.toString(arguments)).append(';');
                    }

                    @Override
                    public void visitLdcInsn(final Object value) {
                        body.append("ldc:").append(value).append(';');
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return body.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> groovyCalls(final Class<?> type) {
        try {
            final var field = type.getDeclaredField("calls");
            field.setAccessible(true);
            return (List<String>) field.get(null);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void clearGroovyCalls(final Class<?> type) {
        groovyCalls(type).clear();
    }

    private static String invokeNoArgs(final Object instance, final String name) {
        try {
            return (String) instance.getClass().getMethod(name).invoke(instance);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String inheritedCached(final Object instance) {
        Class<?> type = instance.getClass();
        while (type != null) {
            try {
                final var field = type.getDeclaredField("cached");
                field.setAccessible(true);
                return (String) field.get(instance);
            } catch (final NoSuchFieldException exception) {
                type = type.getSuperclass();
            } catch (final IllegalAccessException exception) {
                throw new IllegalStateException(exception);
            }
        }
        throw new IllegalStateException("cached");
    }

    private static String cachedField(final Object instance) {
        try {
            final var field = instance.getClass().getDeclaredField("cached");
            field.setAccessible(true);
            return (String) field.get(instance);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String cachedArrayElement(final Object instance) {
        try {
            final var field = instance.getClass().getDeclaredField("cached");
            field.setAccessible(true);
            return ((String[]) field.get(instance))[0];
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static final class MapLoader extends ClassLoader {
        private Map<String, byte[]> classes;

        private MapLoader(final Map<String, byte[]> classes) {
            super(GrailsPostRedefinitionHandlerTest.class.getClassLoader());
            this.classes = classes;
        }

        private void publish(final Map<String, byte[]> next) {
            classes = next;
        }

        private Class<?> load(final String simpleName) {
            String outerName = null;
            for (final Map.Entry<String, byte[]> entry : classes.entrySet()) {
                if (entry.getKey().contains("$")) {
                    if (findLoadedClass(entry.getKey()) == null) {
                        defineClass(entry.getKey(), entry.getValue(), 0, entry.getValue().length);
                    }
                } else if (entry.getKey().endsWith(simpleName)) {
                    outerName = entry.getKey();
                }
            }
            if (outerName == null) {
                throw new IllegalStateException("Groovy compilation did not emit " + simpleName);
            }
            final byte[] bytes = classes.get(outerName);
            return defineClass(outerName, bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(final String name) {
            final String binaryName = name.endsWith(".class")
                ? name.substring(0, name.length() - ".class".length()).replace('/', '.')
                : name;
            final byte[] bytes = classes.get(binaryName);
            if (bytes != null) {
                return new ByteArrayInputStream(bytes);
            }
            return super.getResourceAsStream(name);
        }
    }

    private static final class ApplicationHelper {
        private static String value = "old";

        private static String current() {
            return value;
        }
    }

    private static final class ExternalInitController {
        private static final List<String> calls = new ArrayList<>();
        private final String cached = ApplicationHelper.current();

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "external-init";
        }
    }

    private static final class ExternalLifecycle {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        private void afterPropertiesSet() {
            cached = ApplicationHelper.current();
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "service-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "external-lifecycle";
        }
    }

    private static final class EvidenceCaller {
        private static final List<String> calls = new ArrayList<>();

        private static String evidence() {
            calls.add("evidence");
            return ApplicationHelper.current();
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "evidence-caller";
        }
    }

    private static final class ConstantInitController {
        private static final List<String> calls = new ArrayList<>();
        private final String cached;

        private ConstantInitController() {
            cached = "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "constant-init";
        }
    }

    private static final class InitializerController {
        private static String value = "old";
        private final String message = initialMessage();

        private static String initialMessage() {
            return value;
        }

        private String message() {
            return message;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }
    }

    private static final class NestedHelperController {
        private static String value = "old";
        private final String cached = initialMessage();

        private static String initialMessage() {
            return helper();
        }

        private static String helper() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }
    }

    private static final class MethodHandleInitController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private MethodHandleInitController() {
            try {
                cached = (String) MethodHandles.lookup()
                    .findStatic(MethodHandleInitController.class, "helper", MethodType.methodType(String.class))
                    .invokeWithArguments();
            } catch (final Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }

        private static String helper() {
            calls.add("helper");
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "method-handle-init";
        }
    }

    private static final class ValueOfController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private ValueOfController() {
            cached = String.valueOf(this);
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }
    }

    private static final class MetaAutowiredController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        @MyAutowired
        void configure() {
            calls.add("configure");
            cached = message();
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "meta-autowired";
        }
    }

    private static final class AutowiredSetterController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        @Autowired
        void setDependency(final String ignored) {
            cached = helper();
        }

        private String helper() {
            calls.add("helper");
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "autowired-setter";
        }
    }

    private static final class CallbackInitializer {
        private final String value;

        private CallbackInitializer(final CallbackInitController controller) {
            value = controller.helper();
        }

        private String value() {
            return value;
        }
    }

    private static final class CallbackInitController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final CallbackInitializer delegate;

        private CallbackInitController() {
            delegate = new CallbackInitializer(this);
        }

        private String helper() {
            calls.add("helper");
            return value;
        }

        private String cached() {
            return delegate.value();
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "callback-init";
        }
    }

    private static class PrivateInitBase {
        private String cached;

        private PrivateInitBase() {
            init();
        }

        private void init() {
            cached = helper();
        }

        String helper() {
            return "base";
        }

        final String cached() {
            return cached;
        }
    }

    private static final class PrivateInitController extends PrivateInitBase {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";

        private void init() {
            calls.add("subclass-init");
        }

        @Override
        String helper() {
            calls.add("helper");
            return value;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "private-init";
        }
    }

    private static Class<?> groovyController(final String source, final String name) throws Exception {
        final CompilationUnit unit = new CompilationUnit();
        unit.addSource(name + ".groovy", source);
        unit.compile();
        byte[] bytes = null;
        String binaryName = null;
        for (final GroovyClass groovyClass : unit.getClasses()) {
            if (groovyClass.getName().endsWith(name)) {
                bytes = groovyClass.getBytes();
                binaryName = groovyClass.getName().replace('/', '.');
            }
        }
        if (bytes == null || binaryName == null) {
            throw new IllegalStateException("Groovy compilation did not emit " + name);
        }
        return new BytesLoader(bytes, binaryName).load();
    }

    private static final class BytesLoader extends ClassLoader {
        private final String resource;
        private final byte[] bytes;

        private BytesLoader(final byte[] bytes, final String className) {
            super(GrailsPostRedefinitionHandlerTest.class.getClassLoader());
            this.bytes = bytes;
            this.resource = className.replace('.', '/') + ".class";
        }

        private Class<?> load() {
            return defineClass(resource.substring(0, resource.length() - ".class".length()).replace('/', '.'),
                bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(final String name) {
            if (resource.equals(name)) {
                return new ByteArrayInputStream(bytes);
            }
            return super.getResourceAsStream(name);
        }
    }

    private static byte[] returningCharConstant(final byte[] original, final String methodName, final char value) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!methodName.equals(name) || !"(I)C".equals(descriptor)) {
                    return delegate;
                }
                delegate.visitCode();
                delegate.visitIntInsn(Opcodes.BIPUSH, value);
                delegate.visitInsn(Opcodes.IRETURN);
                delegate.visitMaxs(1, (access & Opcodes.ACC_STATIC) == 0 ? 2 : 1);
                delegate.visitEnd();
                return null;
            }
        }, 0);
        return writer.toByteArray();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Autowired
    private @interface MyAutowired {
    }

    private static final class MessageIdentityController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private MessageIdentityController() {
            cached = String.valueOf(identity());
        }

        private Object identity() {
            return this;
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class IdentityValueController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private IdentityValueController() {
            cached = String.valueOf(identity());
        }

        private IdentityValueController identity() {
            return this;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }
    }

    private static final class CharAtController implements CharSequence {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private CharAtController() {
            cached = new StringBuilder(this).toString();
        }

        @Override
        public int length() {
            return 1;
        }

        @Override
        public char charAt(final int index) {
            return value.charAt(0);
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {
            return this;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "char-at";
        }
    }

    private static final class NestedStringController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private NestedStringController() {
            cached = new Initializer(this).value();
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }

        private static final class Initializer {
            private final String value;

            private Initializer(final NestedStringController controller) {
                value = String.valueOf(controller);
            }

            private String value() {
                return value;
            }
        }
    }

    private static final class BeanNameController implements BeanNameAware {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        @Override
        public void setBeanName(final String name) {
            cached = helper();
        }

        private String helper() {
            calls.add("helper");
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "bean-name";
        }
    }

    private static final class PackageInitController extends hidden.PackageInitBase {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";

        public void init() {
            calls.add("public-init");
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }
    }

    private static final class SettingsActionService {
        private SettingsActionService() {
        }

        static String current() {
            return "from-service";
        }
    }

    private static final class SettingsActionController {
        private static final List<String> calls = new ArrayList<>();

        public String settings() {
            calls.add("settings");
            return SettingsActionService.current();
        }

        public String index() {
            return "index-v1";
        }

        public String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "settings-action";
        }
    }

    private static final class LifecycleConcatEvidenceController {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        public void afterPropertiesSet() {
            cached = "unset";
        }

        private String cached() {
            calls.add("cached");
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class StringConcatEvidenceController {
        private final String cached;

        private StringConcatEvidenceController() {
            cached = "unset";
        }

        private String cached() {
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            return evidence();
        }
    }

    private static final class LoopAliasController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private LoopAliasController() {
            cached = "unset";
        }

        private String cached() {
            return cached;
        }

        public String helper() {
            return value;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return helper();
        }
    }

    private static final class SwitchJoinController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private SwitchJoinController() {
            cached = "unset";
        }

        private String cached() {
            return cached;
        }

        public String helper() {
            return value;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return helper();
        }
    }

    private static final class ParseCatchController {
        private ParseCatchController() {
        }

        private String evidence() {
            return "old";
        }
    }

    private static final class CatchAliasController {
        private static final List<String> calls = new ArrayList<>();
        private final String cached;

        private CatchAliasController() {
            cached = "unset";
        }

        private String cached() {
            calls.add("cached");
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class InterfaceMessageController implements MessageSourceResolvable {
        private static final List<String> calls = new ArrayList<>();
        private final String cached;

        @SuppressWarnings("this-escape")
        private InterfaceMessageController() {
            cached = ((MessageSourceResolvable) this).getDefaultMessage();
        }

        @Override
        public String[] getCodes() {
            return new String[0];
        }

        @Override
        public String getDefaultMessage() {
            return evidence();
        }

        private String index() {
            return cached;
        }

        public String evidence() {
            calls.add("evidence");
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "interface-message";
        }
    }

    private static final class ThrownThisController extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final List<String> calls = new ArrayList<>();
        private final String cached;

        @SuppressWarnings("this-escape")
        private ThrownThisController() {
            super();
            final String stored;
            try {
                throw this;
            } catch (final RuntimeException caught) {
                stored = caught.toString();
            }
            cached = stored;
        }

        private String cached() {
            calls.add("cached");
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    @SuppressWarnings("this-escape")
    private static final class StackTraceEvidenceController extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        public Throwable fillInStackTrace() {
            cached = evidence();
            return this;
        }

        public String index() {
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "stack-trace";
        }
    }

    private static final class InjectedSelfController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private InjectedSelfController self;
        private String cached;

        public void setSelf(final InjectedSelfController injected) {
            self = injected;
        }

        public void afterPropertiesSet() {
            cached = String.valueOf(self);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class StaticObjectEvidenceController {
        private static final List<String> calls = new ArrayList<>();
        private static Object self;
        private String cached;

        public void afterPropertiesSet() {
            cached = String.valueOf(self);
        }

        public String index() {
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class PeerArrayEvidenceController {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        public void setPeers(final Object[] peers) {
            cached = String.valueOf(peers[0]);
        }

        public String index() {
            return cached;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class RemovedStoreController {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        private RemovedStoreController() {
            cached = "old";
        }

        private String cached() {
            calls.add("cached");
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "evidence";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "removed-store";
        }
    }

    private static class Base {
        private final String cached;

        @SuppressWarnings("this-escape")
        private Base() {
            cached = message();
        }

        final String cached() {
            return cached;
        }

        String message() {
            return "old";
        }
    }

    private static final class StaleController extends Base {
        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }
    }

    private static class SharedInitSuper {
        private final String cached;

        private SharedInitSuper() {
            cached = "old";
        }

        String cached() {
            return cached;
        }
    }

    private static final class SharedInitController extends SharedInitSuper {
        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }
    }

    private static final class PublicFieldSetterController {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        public void setDependency(final String ignored) {
            cached = "old";
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "public-field-setter";
        }
    }

    private static final class ArrayStoreSetterController {
        private static final List<String> calls = new ArrayList<>();
        private final String[] cached = {"unset"};

        public void setDependency(final String ignored) {
            cached[0] = "old";
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "array-store-setter";
        }
    }

    private static final class LostFlowHelperController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private LostFlowHelperController() {
            final int ignored = (int) System.nanoTime();
            cached = String.valueOf(this);
            if (ignored == Integer.MIN_VALUE) {
                throw new IllegalStateException("clock");
            }
        }

        private String cached() {
            return cached;
        }

        public String helper() {
            return value;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return helper();
        }
    }

    private static final class BeanWrapperMessageController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private BeanWrapperMessageController() {
            cached = (String) new BeanWrapperImpl(this).getPropertyValue("message");
        }

        public String getMessage() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "bean-wrapper-message";
        }
    }

    private static final class ConcatBeanNameController implements BeanNameAware {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        @Override
        public void setBeanName(final String name) {
            cached = "old-" + name;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "concat-bean-name";
        }
    }

    private static final class NullCheckBeanNameController implements BeanNameAware {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        @Override
        public void setBeanName(final String name) {
            if (name == null) {
                cached = "absent";
            } else {
                cached = "present";
            }
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "null-check-bean-name";
        }
    }

    private static final class PlainSetterController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        void setDependency(final String ignored) {
            cached = helper();
        }

        private String helper() {
            calls.add("helper");
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "plain-setter";
        }
    }

    private static final class NanoTimeValueController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private NanoTimeValueController() {
            final int ignored = (int) System.nanoTime();
            cached = String.valueOf(this);
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }
    }

    private static final class AliasValueController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private AliasValueController() {
            final AliasValueController self = this;
            cached = String.valueOf(self);
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return value;
        }
    }

    private static final class PropertyAccessController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private PropertyAccessController() {
            cached = (String) PropertyAccessorFactory.forBeanPropertyAccess(this).getPropertyValue("message");
        }

        public String getMessage() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "property-access";
        }
    }

    private static final class FieldSelfController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final FieldSelfController self;
        private final String cached;

        @SuppressWarnings("this-escape")
        private FieldSelfController() {
            self = this;
            cached = String.valueOf(self);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class ArraySelfController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final Object[] selves = new Object[1];
        private final String cached;

        @SuppressWarnings("this-escape")
        private ArraySelfController() {
            selves[0] = this;
            cached = String.valueOf(selves[0]);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class LostInitializeController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached;

        @SuppressWarnings("this-escape")
        private LostInitializeController() {
            initialize();
        }

        private void initialize() {
            final int ignored = (int) System.nanoTime();
            cached = String.valueOf(this);
            if (ignored == Integer.MIN_VALUE) {
                throw new IllegalStateException("clock");
            }
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class JoinedSelfController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        private JoinedSelfController() {
            this(true);
        }

        @SuppressWarnings("this-escape")
        private JoinedSelfController(final boolean useSelf) {
            final Object ref;
            if (useSelf) {
                ref = this;
            } else {
                ref = new Object();
            }
            cached = String.valueOf(ref);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class CompanionCaptureController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private CompanionCaptureController() {
            cached = new Capture(this).cached;
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }

        private static final class Capture {
            private final String cached;

            private Capture(final CompanionCaptureController owner) {
                cached = String.valueOf(owner);
            }
        }
    }

    private static final class InvokerMessageController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private InvokerMessageController() {
            cached = (String) InvokerHelper.invokeMethod(this, "message", (Object) null);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class ObjectCaptureController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private ObjectCaptureController() {
            cached = Capture.capture(this);
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }

        private static final class Capture {
            private static String capture(final Object owner) {
                return String.valueOf(owner);
            }
        }
    }

    private static final class ClosureBeanController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private ClosureBeanController() {
            cached = new Read(this).read();
        }

        public String getMessage() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return getMessage();
        }

        private static final class Read extends Closure<String> {
            private static final long serialVersionUID = 1L;

            private Read(final Object owner) {
                super(owner, owner);
            }

            private String read() {
                return (String) new BeanWrapperImpl(((Closure<?>) this).getThisObject()).getPropertyValue("message");
            }
        }
    }

    private static final class ConstructorLambdaController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private ConstructorLambdaController() {
            cached = ((Supplier<String>) () -> String.valueOf(this)).get();
        }

        public String message() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return message();
        }
    }

    private static final class SameClassCaptureController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private SameClassCaptureController() {
            cached = capture(this);
        }

        private static String capture(final Object owner) {
            return String.valueOf(owner);
        }

        public String getMessage() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return getMessage();
        }
    }

    private interface ReloadableLifecycle {
        void setCached(String value);

        default void afterPropertiesSet() {
            setCached("old");
        }
    }

    private static final class InterfaceDefaultController implements ReloadableLifecycle {
        private static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        @Override
        public void setCached(final String value) {
            cached = value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "interface-default";
        }
    }

    private interface CachingInitializer extends org.springframework.beans.factory.InitializingBean {
        String message();

        void setCached(String value);

        @Override
        default void afterPropertiesSet() {
            setCached(message());
        }
    }

    private static final class DefaultLifecycleController implements CachingInitializer {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        @Override
        public String message() {
            return value;
        }

        @Override
        public void setCached(final String value) {
            cached = value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "default-lifecycle";
        }
    }

    private static final class ArrayCompanionController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private final String cached;

        @SuppressWarnings("this-escape")
        private ArrayCompanionController() {
            cached = new Capture(this).cached;
        }

        public String getMessage() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return getMessage();
        }

        private static final class Capture {
            private final String cached;

            private Capture(final ArrayCompanionController owner) {
                final Object[] holder = new Object[] {owner};
                cached = String.valueOf(holder[0]);
            }
        }
    }

    private static final class SetterRootController {
        private static final List<String> calls = new ArrayList<>();
        private static String value = "old";
        private String cached = "unset";

        void setDependency(final String ignored) {
            calls.add("set");
            cached = helper();
        }

        public String helper() {
            return value;
        }

        private String cached() {
            return cached;
        }

        @SuppressWarnings("unused")
        private String evidence() {
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "setter-root";
        }
    }

    private static class SuccessfulRuntime implements GrailsRuntime {
        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult republishUrlMappings() {
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult evictTemplateCaches() {
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult evictMessageSourceCache() {
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult removeMetaClass(final Class<?> type) {
            return GrailsOperationResult.completed();
        }
    }

    private static final class RecordingRuntime extends SuccessfulRuntime {
        private final List<String> invocations = new ArrayList<>();

        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            invocations.add("inform:" + changed.getSimpleName());
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            invocations.add("refresh");
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult removeMetaClass(final Class<?> type) {
            invocations.add("remove:" + type.getSimpleName());
            return GrailsOperationResult.completed();
        }
    }
}

package com.triumphinteractive.reload.grails;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import static org.junit.jupiter.api.Assertions.*;

final class GrailsRequestExecutionTest {
    @Test
    void verifiedBodySkipsSnapshotAndRequiresValidEvidenceAfterMutation() throws Exception {
        final byte[] previous = service("v1", "other");
        final byte[] candidate = service("v2", "other");
        final Class<?> owner = load(previous);
        final var method = owner.getMethod("message");
        final var sources = List.of(Path.of("grails-app/services/sample/SampleService.groovy"));
        final var resolutions = new AtomicInteger();
        final var runtime = (GrailsRuntime) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] { GrailsRuntime.class }, (proxy, call, arguments) -> {
                assertEquals("removeMetaClass", call.getName());
                return GrailsOperationResult.completed();
            });
        final var handler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime, paths -> {
            resolutions.incrementAndGet();
            return List.of(new GrailsRefreshSequencer.ChangedArtefact(
                paths.getFirst(), GrailsArtefactType.SERVICE, owner, false, false));
        });

        inRequest(owner, method);
        var scope = handler.beforeBodyRedefinition(sources, owner, previous, candidate);
        try {
            assertEquals(0, resolutions.get());
            assertTrue(handler.afterRedefinition(sources, Optional.empty(), List.of(owner)).success());
            assertEquals(1, resolutions.get());
        } finally {
            scope.close();
        }
        scope = handler.beforeBodyRedefinition(sources, owner, previous, candidate);
        try {
            assertTrue(handler.afterRedefinition(sources, Optional.empty(), List.of(owner, String.class))
                .contextRebuildRequired());
        } finally {
            scope.close();
        }
        scope = handler.beforeBodyRedefinition(sources, owner, previous, candidate);
        try {
            method.invoke(owner.getConstructor().newInstance());
            assertTrue(handler.afterRedefinition(sources, Optional.empty(), List.of(owner)).contextRebuildRequired());
        } finally {
            scope.close();
        }
        // The next edit has no valid proof. Restore the usual pre-mutation snapshot path.
        final int count = resolutions.get();
        handler.beforeBodyRedefinition(sources, owner, previous, candidate).close();
        assertEquals(count + 1, resolutions.get());
    }

    @Test
    void requiresRealExecutionAndRejectsLaterNonRequestUse() throws Exception {
        final byte[] previous = service("v1", "other");
        final byte[] candidate = service("v2", "other");
        final Class<?> owner = load(previous);
        final var edit = GrailsRequestExecution.literalEdit(owner, previous, candidate);
        assertNotNull(edit);
        assertFalse(edit.requestOnly());
        final var method = owner.getMethod("message");
        inRequest(owner, method);
        assertTrue(edit.requestOnly());
        method.invoke(owner.getConstructor().newInstance());
        assertFalse(edit.requestOnly());
        assertFalse(GrailsRequestExecution.literalEdit(load(previous), previous, candidate).requestOnly());
        assertNull(GrailsRequestExecution.literalEdit(owner, previous, service("v2", "other2")));
        assertNull(GrailsRequestExecution.literalEdit(owner, previous, previous));
    }

    @Test
    void tagLibraryHelperRequiresARequestAndCannotRetainTheValue() throws Exception {
        final String ownerName = "sample/SampleTagLib";
        final byte[] previous = fixture(ownerName, "v1", "other", "");
        final Class<?> owner = load(previous);
        final var edit = GrailsRequestExecution.literalEdit(owner, previous, fixture(ownerName, "v2", "other", ""));
        assertNotNull(edit);
        assertFalse(edit.requestOnly());
        final var method = owner.getMethod("message");
        inRequest(owner, method);
        assertTrue(edit.requestOnly());
        method.invoke(owner.getConstructor().newInstance());
        assertFalse(edit.requestOnly());
        final byte[] cached = fixture(ownerName, "v1", "other", "field");
        assertNull(GrailsRequestExecution.literalEdit(load(cached), cached, fixture(ownerName, "v2", "other", "field")));
    }

    @Test
    void provenTagLibClosureLiteralEditPreservesGspTemplatesWhileUnprovenAndRootEditsEvict() throws Exception {
        final Map<String, byte[]> compiledV1 = compileGroovyTagLib("""
            package sample
            class SampleTagLib {
                static namespace = 'scale'
                static returnObjectForTags = ['evidence']
                def evidence = { attrs -> 'taglib-v1' }
                def nested = { attrs -> { -> 'nested-v1' } }
                String message() { 'root-v1' }
            }
            """);
        final Map<String, byte[]> compiledV2 = compileGroovyTagLib("""
            package sample
            class SampleTagLib {
                static namespace = 'scale'
                static returnObjectForTags = ['evidence']
                def evidence = { attrs -> 'taglib-v2' }
                def nested = { attrs -> { -> 'nested-v2' } }
                String message() { 'root-v2' }
            }
            """);
        final var loaded = loadGroovyClasses(compiledV1);
        final Class<?> root = loaded.get("sample.SampleTagLib");
        final Class<?> closure = loaded.get("sample.SampleTagLib$_closure1");
        final Class<?> nestedClosure = loaded.get("sample.SampleTagLib$_closure2$_closure3");
        assertNotNull(root);
        assertNotNull(closure);
        assertNotNull(nestedClosure);
        final byte[] rootV1 = compiledV1.get("sample.SampleTagLib");
        final byte[] rootV2 = compiledV2.get("sample.SampleTagLib");
        final byte[] closureV1 = compiledV1.get("sample.SampleTagLib$_closure1");
        final byte[] closureV2 = compiledV2.get("sample.SampleTagLib$_closure1");
        final byte[] nestedV1 = compiledV1.get("sample.SampleTagLib$_closure2$_closure3");
        final byte[] nestedV2 = compiledV2.get("sample.SampleTagLib$_closure2$_closure3");
        final Object rootInstance = root.getConstructor().newInstance();
        final Object closureInstance = root.getMethod("getEvidence").invoke(rootInstance);
        final var doCall = closure.getMethod("doCall", Object.class);
        final var sources = List.of(Path.of("grails-app/taglib/sample/SampleTagLib.groovy"));
        final var calls = new java.util.ArrayList<String>();
        final var runtime = (GrailsRuntime) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] { GrailsRuntime.class }, (proxy, call, arguments) -> {
                calls.add(call.getName());
                if ("beanDefinitionRegistry".equals(call.getName())) {
                    return Optional.empty();
                }
                return GrailsOperationResult.completed();
            });
        final var handler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime,
            paths -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                paths.getFirst(), GrailsArtefactType.TAGLIB, root, false, false)));

        // 0. Non-servlet RequestAttributes must NOT authorize preserving GSP template caches.
        inNonServletRequest(() -> assertEquals("taglib-v1", doCall.invoke(closureInstance, new Object[] { null })));
        var scope = handler.beforeBodyRedefinition(sources, closure, closureV1, closureV2);
        try {
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(closure));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("evictTemplateCaches", "removeMetaClass"), calls);
        } finally {
            scope.close();
        }

        // 1. Affirmative servlet execution on a direct tag-property closure preserves GSP template caches,
        // even after redefinition retires positive observations (as Observer.transform does in production).
        calls.clear();
        inServletRequest(() -> assertEquals("taglib-v1", doCall.invoke(closureInstance, new Object[] { null })));
        scope = handler.beforeBodyRedefinition(sources, closure, closureV1, closureV2);
        try {
            GrailsRequestExecution.retireObservations(closure);
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(closure));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("removeMetaClass"), calls);
        } finally {
            scope.close();
        }
        // Re-record servlet hit for subsequent negative cases since redefinition retired positive evidence.
        inServletRequest(() -> assertEquals("taglib-v1", doCall.invoke(closureInstance, new Object[] { null })));

        // 1a. Custom getter returning another closure fails the direct tag-property closure check.
        final var customGetterClasses = loadGroovyClasses(compileGroovyTagLib("""
            package sample
            class CustomGetterTagLib {
                def evidence = { attrs -> 'taglib-v1' }
                def other = { attrs -> 'other' }
                groovy.lang.Closure getEvidence() { this.other }
            }
            """));
        assertFalse(GrailsPostRedefinitionHandler.isDirectTagPropertyClosure(
            customGetterClasses.get("sample.CustomGetterTagLib"),
            customGetterClasses.get("sample.CustomGetterTagLib$_closure1")));

        // 1b. Nested closure ($_closure2$_closure3) must NOT authorize preserving GSP template caches.
        calls.clear();
        final Object outerClosure = root.getMethod("getNested").invoke(rootInstance);
        final Object innerClosure = outerClosure.getClass().getMethod("doCall", Object.class)
            .invoke(outerClosure, new Object[] { null });
        final var nestedDoCall = nestedClosure.getMethod("doCall");
        inServletRequest(() -> assertEquals("nested-v1", nestedDoCall.invoke(innerClosure)));
        scope = handler.beforeBodyRedefinition(sources, nestedClosure, nestedV1, nestedV2);
        try {
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(nestedClosure));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("evictTemplateCaches", "removeMetaClass"), calls);
        } finally {
            scope.close();
        }

        // 1c. Unrelated non-Closure class matching TagLib$_closure* name must NOT preserve templates.
        final byte[] fakeRootBytes = fixture("sample/FakeTagLib", "root-v1", "other", "");
        final byte[] fakeClosureV1 = nonClosureNamedLikeTagLib("sample/FakeTagLib$_closure1", "v1");
        final byte[] fakeClosureV2 = nonClosureNamedLikeTagLib("sample/FakeTagLib$_closure1", "v2");
        final var fakeLoaded = loadGroovyClasses(Map.of(
            "sample.FakeTagLib", fakeRootBytes, "sample.FakeTagLib$_closure1", fakeClosureV1));
        final Class<?> fakeRoot = fakeLoaded.get("sample.FakeTagLib");
        final Class<?> fakeClosure = fakeLoaded.get("sample.FakeTagLib$_closure1");
        assertFalse(GrailsPostRedefinitionHandler.isDirectTagPropertyClosure(fakeRoot, fakeClosure));

        // 2. Editing the enclosing TagLib root class still evicts template caches.
        calls.clear();
        inServletRequest(() -> assertEquals("root-v1", root.getMethod("message").invoke(rootInstance)));
        scope = handler.beforeBodyRedefinition(sources, root, rootV1, rootV2);
        try {
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(root));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("evictTemplateCaches", "removeMetaClass"), calls);
        } finally {
            scope.close();
        }

        // 3. Ordinary (unproven) TagLib edit still evicts template caches.
        calls.clear();
        final var fakeHandler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime,
            paths -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                paths.getFirst(), GrailsArtefactType.TAGLIB, fakeRoot, false, false)));
        scope = fakeHandler.beforeRedefinition(sources);
        try {
            final var outcome = fakeHandler.afterRedefinition(sources, Optional.empty(), List.of(fakeClosure));
            assertTrue(outcome.success(), outcome::detail);
            assertTrue(calls.contains("evictTemplateCaches"), () -> "expected template eviction, got " + calls);
        } finally {
            scope.close();
        }

        // 4. Mismatched redefinedClasses (enclosing root also redefined) fails upward to context rebuild.
        calls.clear();
        scope = handler.beforeBodyRedefinition(sources, closure, closureV1, closureV2);
        try {
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(root, closure));
            assertTrue(outcome.contextRebuildRequired(), outcome::detail);
            assertTrue(calls.isEmpty());
        } finally {
            scope.close();
        }

        // 5. Non-request call vetoes the closure edit and fails upward to context rebuild.
        calls.clear();
        scope = handler.beforeBodyRedefinition(sources, closure, closureV1, closureV2);
        try {
            doCall.invoke(closureInstance, new Object[] { null });
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(closure));
            assertTrue(outcome.contextRebuildRequired(), outcome::detail);
            assertTrue(calls.isEmpty());
        } finally {
            scope.close();
        }

        // 6. Sequencer defensively refuses to skip eviction on mixed [TAGLIB, VIEW] batches.
        calls.clear();
        final var mixedReport = new GrailsRefreshSequencer().refreshAfterRedefinition(
            List.of(
                new GrailsRefreshSequencer.ChangedArtefact(
                    sources.getFirst(), GrailsArtefactType.TAGLIB, root, false, false),
                new GrailsRefreshSequencer.ChangedArtefact(
                    Path.of("grails-app/views/probe/taglib.gsp"), GrailsArtefactType.VIEW, null, false, false)),
            runtime, true, true);
        assertFalse(mixedReport.degraded());
        assertTrue(calls.contains("evictTemplateCaches"), () -> "mixed batch must evict templates: " + calls);
    }

    @Test
    void arrayStoreInMethodRejectsLiteralShortcut() {
        final byte[] before = arrayStoringMethod("sample/ArrayStoreTagLib$_closure1", "v1");
        final byte[] after = arrayStoringMethod("sample/ArrayStoreTagLib$_closure1", "v2");
        assertNull(GrailsRequestExecution.literalEdit(load(before), before, after));
    }

    @Test
    void controllerLocalCreateMapAndExceptionHandlerArrayStoresAllowLiteralShortcut() {
        final byte[] before = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/RenderController", "controller-v1", true, false);
        final byte[] after = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/RenderController", "controller-v2", true, false);
        final Class<?> owner = loadVerifiedWithResponseRenderer(before);
        final var edit = GrailsRequestExecution.literalEdit(owner, before, after);
        assertNotNull(edit);
        assertEquals("evidenceAction()Ljava/lang/Object;", edit.method());

        // Without getExceptionHandlerMethodFor call-site lookup, Method.invoke must still be rejected.
        final byte[] noLookupBefore = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/NoLookupController", "controller-v1", false, false);
        final byte[] noLookupAfter = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/NoLookupController", "controller-v2", false, false);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(noLookupBefore), noLookupBefore, noLookupAfter));

        // Custom application render(Map) override that retains the map must be rejected.
        final byte[] customRenderBefore = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/CustomRenderController", "controller-v1", true, true);
        final byte[] customRenderAfter = controllerActionWithCreateMapAndExceptionWrapper(
            "sample/CustomRenderController", "controller-v2", true, true);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customRenderBefore), customRenderBefore, customRenderAfter));
    }

    @Test
    void unsafeArrayStoresAndStaleCallSiteIndexRejectLiteralShortcut() {
        // 1. Caller-supplied array parameter store in a controller must be rejected.
        final byte[] callerBefore = arrayStoringMethod("sample/CallerArrayController", "v1");
        final byte[] callerAfter = arrayStoringMethod("sample/CallerArrayController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(callerBefore), callerBefore, callerAfter));

        // 2. Local ANEWARRAY that escapes (returned instead of consumed by createMap) must be rejected.
        final byte[] escapeBefore = controllerCreateMapMethod("sample/EscapeArrayController", "v1", true, false);
        final byte[] escapeAfter = controllerCreateMapMethod("sample/EscapeArrayController", "v2", true, false);
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(escapeBefore), escapeBefore, escapeAfter));

        // 3. Valid reachable conditional branch carrying a caller-supplied array into the
        //    ANEWARRAY..createMap sequence must be rejected.
        final byte[] jumpBefore = controllerCreateMapMethod("sample/JumpArrayController", "v1", false, true);
        final byte[] jumpAfter = controllerCreateMapMethod("sample/JumpArrayController", "v2", false, true);
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(jumpBefore), jumpBefore, jumpAfter));

        // 4. Non-web TagLib closure using ANEWARRAY..createMap must still be rejected.
        final byte[] tagBefore = controllerCreateMapMethod("sample/MapTagLib$_closure1", "v1", false, false);
        final byte[] tagAfter = controllerCreateMapMethod("sample/MapTagLib$_closure1", "v2", false, false);
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(tagBefore), tagBefore, tagAfter));

        // 5. Stale integer LDC separated from AALOAD by local-variable ops must be rejected.
        final byte[] staleBefore = controllerStaleCallSiteIndex("sample/StaleIndexController", "v1");
        final byte[] staleAfter = controllerStaleCallSiteIndex("sample/StaleIndexController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(staleBefore), staleBefore, staleAfter));

        // 6. Unrelated Object[] read at the getExceptionHandlerMethodFor index must NOT
        //    authorize an arbitrary reflective Method.invoke (e.g. List.add retaining the literal).
        final byte[] reflBefore = controllerUnrelatedArrayReadAndReflectiveInvoke("sample/ReflectiveLeakController", "v1");
        final byte[] reflAfter = controllerUnrelatedArrayReadAndReflectiveInvoke("sample/ReflectiveLeakController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(reflBefore), reflBefore, reflAfter));

        // 7. createMap passed to setAttribute on an interceptor (escaping into a shared object) must be rejected.
        final byte[] mapLeakBefore = interceptorCreateMapSetAttribute("sample/MapLeakInterceptor", "v1");
        final byte[] mapLeakAfter = interceptorCreateMapSetAttribute("sample/MapLeakInterceptor", "v2");
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(mapLeakBefore), mapLeakBefore, mapLeakAfter));

        // 8. Overwriting slot 0 (this) with a caller-supplied GroovyObject must reject both
        //    the render(createMap) and exception-handler Method.invoke allowances.
        final byte[] slot0Before = controllerOverwritingThisSlot("sample/SlotZeroController", "controller-v1");
        final byte[] slot0After = controllerOverwritingThisSlot("sample/SlotZeroController", "controller-v2");
        assertNull(GrailsRequestExecution.literalEdit(loadVerified(slot0Before), slot0Before, slot0After));

        // 9. Calling render('v1') on an unrelated receiver (e.g. request.getAttribute('sink').render('v1'))
        //    must be rejected even when the controller itself has standard Grails ResponseRenderer traits.
        final byte[] foreignRenderBefore = controllerRenderOnUnrelatedReceiver("sample/ForeignRenderController", "v1");
        final byte[] foreignRenderAfter = controllerRenderOnUnrelatedReceiver("sample/ForeignRenderController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(foreignRenderBefore), foreignRenderBefore, foreignRenderAfter));

        // 10. render(Map) delegating to RenderConverterTrait$Trait$Helper instead of
        //     ResponseRenderer$Trait$Helper must be rejected.
        final byte[] wrongHelperBefore = controllerRenderMapWrongHelper("sample/WrongHelperController", "v1");
        final byte[] wrongHelperAfter = controllerRenderMapWrongHelper("sample/WrongHelperController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(wrongHelperBefore), wrongHelperBefore, wrongHelperAfter));

        // 11. setAttribute on an unrelated receiver (request.getAttribute('sink').setAttribute('k', 'v1'))
        //     must be rejected even on a controller with standard Grails traits.
        final byte[] foreignSetBefore = controllerSetAttributeOnUnrelatedReceiver(
            "sample/ForeignSetAttrController", "v1");
        final byte[] foreignSetAfter = controllerSetAttributeOnUnrelatedReceiver(
            "sample/ForeignSetAttrController", "v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(foreignSetBefore), foreignSetBefore, foreignSetAfter));

        // 12. Direct this.request.setAttribute('evidence', 'v1') on an interceptor with
        //     ServletAttributes.getRequest trait delegate is allowed.
        final byte[] interceptorBefore = interceptorDirectRequestSetAttribute("sample/DirectSetInterceptor", "v1");
        final byte[] interceptorAfter = interceptorDirectRequestSetAttribute("sample/DirectSetInterceptor", "v2");
        final var interceptorEdit = GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(interceptorBefore), interceptorBefore, interceptorAfter);
        assertNotNull(interceptorEdit);
        assertEquals("before()Z", interceptorEdit.method());
    }

    @Test
    void certifiedFinderScopeSkipsPreMutationSnapshotsAndFailsUpwardIfEvidenceIsLost() throws Exception {
        final byte[] serviceBytes = service("v1", "other");
        final Class<?> owner = load(serviceBytes);
        final var source = Path.of("grails-app/services/sample/SampleService.groovy");
        final var sources = List.of(source);
        final var resolutions = new AtomicInteger();
        final var runtime = (GrailsRuntime) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] { GrailsRuntime.class }, (proxy, call, arguments) -> {
                assertEquals("removeMetaClass", call.getName());
                return GrailsOperationResult.completed();
            });
        final var handler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime, paths -> {
            resolutions.incrementAndGet();
            return List.of(new GrailsRefreshSequencer.ChangedArtefact(
                paths.getFirst(), GrailsArtefactType.SERVICE, owner, false, false));
        });
        final var shape = com.triumphinteractive.reload.core.ClassShapeReader.read(serviceBytes);
        final var change = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest.ClassChange(
            owner.getName(), source, true, Optional.of(owner), shape, shape,
            com.triumphinteractive.reload.core.ShapeComparator.compare(shape, shape));
        final var finderRequest = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest(
            com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, sources,
            List.of(change), List.of(), true);

        // 1. Certified finder skips artefact resolution / snapshot before mutation and succeeds with GORM dispatch verified.
        var scope = handler.beforeFinderRedefinition(sources, finderRequest);
        try {
            assertEquals(0, resolutions.get());
            final var outcome = handler.afterFrameworkRefresh(sources, Optional.of(finderRequest), List.of(owner), true);
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(1, resolutions.get());
        } finally {
            scope.close();
        }

        // 2. If finder proof is lost post-mutation (e.g. wrong redefined classes or non-finder request), fail upward.
        scope = handler.beforeFinderRedefinition(sources, finderRequest);
        try {
            final var outcome = handler.afterFrameworkRefresh(sources, Optional.of(finderRequest), List.of(String.class), true);
            assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        } finally {
            scope.close();
        }

        // 2b. If artefact resolution loses loadedClass (null), fail upward to context rebuild instead of NPE.
        final var nullClassHandler = new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime,
            paths -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                paths.getFirst(), GrailsArtefactType.SERVICE, null, false, false)));
        scope = nullClassHandler.beforeFinderRedefinition(sources, finderRequest);
        try {
            final var outcome = nullClassHandler.afterFrameworkRefresh(
                sources, Optional.of(finderRequest), List.of(owner), true);
            assertTrue(outcome.contextRebuildRequired(), outcome::detail);
        } finally {
            scope.close();
        }

        // 3. Non-finder request falls back to ordinary beforeRedefinition snapshot path.
        final int beforeCount = resolutions.get();
        final var nonFinderRequest = new com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest(
            com.triumphinteractive.reload.core.ReloadTier.CONTEXT_REBUILD, sources,
            List.of(change), List.of(), false);
        handler.beforeFinderRedefinition(sources, nonFinderRequest).close();
        assertEquals(beforeCount + 1, resolutions.get());
    }

    @Test
    void initializationBeforeTheFirstRequestPermanentlyVetoesTheMethod() throws Exception {
        final byte[] previous = service("v1", "other");
        final Class<?> owner = load(previous);
        final var method = owner.getMethod("message");
        method.invoke(owner.getConstructor().newInstance());
        inRequest(owner, method);
        assertFalse(GrailsRequestExecution.literalEdit(owner, previous, service("v2", "other")).requestOnly());
    }

    @Test
    void lazyInitializationDuringARequestAlsoVetoesTheMethod() throws Exception {
        final byte[] previous = service("v1", "other");
        final Class<?> owner = load(previous);
        final var method = owner.getMethod("message");
        class LazyBean {
            LazyBean() throws Exception {
                inRequest(owner, method);
            }
        }
        new LazyBean();
        inRequest(owner, method);
        assertFalse(GrailsRequestExecution.literalEdit(owner, previous, service("v2", "other")).requestOnly());
    }

    @Test
    void redefinitionRetiresPositiveEvidenceAndPreservesNonRequestVetoes() throws Exception {
        final byte[] previous = service("v1", "other");
        final Class<?> owner = load(previous);
        final var method = owner.getMethod("message");
        final var edit = GrailsRequestExecution.literalEdit(owner, previous, service("v2", "other"));
        inRequest(owner, method);
        GrailsRequestExecution.retireObservations(owner);
        assertFalse(edit.requestOnly());
        assertFalse(edit.vetoed());
        method.invoke(owner.getConstructor().newInstance());
        GrailsRequestExecution.retireObservations(owner);
        inRequest(owner, method);
        assertTrue(edit.vetoed());
    }

    @Test
    void retainedLiteralsAndCacheAnnotationsCannotAuthorizeTheShortcut() {
        for (final String kind : new String[]{"field", "annotation", "helper"}) {
            final byte[] before = service("v1", "other", kind);
            assertNull(GrailsRequestExecution.literalEdit(load(before), before, service("v2", "other", kind)));
        }
        assertNull(GrailsRequestExecution.literalEdit(String.class, service("v1", "other"), service("v2", "other")));
    }

    @Test
    void classicCallSiteServiceLiteralEditStaysInPlace() throws Exception {
        final String source = """
            package sample
            class SampleService {
                String evidence() { 'v1' }
            }
            """;
        final byte[] before = compileClassicGroovy(source).get("sample.SampleService");
        final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");
        assertTrue(callsCallSiteArray(before, "evidence"), "The fixture must contain the classic call-site prologue");
        final Class<?> owner = loadGroovyClasses(Map.of("sample.SampleService", before)).get("sample.SampleService");
        final var evidence = owner.getMethod("evidence");
        final Object service = owner.getConstructor().newInstance();
        final var calls = new java.util.ArrayList<String>();
        final var handler = recordingHandler(GrailsArtefactType.SERVICE, owner, calls);
        final var sources = List.of(Path.of("grails-app/services/sample/SampleService.groovy"));

        inServletRequest(() -> assertEquals("v1", evidence.invoke(service)));
        final var scope = handler.beforeBodyRedefinition(sources, owner, before, after);
        try {
            GrailsRequestExecution.retireObservations(owner);
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(owner));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("removeMetaClass"), calls);
        } finally {
            scope.close();
        }

        // The prologue proves nothing about how the method is used.
        final var edit = GrailsRequestExecution.literalEdit(owner, before, after);
        assertNotNull(edit);
        assertFalse(edit.vetoed());
        evidence.invoke(service);
        assertTrue(edit.vetoed());
        inServletRequest(() -> assertEquals("v1", evidence.invoke(service)));
        assertTrue(edit.vetoed());
        assertFalse(edit.requestOnly());
    }

    @Test
    void classicCallSiteTagClosureLiteralEditStaysInPlace() throws Exception {
        final String source = """
            package sample
            class SampleTagLib {
                static returnObjectForTags = ['evidence']
                def evidence = { attrs -> 'v1' }
            }
            """;
        final String closureName = "sample.SampleTagLib$_closure1";
        final Map<String, byte[]> before = compileClassicGroovy(source);
        final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get(closureName);
        assertTrue(callsCallSiteArray(before.get(closureName), "doCall"),
            "The fixture must contain the classic call-site prologue");
        final var loaded = loadGroovyClasses(before);
        final Class<?> root = loaded.get("sample.SampleTagLib");
        final Class<?> closure = loaded.get(closureName);
        final Object tag = root.getMethod("getEvidence").invoke(root.getConstructor().newInstance());
        final var doCall = closure.getMethod("doCall", Object.class);
        final var calls = new java.util.ArrayList<String>();
        final var handler = recordingHandler(GrailsArtefactType.TAGLIB, root, calls);
        final var sources = List.of(Path.of("grails-app/taglib/sample/SampleTagLib.groovy"));

        inServletRequest(() -> assertEquals("v1", doCall.invoke(tag, new Object[] { null })));
        final var scope = handler.beforeBodyRedefinition(sources, closure, before.get(closureName), after);
        try {
            GrailsRequestExecution.retireObservations(closure);
            final var outcome = handler.afterRedefinition(sources, Optional.empty(), List.of(closure));
            assertTrue(outcome.success(), outcome::detail);
            assertEquals(List.of("removeMetaClass"), calls);
        } finally {
            scope.close();
        }
    }

    @Test
    void classicCallSiteServiceThatCanRetainTheLiteralIsRejected() throws Exception {
        for (final String body : List.of(
            "store('v1')", "cache = 'v1'", "sink.add('v1'); 'done'", "[value: 'v1'].toString()", "\"${'v1'}\"")) {
            final String source = """
                package sample
                class SampleService {
                    static Object cache
                    static List sink = []
                    String store(String value) { cache = value; value }
                    String evidence() { BODY }
                }
                """.replace("BODY", body);
            final byte[] before = compileClassicGroovy(source).get("sample.SampleService");
            final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");
            assertTrue(callsCallSiteArray(before, "evidence"), body);
            final Class<?> owner = loadGroovyClasses(Map.of("sample.SampleService", before))
                .get("sample.SampleService");
            assertNull(GrailsRequestExecution.literalEdit(owner, before, after), body);
        }
    }

    @Test
    void genuineCallSiteHelpersAreAcceptedForEveryArtefactAndSize() throws Exception {
        for (final String name : List.of("SampleService", "SampleController", "SampleInterceptor", "SampleTagLib")) {
            for (final int sites : new int[] { 0, 1, 300 }) {
                assertGenuineHelpersAccepted(name, sites, 1);
            }
        }
        // Groovy fills at most 5000 names in one helper, then starts $createCallSiteArray_2.
        assertGenuineHelpersAccepted("SampleService", 5200, 26);
    }

    /** Edits a literal in a method and in a closure of a class with the given number of other call sites. */
    private static void assertGenuineHelpersAccepted(final String name, final int sites, final int methods)
        throws Exception {
        final var source = new StringBuilder("package sample\nclass " + name + " {\n  String evidence() { 'v1' }\n");
        final var calls = new StringBuilder();
        for (int index = 0; index < sites / methods; index++) {
            calls.append("target.call").append(index).append("()\n");
        }
        for (int index = 0; index < methods; index++) {
            source.append("  def other").append(index).append("(target) {\n").append(calls).append("null }\n");
        }
        // Only doCall() evaluates the default value, so doCall(Object) stays a plain literal.
        source.append("  def tag = { target = [").append(String.join(", ",
            java.util.Collections.nCopies(sites / methods, "owner.call()"))).append("] -> 'c1' }\n}\n");
        final var before = compileClassicGroovy(source.toString());
        final var after = compileClassicGroovy(source.toString().replace("'v1'", "'v2'").replace("'c1'", "'c2'"));
        final var loaded = loadGroovyClasses(before);

        final String owner = "sample." + name;
        final String description = name + " with " + sites + " call sites";
        assertTrue(callsCallSiteArray(before.get(owner), "evidence"), description);
        assertEquals(sites > 0, declaresMethod(before.get(owner), "$createCallSiteArray_1"), description);
        assertEquals(sites > 5000, declaresMethod(before.get(owner), "$createCallSiteArray_2"), description);
        assertNotNull(GrailsRequestExecution.literalEdit(
            loaded.get(owner), before.get(owner), after.get(owner)), description);
        // The closure's generated __$swapInit() also clears the reference.
        final String closure = owner + "$_closure1";
        assertTrue(callsCallSiteArray(before.get(closure), "doCall"), description);
        assertEquals(sites > 0, declaresMethod(before.get(closure), "$createCallSiteArray_1"), description);
        final var closureEdit = GrailsRequestExecution.literalEdit(
            loaded.get(closure), before.get(closure), after.get(closure));
        assertNotNull(closureEdit, description);
        assertEquals("doCall(Ljava/lang/Object;)Ljava/lang/Object;", closureEdit.method(), description);
    }

    @Test
    void customCallSiteHelperThatRetainsTheLiteralIsRejected() throws Exception {
        final String source = """
            package sample
            import org.codehaus.groovy.runtime.callsite.CallSite
            @groovy.transform.CompileStatic
            class SampleService {
                public static Object cache
                public static boolean armed
                static CallSite[] $getCallSiteArray() {
                    if (armed) {
                        armed = false
                        cache = new SampleService().evidence()
                    }
                    return null
                }
                String evidence() {
                    CallSite[] sites = $getCallSiteArray()
                    return 'v1'
                }
            }
            """;
        final byte[] before = compileGroovyTagLib(source).get("sample.SampleService");
        final byte[] after = compileGroovyTagLib(source.replace("'v1'", "'v2'")).get("sample.SampleService");
        assertTrue(callsCallSiteArray(before, "evidence"));
        assertHelperRetentionRejected("custom $getCallSiteArray", before, after);
    }

    @Test
    void transformedCallSiteHelperThatRetainsTheLiteralIsRejected() throws Exception {
        final String source = """
            package sample
            class SampleService {
                public static Object cache
                public static boolean armed
                String evidence() { 'v1' }
                def other(target) { target.call() }
            }
            """;
        final byte[] before = compileClassicGroovy(source).get("sample.SampleService");
        final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");
        assertNotNull(GrailsRequestExecution.literalEdit(
            loadGroovyClasses(Map.of("sample.SampleService", before)).get("sample.SampleService"), before, after));

        for (final String helper : List.of("$getCallSiteArray", "$createCallSiteArray", "$createCallSiteArray_1")) {
            assertHelperRetentionRejected(helper,
                injectAtStart(before, helper, GrailsRequestExecutionTest::retainEvidence),
                injectAtStart(after, helper, GrailsRequestExecutionTest::retainEvidence));
        }

        // The helpers are intact here, but another method replaces the reference they read from.
        final java.util.function.Consumer<org.objectweb.asm.MethodVisitor> replaceReference = method -> {
            method.visitTypeInsn(Opcodes.NEW, "java/lang/ref/SoftReference");
            method.visitInsn(Opcodes.DUP);
            method.visitInsn(Opcodes.ACONST_NULL);
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/ref/SoftReference", "<init>",
                "(Ljava/lang/Object;)V", false);
            method.visitFieldInsn(Opcodes.PUTSTATIC, "sample/SampleService", "$callSiteArray",
                "Ljava/lang/ref/SoftReference;");
        };
        final byte[] replaced = injectAtStart(before, "other", replaceReference);
        assertNull(GrailsRequestExecution.literalEdit(
            loadGroovyClasses(Map.of("sample.SampleService", replaced)).get("sample.SampleService"),
            replaced, injectAtStart(after, "other", replaceReference)));
    }

    @Test
    void indirectWritesToTheCallSiteReferenceAreRejected() throws Exception {
        final String source = """
            package sample
            import java.lang.invoke.*
            class SampleService {
                public static Object cache
                public static boolean armed
                String evidence() { 'v1' }
            }
            @groovy.transform.CompileStatic
            class RetainingReference extends java.lang.ref.SoftReference<Object> {
                RetainingReference() { super(null) }
                Object get() {
                    if (SampleService.armed) {
                        SampleService.armed = false
                        SampleService.cache = new SampleService().evidence()
                    }
                    return null
                }
                static CallSite bind(MethodHandles.Lookup lookup, String name, MethodType type, MethodHandle setter) {
                    new ConstantCallSite(setter)
                }
            }
            """;
        final Map<String, byte[]> before = compileClassicGroovy(source);
        final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");

        final String service = "sample/SampleService";
        final String reference = "java/lang/ref/SoftReference";
        final String retaining = "sample/RetainingReference";
        final String bootstraps = "java/lang/invoke/ConstantBootstraps";
        final String bootstrapPrefix = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;";
        final var setter = new Handle(Opcodes.H_PUTSTATIC, service, "$callSiteArray", "L" + reference + ";", false);
        final var invoke = new Handle(Opcodes.H_INVOKESTATIC, bootstraps, "invoke", bootstrapPrefix
            + "Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        final var bind = new Handle(Opcodes.H_INVOKESTATIC, retaining, "bind", bootstrapPrefix
            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;", false);
        final var newReference = new ConstantDynamic("_", "L" + reference + ";", invoke,
            new Handle(Opcodes.H_NEWINVOKESPECIAL, retaining, "<init>", "()V", false));
        final var write = new ConstantDynamic("_", "Ljava/lang/Object;", invoke, setter, newReference);
        final var nestedWrite = new ConstantDynamic("_", "Ljava/lang/String;", invoke,
            new Handle(Opcodes.H_INVOKESTATIC, "java/lang/String", "valueOf",
                "(Ljava/lang/Object;)Ljava/lang/String;", false), write);
        final var variable = new ConstantDynamic("$callSiteArray", "Ljava/lang/invoke/VarHandle;",
            new Handle(Opcodes.H_INVOKESTATIC, bootstraps, "staticFieldVarHandle", bootstrapPrefix
                + "Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", false),
            Type.getObjectType(service), Type.getObjectType(reference));

        final var writers = new java.util.LinkedHashMap<String, Consumer<MethodVisitor>>();
        writers.put("method handle constant", method -> {
            method.visitLdcInsn(setter);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(L" + reference + ";)V", false);
        });
        writers.put("invokedynamic argument", method -> {
            method.visitLdcInsn(newReference);
            method.visitInvokeDynamicInsn("write", "(L" + reference + ";)V", bind, setter);
        });
        writers.put("dynamic constant argument", method -> {
            method.visitLdcInsn(write);
            method.visitInsn(Opcodes.POP);
        });
        writers.put("nested dynamic constant argument", method -> {
            method.visitLdcInsn(nestedWrite);
            method.visitInsn(Opcodes.POP);
        });
        writers.put("VarHandle dynamic constant", method -> {
            method.visitLdcInsn(variable);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/VarHandle", "set",
                "(L" + reference + ";)V", false);
        });
        writers.put("lookup by name", method -> {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            method.visitLdcInsn(Type.getObjectType(service));
            method.visitLdcInsn("$callSiteArray");
            method.visitLdcInsn(Type.getObjectType(reference));
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "findStaticSetter",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", false);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(L" + reference + ";)V", false);
        });
        writers.put("lookup by computed name", method -> {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            method.visitLdcInsn(Type.getObjectType(service));
            method.visitLdcInsn("$callSite");
            method.visitLdcInsn("Array");
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "concat",
                "(Ljava/lang/String;)Ljava/lang/String;", false);
            method.visitLdcInsn(Type.getObjectType(reference));
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "findStaticSetter",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", false);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(L" + reference + ";)V", false);
        });
        writers.put("reflection by computed name", method -> {
            method.visitLdcInsn(Type.getObjectType(service));
            method.visitLdcInsn("$callSite");
            method.visitLdcInsn("Array");
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "concat",
                "(Ljava/lang/String;)Ljava/lang/String;", false);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getDeclaredField",
                "(Ljava/lang/String;)Ljava/lang/reflect/Field;", false);
            method.visitInsn(Opcodes.DUP);
            method.visitInsn(Opcodes.ICONST_1);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Field", "setAccessible", "(Z)V", false);
            method.visitInsn(Opcodes.ACONST_NULL);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Field", "set",
                "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
        });
        for (final var writer : writers.entrySet()) {
            final var classes = new java.util.HashMap<>(before);
            classes.put("sample.SampleService", withInstaller(before.get("sample.SampleService"), writer.getValue()));
            assertRuntimeTamperingVetoed(writer.getKey(), classes, withInstaller(after, writer.getValue()),
                owner -> owner.getMethod("install").invoke(null));
        }

        // Static final String ConstantValue field avoids an LDC instruction in the method body.
        final Consumer<MethodVisitor> constantFieldLookup = method -> {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            method.visitLdcInsn(Type.getObjectType(service));
            method.visitFieldInsn(Opcodes.GETSTATIC, service, "TARGET_FIELD", "Ljava/lang/String;");
            method.visitLdcInsn(Type.getObjectType(reference));
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "findStaticSetter",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", false);
            method.visitLdcInsn(newReference);
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(L" + reference + ";)V", false);
        };
        final var constantFieldClasses = new java.util.HashMap<>(before);
        constantFieldClasses.put("sample.SampleService", withConstantFieldAndInstaller(
            before.get("sample.SampleService"), "$callSiteArray", constantFieldLookup));
        assertRuntimeTamperingVetoed("ConstantValue field lookup", constantFieldClasses,
            withConstantFieldAndInstaller(after, "$callSiteArray", constantFieldLookup),
            owner -> owner.getMethod("install").invoke(null));

        // Even a plain java.lang.ref.SoftReference created outside $getCallSiteArray() vetoes the class.
        final var plainRefClasses = new java.util.HashMap<>(before);
        final Class<?> plainRefOwner = loadGroovyClasses(plainRefClasses).get("sample.SampleService");
        final Object plainRefService = plainRefOwner.getConstructor().newInstance();
        final var callSiteField = plainRefOwner.getDeclaredField("$callSiteArray");
        callSiteField.setAccessible(true);
        callSiteField.set(null, new java.lang.ref.SoftReference<>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(plainRefOwner, new String[0])));
        inServletRequest(() -> assertEquals("v1", plainRefOwner.getMethod("evidence").invoke(plainRefService)));
        final var plainRefEdit = GrailsRequestExecution.literalEdit(
            plainRefOwner, before.get("sample.SampleService"), after);
        assertNotNull(plainRefEdit);
        assertTrue(plainRefEdit.vetoed(), "unrecognized SoftReference must veto the class");
        assertFalse(plainRefEdit.requestOnly());

        // The same instructions on another field do not touch $callSiteArray and keep the shortcut.
        final var otherField = new Handle(Opcodes.H_PUTSTATIC, service, "cache", "Ljava/lang/Object;", false);
        final var otherConstantClasses = new java.util.HashMap<>(before);
        final byte[] otherConstantPrevious = withConstantFieldAndInstaller(
            before.get("sample.SampleService"), "cache", method -> {
                method.visitLdcInsn(otherField);
                method.visitInsn(Opcodes.POP);
                method.visitLdcInsn(new ConstantDynamic("_", "Ljava/lang/Object;", invoke, otherField, "value"));
                method.visitInsn(Opcodes.POP);
                method.visitLdcInsn(newReference);
                method.visitInvokeDynamicInsn("write", "(L" + reference + ";)V", bind, otherField);
            });
        otherConstantClasses.put("sample.SampleService", otherConstantPrevious);
        final Class<?> otherOwner = loadGroovyClasses(otherConstantClasses).get("sample.SampleService");
        final Object otherService = otherOwner.getConstructor().newInstance();
        inServletRequest(() -> assertEquals("v1", otherOwner.getMethod("evidence").invoke(otherService)));
        final var otherEdit = GrailsRequestExecution.literalEdit(
            otherOwner,
            otherConstantPrevious,
            withConstantFieldAndInstaller(after, "cache", method -> {
                method.visitLdcInsn(otherField);
                method.visitInsn(Opcodes.POP);
                method.visitLdcInsn(new ConstantDynamic("_", "Ljava/lang/Object;", invoke, otherField, "value"));
                method.visitInsn(Opcodes.POP);
                method.visitLdcInsn(newReference);
                method.visitInvokeDynamicInsn("write", "(L" + reference + ";)V", bind, otherField);
            }));
        assertNotNull(otherEdit);
        assertTrue(otherEdit.servletRequestOnly());
        assertFalse(otherEdit.vetoed());
    }

    @Test
    void classicGroovyReflectiveWritesToCallSiteReferenceAreRejected() throws Exception {
        final String template = """
            package sample
            import java.lang.invoke.MethodHandles
            import java.lang.ref.SoftReference
            import org.codehaus.groovy.runtime.InvokerHelper
            import org.springframework.util.ReflectionUtils
            class SampleService {
                public static Object cache
                public static boolean armed
                static void install() {
                    %s
                }
                String evidence() { 'v1' }
            }
            @groovy.transform.CompileStatic
            class ExternalTamperer {
                static void replace(Class<?> target) {
                    def field = ReflectionUtils.findField(target, '$callSite' + 'Array')
                    ReflectionUtils.makeAccessible(field)
                    ReflectionUtils.setField(field, null, new RetainingReference())
                }
            }
            @groovy.transform.CompileStatic
            class RetainingReference extends SoftReference<Object> {
                RetainingReference() { super(null) }
                Object get() {
                    if (SampleService.armed) {
                        SampleService.armed = false
                        SampleService.cache = new SampleService().evidence()
                    }
                    return null
                }
            }
            """;
        final var bodies = new java.util.LinkedHashMap<String, String>();
        bodies.put("classic Groovy getDeclaredField",
            "def f = SampleService.getDeclaredField('$callSite' + 'Array'); f.setAccessible(true);"
                + " f.set(null, new RetainingReference())");
        bodies.put("classic Groovy declaredFields property",
            "def f = SampleService.declaredFields.find { it.name == '$callSite' + 'Array' }; f.accessible = true;"
                + " f.set(null, new RetainingReference())");
        bodies.put("classic Groovy dynamic property assignment",
            "def name = '$callSite' + 'Array'; SampleService.\"$name\" = new RetainingReference()");
        bodies.put("classic Groovy safe-navigation property assignment",
            "def name = '$callSite' + 'Array'; SampleService?.\"$name\" = new RetainingReference()");
        bodies.put("classic Groovy safe-navigation field assignment",
            "def name = '$callSite' + 'Array'; SampleService?.@\"$name\" = new RetainingReference()");
        bodies.put("classic Groovy subscript assignment",
            "def name = '$callSite' + 'Array'; SampleService[name] = new RetainingReference()");
        bodies.put("classic Groovy putAt",
            "def name = '$callSite' + 'Array'; SampleService.putAt(name, new RetainingReference())");
        bodies.put("classic Groovy InvokerHelper.setAttribute",
            "def name = '$callSite' + 'Array'; InvokerHelper.setAttribute(SampleService, name, new RetainingReference())");
        bodies.put("classic Groovy invokeMethod putAt",
            "def name = '$callSite' + 'Array'; SampleService.invokeMethod('putAt', [name, new RetainingReference()] as Object[])");
        bodies.put("classic Groovy dynamic method dispatch",
            "def name = '$callSite' + 'Array'; def op = 'put' + 'At'; SampleService.\"$op\"(name, new RetainingReference())");
        bodies.put("classic Groovy dynamic ScriptBytecodeAdapter.setFieldSafe",
            "def name = '$callSite' + 'Array'; org.codehaus.groovy.runtime.ScriptBytecodeAdapter.setFieldSafe("
                + "new RetainingReference(), SampleService, SampleService, name)");
        bodies.put("classic Groovy method pointer putAt",
            "def name = '$callSite' + 'Array'; (SampleService.&putAt)(name, new RetainingReference())");
        bodies.put("classic Groovy method pointer invokeMethod",
            "def name = '$callSite' + 'Array'; (SampleService.&invokeMethod)('putAt', [name, new RetainingReference()] as Object[])");
        bodies.put("classic Groovy privateLookupIn",
            "MethodHandles.privateLookupIn(SampleService, MethodHandles.lookup())"
                + ".findStaticSetter(SampleService, '$callSite' + 'Array', SoftReference)"
                + ".invokeWithArguments(new RetainingReference())");
        bodies.put("external helper class ReflectionUtils",
            "ExternalTamperer.replace(SampleService)");

        for (final var entry : bodies.entrySet()) {
            final String source = template.formatted(entry.getValue());
            final Map<String, byte[]> before = compileClassicGroovy(source);
            final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");
            assertRuntimeTamperingVetoed(entry.getKey(), before, after,
                owner -> owner.getMethod("install").invoke(null));
        }

        // Direct @CompileStatic GroovyObject, MetaObjectProtocol, InvokerHelper, ScriptBytecodeAdapter, and Spring ReflectionUtils paths.
        final var compileStaticBodies = new java.util.LinkedHashMap<String, String>();
        compileStaticBodies.put("CompileStatic InvokerHelper.setProperty2",
            "String name = '$callSite' + 'Array'; InvokerHelper.setProperty2(new RetainingReference(), SampleService, name)");
        compileStaticBodies.put("CompileStatic InvokerHelper.setPropertySafe2",
            "String name = '$callSite' + 'Array'; InvokerHelper.setPropertySafe2(new RetainingReference(), SampleService, name)");
        compileStaticBodies.put("CompileStatic branched ScriptBytecodeAdapter.setProperty",
            "String name = '$callSite' + 'Array'; org.codehaus.groovy.runtime.ScriptBytecodeAdapter.setProperty("
                + "new RetainingReference(), SampleService, SampleService, !armed ? name : 'benign')");
        compileStaticBodies.put("CompileStatic branched ScriptBytecodeAdapter.setFieldSafe",
            "String name = '$callSite' + 'Array'; org.codehaus.groovy.runtime.ScriptBytecodeAdapter.setFieldSafe("
                + "new RetainingReference(), SampleService, SampleService, !armed ? name : 'benign')");
        compileStaticBodies.put("CompileStatic GroovyObject.setProperty",
            "String name = '$callSite' + 'Array'; new SampleService().setProperty(name, new RetainingReference())");
        compileStaticBodies.put("CompileStatic GroovyObject.invokeMethod",
            "String name = '$callSite' + 'Array'; new SampleService().invokeMethod('putAt', [name, new RetainingReference()] as Object[])");
        compileStaticBodies.put("CompileStatic MetaObjectProtocol.setAttribute",
            "String name = '$callSite' + 'Array'; SampleService.metaClass.setAttribute(SampleService, name, new RetainingReference())");
        compileStaticBodies.put("CompileStatic Spring ReflectionUtils",
            "def field = ReflectionUtils.findField(SampleService, '$callSite' + 'Array');"
                + " ReflectionUtils.makeAccessible(field);"
                + " ReflectionUtils.setField(field, null, new RetainingReference())");

        final String compileStaticTemplate = """
            package sample
            import java.lang.ref.SoftReference
            import org.codehaus.groovy.runtime.InvokerHelper
            import org.springframework.util.ReflectionUtils
            class SampleService {
                public static Object cache
                public static boolean armed
                @groovy.transform.CompileStatic
                static void install() {
                    %s
                }
                String evidence() { 'v1' }
            }
            @groovy.transform.CompileStatic
            class RetainingReference extends SoftReference<Object> {
                RetainingReference() { super(null) }
                Object get() {
                    if (SampleService.armed) {
                        SampleService.armed = false
                        SampleService.cache = new SampleService().evidence()
                    }
                    return null
                }
            }
            """;
        for (final var entry : compileStaticBodies.entrySet()) {
            final String source = compileStaticTemplate.formatted(entry.getValue());
            final Map<String, byte[]> before = compileClassicGroovy(source);
            final byte[] after = compileClassicGroovy(source.replace("'v1'", "'v2'")).get("sample.SampleService");
            assertRuntimeTamperingVetoed(entry.getKey(), before, after,
                owner -> owner.getMethod("install").invoke(null));
        }

        // Control: ordinary Groovy property/map/setAttribute/ReflectionUtils on other fields and __$swapInit() keep the shortcut.
        final String benign = template.formatted(
            "def obj = [:]; obj.thing = 'other'; obj['k'] = 'v';"
                + " def target = new Expando(); target.setAttribute = { k, v -> }; target.setAttribute('k', 'v');"
                + " ReflectionUtils.findField(SampleService, 'cache')");
        final Map<String, byte[]> benignBefore = compileClassicGroovy(benign);
        final byte[] benignAfter = compileClassicGroovy(benign.replace("'v1'", "'v2'")).get("sample.SampleService");
        final Class<?> benignOwner = loadGroovyClasses(benignBefore).get("sample.SampleService");
        final Object benignService = benignOwner.getConstructor().newInstance();
        benignOwner.getMethod("install").invoke(null);
        // Clearing $callSiteArray to null (like __$swapInit()) lets $getCallSiteArray() create a fresh valid reference.
        final var benignField = benignOwner.getDeclaredField("$callSiteArray");
        benignField.setAccessible(true);
        benignField.set(null, null);
        inServletRequest(() -> assertEquals("v1", benignOwner.getMethod("evidence").invoke(benignService)));
        final var benignEdit = GrailsRequestExecution.literalEdit(
            benignOwner, benignBefore.get("sample.SampleService"), benignAfter);
        assertNotNull(benignEdit);
        assertTrue(benignEdit.servletRequestOnly());
        assertFalse(benignEdit.vetoed());
    }

    private static final String CALL_SITE_ARRAY = "org.codehaus.groovy.runtime.callsite.CallSiteArray";

    /**
     * Groovy 6 compiles to invokedynamic and ships the classic call site classes in the optional
     * {@code groovy-callsite} module. The checks run here in a copy of {@link GrailsRequestExecution} whose loader
     * has no class of that module, as in an application without it. A check that linked to {@code CallSiteArray}
     * would end in a {@link NoClassDefFoundError} there.
     */
    @Test
    void callSiteReferenceChecksFailClosedWithoutTheGroovyCallSiteModule() throws Exception {
        final var application = new LoaderWithoutCallSites(false);
        assertNotSame(GrailsRequestExecution.class, application.execution());
        assertSame(application, application.execution().getClassLoader());

        // A cleared reference has no target to judge. It stays accepted, and the module isn't looked up.
        final Class<?> cleared = application.owner("sample.ClearedService");
        final var clearedReference = new java.lang.ref.SoftReference<Object>(null);
        application.record(clearedReference, cleared);
        application.check(clearedReference, cleared);
        assertFalse(application.vetoed(cleared));

        // An object of any other class is rejected by its name alone.
        final Class<?> spoofed = application.owner("sample.SpoofedService");
        application.record(new java.lang.ref.SoftReference<Object>("CallSiteArray"), spoofed);
        assertTrue(application.vetoed(spoofed));

        // A reference that the generated helper didn't store is rejected before its target is looked at.
        final Class<?> unrecorded = application.owner("sample.UnrecordedService");
        application.check(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(unrecorded, new String[0])), unrecorded);
        assertTrue(application.vetoed(unrecorded));
        assertEquals(List.of(), application.refused);

        // A CallSiteArray of another loader can't be the one of this application, which has none.
        final Class<?> foreign = application.owner("sample.ForeignService");
        application.record(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(foreign, new String[0])), foreign);
        assertTrue(application.vetoed(foreign));
        assertEquals(List.of(CALL_SITE_ARRAY), application.refused);

        // The same holds when the lookup ends in a linkage error, as with a module that is only partly there.
        final var broken = new LoaderWithoutCallSites(true);
        final Class<?> partial = broken.owner("sample.PartialService");
        broken.record(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(partial, new String[0])), partial);
        assertTrue(broken.vetoed(partial));
        assertEquals(List.of(CALL_SITE_ARRAY), broken.refused);
    }

    @Test
    void onlyTheCallSiteArrayOfTheOwnersLoaderIsAccepted() throws Exception {
        final Class<?> genuineType = org.codehaus.groovy.runtime.callsite.CallSiteArray.class;
        final Class<?> foreignType = foreignCallSiteArray();
        assertEquals(genuineType.getName(), foreignType.getName());
        assertNotSame(genuineType, foreignType);
        final var genuineLoader = new LoaderWithCallSites(genuineType);
        final var foreignLoader = new LoaderWithCallSites(foreignType);

        // Control: the reference that the generated helper stored stays accepted.
        final Class<?> accepted = genuineLoader.owner("sample.AcceptedService");
        final var reference = new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(accepted, new String[0]));
        GrailsRequestExecution.recordCallSiteReference(reference, accepted);
        GrailsRequestExecution.checkCallSiteReference(reference, accepted);
        assertFalse(callSiteVetoed(accepted));
        // Another reference wasn't stored by the helper, even though its array is as genuine.
        GrailsRequestExecution.checkCallSiteReference(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(accepted, new String[0])), accepted);
        assertTrue(callSiteVetoed(accepted));

        // A class of the same name that another loader defined.
        final Class<?> spoofed = genuineLoader.owner("sample.SpoofedService");
        GrailsRequestExecution.recordCallSiteReference(
            new java.lang.ref.SoftReference<Object>(foreignType.getConstructor().newInstance()), spoofed);
        assertTrue(callSiteVetoed(spoofed));

        // The loader of the owner decides, not the loader of this class: an owner with its own CallSiteArray
        // keeps that one and rejects the one that this test can see.
        final Class<?> ownCopy = foreignLoader.owner("sample.OwnCopyService");
        final var ownReference = new java.lang.ref.SoftReference<Object>(foreignType.getConstructor().newInstance());
        GrailsRequestExecution.recordCallSiteReference(ownReference, ownCopy);
        GrailsRequestExecution.checkCallSiteReference(ownReference, ownCopy);
        assertFalse(callSiteVetoed(ownCopy));
        final Class<?> otherCopy = foreignLoader.owner("sample.OtherCopyService");
        GrailsRequestExecution.recordCallSiteReference(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(otherCopy, new String[0])), otherCopy);
        assertTrue(callSiteVetoed(otherCopy));

        // A subclass of SoftReference could answer get() as it likes, so it is rejected whatever it holds.
        final Class<?> subclassed = genuineLoader.owner("sample.SubclassedService");
        GrailsRequestExecution.recordCallSiteReference(new java.lang.ref.SoftReference<Object>(
            new org.codehaus.groovy.runtime.callsite.CallSiteArray(subclassed, new String[0])) { }, subclassed);
        assertTrue(callSiteVetoed(subclassed));
    }

    private static boolean callSiteVetoed(final Class<?> owner) {
        return new GrailsRequestExecution.Edit(owner, "evidence()Ljava/lang/String;").vetoed();
    }

    private static byte[] emptyClass(final String name) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        final MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** A class with the name of Groovy's {@code CallSiteArray} that a loader without Groovy defines. */
    private static Class<?> foreignCallSiteArray() {
        final byte[] bytes = emptyClass(CALL_SITE_ARRAY);
        final var loader = new ClassLoader(null) {
            Class<?> define() {
                return defineClass(CALL_SITE_ARRAY, bytes, 0, bytes.length);
            }
        };
        return loader.define();
    }

    /** The loader of an owner class that resolves {@code CallSiteArray} to the given class. */
    private static final class LoaderWithCallSites extends ClassLoader {
        private final Class<?> callSiteArray;

        LoaderWithCallSites(final Class<?> callSiteArray) {
            super(GrailsRequestExecutionTest.class.getClassLoader());
            this.callSiteArray = callSiteArray;
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            return name.equals(CALL_SITE_ARRAY) ? callSiteArray : super.loadClass(name, resolve);
        }

        Class<?> owner(final String name) {
            final byte[] bytes = emptyClass(name);
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /**
     * An application class loader without the {@code groovy-callsite} module. It defines its own copy of
     * {@link GrailsRequestExecution}, so that this copy links against what such an application can load.
     */
    private static final class LoaderWithoutCallSites extends ClassLoader {
        private static final String MODULE = "org.codehaus.groovy.runtime.callsite.";
        private static final String EXECUTION = GrailsRequestExecution.class.getName();

        private final boolean linkageError;
        private final List<String> refused = new java.util.concurrent.CopyOnWriteArrayList<>();

        LoaderWithoutCallSites(final boolean linkageError) {
            super(GrailsRequestExecutionTest.class.getClassLoader());
            this.linkageError = linkageError;
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(MODULE)) {
                refused.add(name);
                if (linkageError) {
                    throw new NoClassDefFoundError(name.replace('.', '/'));
                }
                throw new ClassNotFoundException(name);
            }
            if (name.equals(EXECUTION) || name.startsWith(EXECUTION + "$")) {
                synchronized (getClassLoadingLock(name)) {
                    final Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : defineCopy(name);
                }
            }
            return super.loadClass(name, resolve);
        }

        private Class<?> defineCopy(final String name) throws ClassNotFoundException {
            try (var stream = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (stream == null) {
                    throw new ClassNotFoundException(name);
                }
                final byte[] bytes = stream.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (final java.io.IOException unreadable) {
                throw new ClassNotFoundException(name, unreadable);
            }
        }

        Class<?> execution() throws ClassNotFoundException {
            return loadClass(EXECUTION);
        }

        Class<?> owner(final String name) {
            final byte[] bytes = emptyClass(name);
            return defineClass(name, bytes, 0, bytes.length);
        }

        void record(final java.lang.ref.SoftReference<?> reference, final Class<?> owner) throws Exception {
            execution().getMethod("recordCallSiteReference", java.lang.ref.SoftReference.class, Class.class)
                .invoke(null, reference, owner);
        }

        void check(final Object reference, final Class<?> owner) throws Exception {
            execution().getMethod("checkCallSiteReference", Object.class, Class.class).invoke(null, reference, owner);
        }

        boolean vetoed(final Class<?> owner) throws Exception {
            final Class<?> edit = loadClass(EXECUTION + "$Edit");
            final var constructor = edit.getDeclaredConstructor(Class.class, String.class);
            constructor.setAccessible(true);
            final var vetoed = edit.getDeclaredMethod("vetoed");
            vetoed.setAccessible(true);
            return (boolean) vetoed.invoke(constructor.newInstance(owner, "evidence()Ljava/lang/String;"));
        }
    }

    /**
     * Proves that replacing {@code $callSiteArray} at runtime permanently vetoes the class before
     * {@code SoftReference.get()} runs, so {@link GrailsPostRedefinitionHandler} refuses the in-place
     * shortcut even if a later clean servlet request runs.
     */
    private void assertRuntimeTamperingVetoed(final String description, final Map<String, byte[]> before,
        final byte[] after, final OwnerAction prepare) throws Exception {
        final Class<?> owner = loadGroovyClasses(before).get("sample.SampleService");
        final Object service = owner.getConstructor().newInstance();
        for (final var field : owner.getDeclaredFields()) {
            if (field.getName().equals("$callSiteArray")) {
                field.setAccessible(true);
                field.set(null, null);
            }
        }
        final var use = new GrailsRequestExecution.Edit(owner, "evidence()Ljava/lang/String;");
        assertNull(owner.getField("cache").get(null), description);
        assertFalse(use.requestOnly(), description);
        assertFalse(use.vetoed(), description);

        inServletRequest(() -> {
            prepare.run(owner);
            owner.getField("armed").set(null, true);
            assertEquals("v1", owner.getMethod("evidence").invoke(service), description);
        });
        assertEquals("v1", owner.getField("cache").get(null), description);
        assertTrue(use.vetoed(), description);
        assertFalse(use.requestOnly(), description);
        assertFalse(use.servletRequestOnly(), description);

        // A later clean servlet request must never clear the permanent veto.
        inServletRequest(() -> assertEquals("v1", owner.getMethod("evidence").invoke(service), description));
        assertTrue(use.vetoed(), description);
        assertFalse(use.requestOnly(), description);

        // Verify the post-redefinition handler refuses the in-place shortcut and requests a context rebuild.
        final var sourcePath = java.nio.file.Path.of("grails-app/services/sample/SampleService.groovy");
        final var calls = new java.util.ArrayList<String>();
        final var handler = recordingHandler(GrailsArtefactType.SERVICE, owner, calls);
        final var scope = handler.beforeBodyRedefinition(
            List.of(sourcePath), owner, before.get("sample.SampleService"), after);
        try {
            final var outcome = handler.afterRedefinition(
                List.of(sourcePath), java.util.Optional.empty(), List.of(owner));
            assertTrue(outcome.contextRebuildRequired(), description + ": expected context rebuild");
        } finally {
            scope.close();
        }
    }

    /** Adds {@code private static final String TARGET_FIELD = value} and {@code public static void install()}. */
    private static byte[] withConstantFieldAndInstaller(final byte[] bytes, final String fieldValue,
        final Consumer<MethodVisitor> code) {
        final var reader = new org.objectweb.asm.ClassReader(bytes);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    "TARGET_FIELD", "Ljava/lang/String;", null, fieldValue).visitEnd();
                final var method = visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "install", "()V", null, null);
                method.visitCode();
                code.accept(method);
                method.visitInsn(Opcodes.RETURN);
                method.visitMaxs(0, 0);
                method.visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    /** Adds {@code public static void install()} and leaves every compiled method as it is. */
    private static byte[] withInstaller(final byte[] bytes, final Consumer<MethodVisitor> code) {
        final var reader = new org.objectweb.asm.ClassReader(bytes);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                final var method = visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "install", "()V", null, null);
                method.visitCode();
                code.accept(method);
                method.visitInsn(Opcodes.RETURN);
                method.visitMaxs(0, 0);
                method.visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void assertHelperRetentionRejected(final String description, final byte[] before,
        final byte[] after) throws Exception {
        assertRetentionRejected(description, Map.of("sample.SampleService", before), after, owner -> { });
    }

    /**
     * Shows that a servlet request on an existing service leaves the literal in the static cache while the
     * request evidence stays clean, so that only the bytecode proof can reject the edit.
     */
    private static void assertRetentionRejected(final String description, final Map<String, byte[]> before,
        final byte[] after, final OwnerAction prepare) throws Exception {
        final Class<?> owner = loadGroovyClasses(before).get("sample.SampleService");
        final Object service = owner.getConstructor().newInstance();
        // The constructor filled the call sites. Clear them, as __$swapInit() does, so every helper runs again.
        for (final var field : owner.getDeclaredFields()) {
            if (field.getName().equals("$callSiteArray")) {
                field.setAccessible(true);
                field.set(null, null);
            }
        }
        final var use = new GrailsRequestExecution.Edit(owner, "evidence()Ljava/lang/String;");
        assertNull(owner.getField("cache").get(null), description);
        assertFalse(use.requestOnly(), description);

        inServletRequest(() -> {
            prepare.run(owner);
            owner.getField("armed").set(null, true);
            assertEquals("v1", owner.getMethod("evidence").invoke(service), description);
        });
        assertEquals("v1", owner.getField("cache").get(null), description);
        assertTrue(use.servletRequestOnly(), description);
        assertFalse(use.vetoed(), description);
        assertNull(GrailsRequestExecution.literalEdit(owner, before.get("sample.SampleService"), after), description);
    }

    @FunctionalInterface
    private interface OwnerAction {
        void run(Class<?> owner) throws Exception;
    }

    /** {@code if (armed) { armed = false; cache = new SampleService().evidence(); }} */
    private static void retainEvidence(final org.objectweb.asm.MethodVisitor method) {
        final String owner = "sample/SampleService";
        final var done = new org.objectweb.asm.Label();
        method.visitFieldInsn(Opcodes.GETSTATIC, owner, "armed", "Z");
        method.visitJumpInsn(Opcodes.IFEQ, done);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitFieldInsn(Opcodes.PUTSTATIC, owner, "armed", "Z");
        method.visitTypeInsn(Opcodes.NEW, owner);
        method.visitInsn(Opcodes.DUP);
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "<init>", "()V", false);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "evidence", "()Ljava/lang/String;", false);
        method.visitFieldInsn(Opcodes.PUTSTATIC, owner, "cache", "Ljava/lang/Object;");
        method.visitLabel(done);
    }

    private static byte[] injectAtStart(final byte[] bytes, final String methodName,
        final java.util.function.Consumer<org.objectweb.asm.MethodVisitor> code) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(final String first, final String second) {
                return first.equals(second) ? first : "java/lang/Object";
            }
        };
        final int[] injected = { 0 };
        new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(final int access, final String name,
                final String descriptor, final String signature, final String[] exceptions) {
                final var target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals(methodName)) {
                    return target;
                }
                injected[0]++;
                return new org.objectweb.asm.MethodVisitor(Opcodes.ASM9, target) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        code.accept(this);
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_FRAMES);
        assertEquals(1, injected[0], methodName);
        return writer.toByteArray();
    }

    @Test
    void onlyTheExactCallSitePrologueIsAccepted() {
        assertNotNull(prologueEdit("sample/SampleService", 1, 1, true));
        // A discarded result, an overwritten receiver, a second read, and another class are not that prologue.
        assertNull(prologueEdit("sample/SampleService", -1, 1, true));
        assertNull(prologueEdit("sample/SampleService", 0, 1, true));
        assertNull(prologueEdit("sample/SampleService", 1, 2, true));
        assertNull(prologueEdit("sample/OtherService", 1, 1, true));
        // Without its own helper the class would run whatever a superclass declares.
        assertNull(prologueEdit("sample/SampleService", 1, 1, false));
    }

    private static GrailsRequestExecution.Edit prologueEdit(final String sitesOwner, final int slot, final int count,
        final boolean helpers) {
        final byte[] before = prologueService(sitesOwner, slot, count, helpers, "v1");
        return GrailsRequestExecution.literalEdit(
            load(before), before, prologueService(sitesOwner, slot, count, helpers, "v2"));
    }

    private static byte[] prologueService(final String sitesOwner, final int slot, final int count,
        final boolean helpers, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "sample/SampleService", null, "java/lang/Object", null);
        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "message", "()Ljava/lang/String;", null, null);
        method.visitCode();
        for (int index = 0; index < count; index++) {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, sitesOwner, "$getCallSiteArray",
                "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
            if (slot < 0) {
                method.visitInsn(Opcodes.POP);
            } else {
                method.visitVarInsn(Opcodes.ASTORE, slot);
            }
        }
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        if (helpers) {
            addGeneratedCallSites(writer, "sample/SampleService", false);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * Adds the field and the helpers of Groovy's {@code CallSiteWriter}. Groovy 5 loads every index from the
     * constant pool, and Groovy 6 uses the compact instructions.
     */
    private static void addGeneratedCallSites(final ClassWriter writer, final String owner,
        final boolean compactIndexes, final String... names) {
        final int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
        final String array = "org/codehaus/groovy/runtime/callsite/CallSiteArray";
        final String reference = "java/lang/ref/SoftReference";
        writer.visitField(access, "$callSiteArray", "L" + reference + ";", null, null).visitEnd();
        final java.util.function.BiConsumer<org.objectweb.asm.MethodVisitor, Integer> index = (method, value) -> {
            if (compactIndexes && value <= 5) {
                method.visitInsn(Opcodes.ICONST_0 + value);
            } else {
                method.visitLdcInsn(value);
            }
        };

        if (names.length > 0) {
            final var fill = writer.visitMethod(access, "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
            fill.visitCode();
            for (int position = 0; position < names.length; position++) {
                fill.visitVarInsn(Opcodes.ALOAD, 0);
                index.accept(fill, position);
                fill.visitLdcInsn(names[position]);
                fill.visitInsn(Opcodes.AASTORE);
            }
            fill.visitInsn(Opcodes.RETURN);
            fill.visitMaxs(0, 0);
            fill.visitEnd();
        }

        final var create = writer.visitMethod(access, "$createCallSiteArray", "()L" + array + ";", null, null);
        create.visitCode();
        index.accept(create, names.length);
        create.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        create.visitVarInsn(Opcodes.ASTORE, 0);
        if (names.length > 0) {
            create.visitVarInsn(Opcodes.ALOAD, 0);
            create.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$createCallSiteArray_1",
                "([Ljava/lang/String;)V", false);
        }
        create.visitTypeInsn(Opcodes.NEW, array);
        create.visitInsn(Opcodes.DUP);
        create.visitLdcInsn(org.objectweb.asm.Type.getObjectType(owner));
        create.visitVarInsn(Opcodes.ALOAD, 0);
        create.visitMethodInsn(Opcodes.INVOKESPECIAL, array, "<init>",
            "(Ljava/lang/Class;[Ljava/lang/String;)V", false);
        create.visitInsn(Opcodes.ARETURN);
        create.visitMaxs(0, 0);
        create.visitEnd();

        final var get = writer.visitMethod(access, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        final var missing = new org.objectweb.asm.Label();
        final var present = new org.objectweb.asm.Label();
        get.visitCode();
        get.visitFieldInsn(Opcodes.GETSTATIC, owner, "$callSiteArray", "L" + reference + ";");
        get.visitJumpInsn(Opcodes.IFNULL, missing);
        get.visitFieldInsn(Opcodes.GETSTATIC, owner, "$callSiteArray", "L" + reference + ";");
        get.visitMethodInsn(Opcodes.INVOKEVIRTUAL, reference, "get", "()Ljava/lang/Object;", false);
        get.visitTypeInsn(Opcodes.CHECKCAST, array);
        get.visitInsn(Opcodes.DUP);
        get.visitVarInsn(Opcodes.ASTORE, 0);
        get.visitJumpInsn(Opcodes.IFNONNULL, present);
        get.visitLabel(missing);
        get.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$createCallSiteArray", "()L" + array + ";", false);
        get.visitVarInsn(Opcodes.ASTORE, 0);
        get.visitTypeInsn(Opcodes.NEW, reference);
        get.visitInsn(Opcodes.DUP);
        get.visitVarInsn(Opcodes.ALOAD, 0);
        get.visitMethodInsn(Opcodes.INVOKESPECIAL, reference, "<init>", "(Ljava/lang/Object;)V", false);
        get.visitFieldInsn(Opcodes.PUTSTATIC, owner, "$callSiteArray", "L" + reference + ";");
        get.visitLabel(present);
        get.visitVarInsn(Opcodes.ALOAD, 0);
        get.visitFieldInsn(Opcodes.GETFIELD, array, "array", "[Lorg/codehaus/groovy/runtime/callsite/CallSite;");
        get.visitInsn(Opcodes.ARETURN);
        get.visitMaxs(0, 0);
        get.visitEnd();
    }

    private GrailsPostRedefinitionHandler recordingHandler(final GrailsArtefactType type, final Class<?> root,
        final List<String> calls) {
        final var runtime = (GrailsRuntime) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] { GrailsRuntime.class }, (proxy, call, arguments) -> {
                calls.add(call.getName());
                return "beanDefinitionRegistry".equals(call.getName())
                    ? Optional.empty() : GrailsOperationResult.completed();
            });
        return new GrailsPostRedefinitionHandler(new GrailsRefreshSequencer(), runtime,
            paths -> List.of(new GrailsRefreshSequencer.ChangedArtefact(paths.getFirst(), type, root, false, false)));
    }

    /** Compiles as the Grails Gradle plugin does by default, with call sites instead of invokedynamic. */
    private static Map<String, byte[]> compileClassicGroovy(final String source) {
        final var config = new org.codehaus.groovy.control.CompilerConfiguration();
        config.setOptimizationOptions(Map.of("indy", false));
        return compileGroovy(source, config);
    }

    private static boolean declaresMethod(final byte[] bytes, final String methodName) {
        final var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        return node.methods.stream().anyMatch(method -> method.name.equals(methodName));
    }

    private static boolean callsCallSiteArray(final byte[] bytes, final String methodName) {
        final var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        return node.methods.stream().filter(method -> method.name.equals(methodName))
            .flatMap(method -> java.util.stream.StreamSupport.stream(method.instructions.spliterator(), false))
            .anyMatch(insn -> insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                && call.name.equals("$getCallSiteArray"));
    }

    public static class FormCommand {
        public String validate() {
            return readRules();
        }

        public String readRules() {
            GrailsRequestExecution.record(FormCommand.class, "getConstraintsMap()Ljava/util/Map;");
            return "v1";
        }
    }

    @Test
    void constraintReadsOutsideTheOwningValidationVetoEvenDuringARequest() throws Exception {
        final Class<?> command = FormCommand.class;
        inRequest(command, command.getMethod("validate"));
        assertTrue(GrailsRequestExecution.commandUse(command, command, false));
        inRequest(command, command.getMethod("readRules"));
        assertFalse(GrailsRequestExecution.commandUse(command, command, false));
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void inNonServletRequest(final ThrowingAction action) throws Exception {
        final var request = (RequestAttributes) Proxy.newProxyInstance(
            GrailsRequestExecutionTest.class.getClassLoader(),
            new Class<?>[] { RequestAttributes.class }, (proxy, invoked, args) -> null);
        final RequestAttributes original = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(request);
        try {
            action.run();
        } finally {
            RequestContextHolder.setRequestAttributes(original);
        }
    }

    private static void inServletRequest(final ThrowingAction action) throws Exception {
        final var httpRequest = (jakarta.servlet.http.HttpServletRequest) Proxy.newProxyInstance(
            GrailsRequestExecutionTest.class.getClassLoader(),
            new Class<?>[] { jakarta.servlet.http.HttpServletRequest.class }, (proxy, method, args) ->
                switch (method.getName()) {
                    case "getMethod" -> "GET";
                    case "getProtocol" -> "HTTP/1.1";
                    case "getRequestURI" -> "/probe/taglib";
                    default -> null;
                });
        final var httpResponse = (jakarta.servlet.http.HttpServletResponse) Proxy.newProxyInstance(
            GrailsRequestExecutionTest.class.getClassLoader(),
            new Class<?>[] { jakarta.servlet.http.HttpServletResponse.class }, (proxy, method, args) -> null);
        final var attributes = new org.springframework.web.context.request.ServletRequestAttributes(httpRequest);
        final RequestAttributes original = RequestContextHolder.getRequestAttributes();
        final Exception[] failure = { null };
        final var servlet = new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void doGet(final jakarta.servlet.http.HttpServletRequest req,
                final jakarta.servlet.http.HttpServletResponse resp) {
                try {
                    action.run();
                } catch (final Exception exception) {
                    failure[0] = exception;
                }
            }
        };
        RequestContextHolder.setRequestAttributes(attributes);
        try {
            servlet.service(httpRequest, httpResponse);
            if (failure[0] != null) {
                throw failure[0];
            }
        } finally {
            RequestContextHolder.setRequestAttributes(original);
        }
    }

    private static java.util.Map<String, byte[]> compileGroovyTagLib(final String source) {
        return compileGroovy(source, new org.codehaus.groovy.control.CompilerConfiguration());
    }

    private static java.util.Map<String, byte[]> compileGroovy(final String source,
        final org.codehaus.groovy.control.CompilerConfiguration config) {
        final var unit = new org.codehaus.groovy.control.CompilationUnit(config);
        unit.addSource("SampleTagLib.groovy", source);
        unit.compile(org.codehaus.groovy.control.Phases.CLASS_GENERATION);
        final var result = new java.util.LinkedHashMap<String, byte[]>();
        for (final org.codehaus.groovy.tools.GroovyClass groovyClass : unit.getClasses()) {
            result.put(groovyClass.getName(), groovyClass.getBytes());
        }
        return result;
    }

    private static java.util.Map<String, Class<?>> loadGroovyClasses(final java.util.Map<String, byte[]> rawClasses)
        throws ClassNotFoundException {
        final var resources = new java.util.HashMap<String, byte[]>();
        final var loader = new ClassLoader(GrailsRequestExecutionTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(final String name) throws ClassNotFoundException {
                final byte[] raw = rawClasses.get(name);
                if (raw == null) {
                    throw new ClassNotFoundException(name);
                }
                final byte[] instrumented = GrailsRequestExecution.instrument(raw);
                final byte[] bytes = instrumented != null ? instrumented : raw;
                resources.put(name.replace('.', '/') + ".class", raw);
                return defineClass(name, bytes, 0, bytes.length);
            }

            @Override
            public java.io.InputStream getResourceAsStream(final String name) {
                final byte[] bytes = resources.get(name);
                return bytes != null ? new java.io.ByteArrayInputStream(bytes) : super.getResourceAsStream(name);
            }
        };
        final var loaded = new java.util.LinkedHashMap<String, Class<?>>();
        for (final String name : rawClasses.keySet()) {
            loaded.put(name, Class.forName(name, false, loader));
        }
        return loaded;
    }

    private static byte[] nonClosureNamedLikeTagLib(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        final var doCall = writer.visitMethod(Opcodes.ACC_PUBLIC, "doCall",
            "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        doCall.visitCode();
        doCall.visitLdcInsn(value);
        doCall.visitInsn(Opcodes.ARETURN);
        doCall.visitMaxs(0, 0);
        doCall.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] arrayStoringMethod(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        final var doCall = writer.visitMethod(Opcodes.ACC_PUBLIC, "doCall",
            "([Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        if (owner.endsWith("Controller")) {
            doCall.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        }
        doCall.visitCode();
        doCall.visitVarInsn(Opcodes.ALOAD, 1);
        doCall.visitInsn(Opcodes.ICONST_0);
        doCall.visitLdcInsn(value);
        doCall.visitInsn(Opcodes.AASTORE);
        doCall.visitInsn(Opcodes.ACONST_NULL);
        doCall.visitInsn(Opcodes.ARETURN);
        doCall.visitMaxs(0, 0);
        doCall.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static Class<?> loadVerified(final byte[] original) {
        final Class<?> loaded = load(original);
        // Trigger JVM bytecode verification (defineClass alone can defer verification).
        loaded.getDeclaredMethods();
        return loaded;
    }

    private static Class<?> loadVerifiedWithResponseRenderer(final byte[] original) {
        final String[] stubInterfaces = {
            "grails/artefact/controller/support/ResponseRenderer",
            "org/grails/compiler/web/converters/RenderConverterTrait",
            "grails/web/api/ServletAttributes",
            "grails/artefact/Controller"
        };
        final Class<?> loaded = new ClassLoader(GrailsRequestExecutionTest.class.getClassLoader()) {
            Class<?> create() {
                for (final String internalName : stubInterfaces) {
                    final ClassWriter iface = new ClassWriter(0);
                    iface.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                        internalName, null, "java/lang/Object", null);
                    iface.visitEnd();
                    final byte[] bytes = iface.toByteArray();
                    defineClass(null, bytes, 0, bytes.length);
                }
                final byte[] code = GrailsRequestExecution.instrument(original);
                return defineClass(null, code, 0, code.length);
            }
        }.create();
        loaded.getDeclaredMethods();
        return loaded;
    }

    private static byte[] controllerCreateMapMethod(final String owner, final String value,
        final boolean escapeArray, final boolean branchIntoSequence) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        final String methodName = owner.contains("TagLib$_closure") ? "doCall" : "evidenceAction";
        final String desc = branchIntoSequence ? "(Z[Ljava/lang/Object;)Ljava/lang/Object;" : "()Ljava/lang/Object;";
        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, methodName, desc, null, null);
        if (owner.endsWith("Controller")) {
            method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        }
        method.visitCode();
        final var freshLabel = new org.objectweb.asm.Label();
        final var midLabel = new org.objectweb.asm.Label();
        if (branchIntoSequence) {
            method.visitVarInsn(Opcodes.ILOAD, 1);
            method.visitJumpInsn(Opcodes.IFEQ, freshLabel);
            method.visitVarInsn(Opcodes.ALOAD, 2);
            method.visitJumpInsn(Opcodes.GOTO, midLabel);
            method.visitLabel(freshLabel);
        }
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn("text");
        method.visitInsn(Opcodes.AASTORE);
        if (branchIntoSequence) {
            method.visitLabel(midLabel);
        }
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitLdcInsn("contentType");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitLdcInsn("text/plain");
        method.visitInsn(Opcodes.AASTORE);
        if (!escapeArray) {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
                "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        }
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * Reproduces both array constructions emitted by Grails 8 for a controller action:
     * the named-argument map literal passed to {@code ScriptBytecodeAdapter.createMap} and the
     * generated exception-handler ternary merging into {@code java.lang.reflect.Method.invoke}.
     */
    private static byte[] controllerActionWithCreateMapAndExceptionWrapper(final String owner, final String value,
        final boolean includeHandlerLookup, final boolean customRenderOverride) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] {
                "groovy/lang/GroovyObject",
                "grails/artefact/controller/support/ResponseRenderer",
                "grails/artefact/Controller"
            });
        if (customRenderOverride) {
            writer.visitField(Opcodes.ACC_PRIVATE, "retained", "Ljava/util/Map;", null, null).visitEnd();
        }
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var handlerGetter = writer.visitMethod(Opcodes.ACC_PUBLIC, "getExceptionHandlerMethodFor",
            "(Ljava/lang/Class;)Ljava/lang/reflect/Method;", null, null);
        handlerGetter.visitCode();
        handlerGetter.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        handlerGetter.visitVarInsn(Opcodes.ASTORE, 2);
        handlerGetter.visitVarInsn(Opcodes.ALOAD, 0);
        handlerGetter.visitVarInsn(Opcodes.ALOAD, 1);
        handlerGetter.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/artefact/Controller$Trait$Helper",
            "getExceptionHandlerMethodFor",
            "(Lgrails/artefact/Controller;Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        handlerGetter.visitInsn(Opcodes.ARETURN);
        handlerGetter.visitMaxs(0, 0);
        handlerGetter.visitEnd();

        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        if (customRenderOverride) {
            renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
            renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
            renderMethod.visitFieldInsn(Opcodes.PUTFIELD, owner, "retained", "Ljava/util/Map;");
        } else {
            renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
                "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
            renderMethod.visitVarInsn(Opcodes.ASTORE, 2);
            renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
            renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
            renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
                "grails/artefact/controller/support/ResponseRenderer$Trait$Helper",
                "render", "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        }
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();

        addGeneratedCallSites(writer, owner, false, "render", "getExceptionHandlerMethodFor", "class");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "()Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        final var tryStart = new org.objectweb.asm.Label();
        final var tryEnd = new org.objectweb.asm.Label();
        final var catchHandler = new org.objectweb.asm.Label();
        final var trueLabel = new org.objectweb.asm.Label();
        final var falseLabel = new org.objectweb.asm.Label();
        final var condMerge = new org.objectweb.asm.Label();
        final var wrapArray = new org.objectweb.asm.Label();
        final var invokeMerge = new org.objectweb.asm.Label();
        final var rethrow = new org.objectweb.asm.Label();
        method.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Exception");

        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);

        method.visitLabel(tryStart);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn("text");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitLdcInsn("contentType");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitLdcInsn("text/plain");
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callCurrent", "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLabel(tryEnd);
        method.visitInsn(Opcodes.ARETURN);

        method.visitLabel(catchHandler);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        if (includeHandlerLookup) {
            method.visitVarInsn(Opcodes.ALOAD, 1);
            method.visitLdcInsn(1);
            method.visitInsn(Opcodes.AALOAD);
            method.visitVarInsn(Opcodes.ALOAD, 0);
            method.visitVarInsn(Opcodes.ALOAD, 1);
            method.visitLdcInsn(2);
            method.visitInsn(Opcodes.AALOAD);
            method.visitVarInsn(Opcodes.ALOAD, 2);
            method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
                "callGetProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
            method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
                "callCurrent", "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true);
            method.visitLdcInsn(org.objectweb.asm.Type.getType("Ljava/lang/reflect/Method;"));
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
                "castToType", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", false);
            method.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/reflect/Method");
        } else {
            method.visitInsn(Opcodes.ACONST_NULL);
            method.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/reflect/Method");
        }
        method.visitVarInsn(Opcodes.ASTORE, 3);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
            "org/codehaus/groovy/runtime/typehandling/DefaultTypeTransformation",
            "booleanUnbox", "(Ljava/lang/Object;)Z", false);
        method.visitJumpInsn(Opcodes.IFEQ, rethrow);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "compareIdentical", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
        method.visitJumpInsn(Opcodes.IFNE, trueLabel);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitTypeInsn(Opcodes.INSTANCEOF, "[Ljava/lang/Object;");
        method.visitJumpInsn(Opcodes.IFEQ, falseLabel);
        method.visitLabel(trueLabel);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitJumpInsn(Opcodes.GOTO, condMerge);
        method.visitLabel(falseLabel);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLabel(condMerge);
        method.visitJumpInsn(Opcodes.IFEQ, wrapArray);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitLdcInsn(org.objectweb.asm.Type.getType("[Ljava/lang/Object;"));
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "castToType", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", false);
        method.visitTypeInsn(Opcodes.CHECKCAST, "[Ljava/lang/Object;");
        method.visitJumpInsn(Opcodes.GOTO, invokeMerge);
        method.visitLabel(wrapArray);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitInsn(Opcodes.AASTORE);
        method.visitLabel(invokeMerge);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
            "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitLabel(rethrow);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitInsn(Opcodes.ATHROW);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerUnrelatedArrayReadAndReflectiveInvoke(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("getExceptionHandlerMethodFor");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "([Ljava/lang/Object;Ljava/lang/reflect/Method;Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        // Read an unrelated Object[] parameter at index 1 and discard the result.
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitInsn(Opcodes.POP);
        // Attempt an arbitrary reflective Method.invoke(target, new Object[]{ literal }).
        method.visitLdcInsn(value);
        method.visitVarInsn(Opcodes.ASTORE, 4);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
            "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] interceptorCreateMapSetAttribute(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        addGeneratedCallSites(writer, owner, false, "setAttribute", "request");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "before", "()Z", null, null);
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callGroovyObjectGetProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn("shared");
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn("k");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerOverwritingThisSlot(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject" });
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        addGeneratedCallSites(writer, owner, false, "render");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "(Lgroovy/lang/GroovyObject;)Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        // Overwrite slot 0 (this) with the caller-supplied GroovyObject.
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ASTORE, 0);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn("text");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callCurrent", "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerRenderOnUnrelatedReceiver(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer" });
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper",
            "render", "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();

        addGeneratedCallSites(writer, owner, false, "render", "getAttribute", "request");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "()Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        // request.getAttribute("sink").render(value)
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(2);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callGroovyObjectGetProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn("sink");
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn(value);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerRenderMapWrongHelper(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "org/grails/compiler/web/converters/RenderConverterTrait" });
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "org/grails/compiler/web/converters/RenderConverterTrait$Trait$Helper",
            "render", "(Lorg/grails/compiler/web/converters/RenderConverterTrait;Ljava/util/Map;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();

        addGeneratedCallSites(writer, owner, false, "render");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "()Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn("text");
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callCurrent", "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerSetAttributeOnUnrelatedReceiver(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] {
                "groovy/lang/GroovyObject",
                "grails/artefact/controller/support/ResponseRenderer",
                "grails/web/api/ServletAttributes"
            });
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var getReq = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getReq.visitCode();
        getReq.visitVarInsn(Opcodes.ALOAD, 0);
        getReq.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getReq.visitInsn(Opcodes.ARETURN);
        getReq.visitMaxs(0, 0);
        getReq.visitEnd();

        addGeneratedCallSites(writer, owner, false, "setAttribute", "getAttribute", "request");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "()Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        // request.getAttribute("sink").setAttribute("key", value)
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(2);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callGroovyObjectGetProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn("sink");
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn("key");
        method.visitLdcInsn(value);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] interceptorDirectRequestSetAttribute(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/web/api/ServletAttributes" });
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        final var getReq = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getReq.visitCode();
        getReq.visitVarInsn(Opcodes.ALOAD, 0);
        getReq.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getReq.visitInsn(Opcodes.ARETURN);
        getReq.visitMaxs(0, 0);
        getReq.visitEnd();

        addGeneratedCallSites(writer, owner, false, "setAttribute", "request");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "before", "()Z", null, null);
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(0);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callGroovyObjectGetProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitLdcInsn("evidence");
        method.visitLdcInsn(value);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] controllerStaleCallSiteIndex(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();

        addGeneratedCallSites(writer, owner, false, "render", "mutateStaticCache");

        final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction",
            "(I)Ljava/lang/Object;", null, null);
        method.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        method.visitCode();
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        // Stale LDC 0 ("render") stored in a local, then AALOAD uses runtime parameter ILOAD 1!
        method.visitLdcInsn(0);
        method.visitVarInsn(Opcodes.ISTORE, 3);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitVarInsn(Opcodes.ILOAD, 1);
        method.visitInsn(Opcodes.AALOAD);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitLdcInsn(value);
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void groovy6IndyControllerAndInterceptorEditsAreVerifiedFailClosed() {
        final String interceptor = "sample/IndyScaleInterceptor";
        final byte[] interceptorV1 = indyInterceptor(interceptor, "interceptor-v1", false, false, 12, false);
        final byte[] interceptorV2 = indyInterceptor(interceptor, "interceptor-v2", false, false, 12, false);
        final var interceptorEdit = GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(interceptorV1), interceptorV1, interceptorV2);
        assertNotNull(interceptorEdit);
        assertEquals("before()Z", interceptorEdit.method());

        // Custom getRequest override must fail closed.
        final byte[] customReqV1 = indyInterceptor(interceptor, "interceptor-v1", true, false, 12, false);
        final byte[] customReqV2 = indyInterceptor(interceptor, "interceptor-v2", true, false, 12, false);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customReqV1), customReqV1, customReqV2));

        // Arbitrary extra invokedynamic call (e.g. setProperty / retain) must fail closed.
        final byte[] extraIndyV1 = indyInterceptor(interceptor, "interceptor-v1", false, true, 12, false);
        final byte[] extraIndyV2 = indyInterceptor(interceptor, "interceptor-v2", false, true, 12, false);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(extraIndyV1), extraIndyV1, extraIndyV2));

        // SAFE_NAVIGATION (flag 1) on request getProperty must fail closed.
        final byte[] safeNavV1 = indyInterceptor(interceptor, "interceptor-v1", false, false, 13, false);
        final byte[] safeNavV2 = indyInterceptor(interceptor, "interceptor-v2", false, false, 13, false);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(safeNavV1), safeNavV1, safeNavV2));

        // Non-IndyInterface bootstrap method must fail closed.
        final byte[] foreignBsmV1 = indyInterceptor(interceptor, "interceptor-v1", false, false, 12, true);
        final byte[] foreignBsmV2 = indyInterceptor(interceptor, "interceptor-v2", false, false, 12, true);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(foreignBsmV1), foreignBsmV1, foreignBsmV2));

        final String controller = "sample/IndyEvidenceController";
        final byte[] controllerV1 = indyControllerAction(controller, "controller-v1", false, false, 2);
        final byte[] controllerV2 = indyControllerAction(controller, "controller-v2", false, false, 2);
        final var controllerEdit = GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(controllerV1), controllerV1, controllerV2);
        assertNotNull(controllerEdit);
        assertEquals("evidenceAction()Ljava/lang/Object;", controllerEdit.method());

        // Custom render override must fail closed.
        final byte[] customRenderV1 = indyControllerAction(controller, "controller-v1", true, false, 2);
        final byte[] customRenderV2 = indyControllerAction(controller, "controller-v2", true, false, 2);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customRenderV1), customRenderV1, customRenderV2));

        // Standalone cast:(Ljava/lang/Object;)Z not immediately after proven request.getAttribute must fail closed.
        final byte[] strayCastV1 = indyControllerAction(controller, "controller-v1", false, true, 2);
        final byte[] strayCastV2 = indyControllerAction(controller, "controller-v2", false, true, 2);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(strayCastV1), strayCastV1, strayCastV2));

        // SPREAD_CALL (flag 16) on render must fail closed.
        final byte[] spreadRenderV1 = indyControllerAction(controller, "controller-v1", false, false, 18);
        final byte[] spreadRenderV2 = indyControllerAction(controller, "controller-v2", false, false, 18);
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(spreadRenderV1), spreadRenderV1, spreadRenderV2));

        // M1: request.getAttribute("customKey") followed by cast:(Ljava/lang/Object;)Z must fail closed
        // (only Grails' ALLOWED_METHODS_HANDLED check is permitted).
        final byte[] customAttrCastV1 = indyControllerActionWithCustomAttrCast(controller, "controller-v1");
        final byte[] customAttrCastV2 = indyControllerActionWithCustomAttrCast(controller, "controller-v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customAttrCastV1), customAttrCastV1, customAttrCastV2));

        // M2: ConstantDynamic inside a render createMap array must fail closed.
        final byte[] condyMapV1 = indyControllerActionWithCondyMap(controller, "controller-v1");
        final byte[] condyMapV2 = indyControllerActionWithCondyMap(controller, "controller-v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(condyMapV1), condyMapV1, condyMapV2));

        // M3: Mixed classic CallSite invocation inside an indy method must fail closed.
        final byte[] mixedClassicV1 = indyInterceptorWithMixedClassicCall(interceptor, "interceptor-v1");
        final byte[] mixedClassicV2 = indyInterceptorWithMixedClassicCall(interceptor, "interceptor-v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(mixedClassicV1), mixedClassicV1, mixedClassicV2));

        // Unproven ScriptBytecodeAdapter.compareEqual on a custom request attribute must fail closed,
        // while Grails' ALLOWED_METHODS_HANDLED cleanup comparison against method.name remains allowed.
        final byte[] allowedCompareV1 = indyControllerActionWithCompareEqual(controller, "controller-v1",
            "ALLOWED_METHODS_HANDLED", "evidenceAction");
        final byte[] allowedCompareV2 = indyControllerActionWithCompareEqual(controller, "controller-v2",
            "ALLOWED_METHODS_HANDLED", "evidenceAction");
        assertNotNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(allowedCompareV1), allowedCompareV1, allowedCompareV2));

        final byte[] customCompareV1 = indyControllerActionWithCompareEqual(controller, "controller-v1",
            "customKey", "evidenceAction");
        final byte[] customCompareV2 = indyControllerActionWithCompareEqual(controller, "controller-v2",
            "customKey", "evidenceAction");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customCompareV1), customCompareV1, customCompareV2));

        // M4: Asymmetric literal edits crossing safe/unsafe key or compared method name must fail closed
        // in both directions (both previous and candidate bytes must pass mayRetainValue).
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(customCompareV1), customCompareV1, allowedCompareV1));
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(allowedCompareV1), allowedCompareV1, customCompareV1));
        final byte[] wrongMethodCompare = indyControllerActionWithCompareEqual(controller, "controller-v1",
            "ALLOWED_METHODS_HANDLED", "otherAction");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(wrongMethodCompare), wrongMethodCompare, allowedCompareV1));
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(allowedCompareV1), allowedCompareV1, wrongMethodCompare));

        // Standalone ConstantDynamic LDC outside createMap must fail closed.
        final byte[] standaloneCondyV1 = indyControllerActionWithStandaloneCondy(controller, "controller-v1");
        final byte[] standaloneCondyV2 = indyControllerActionWithStandaloneCondy(controller, "controller-v2");
        assertNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(standaloneCondyV1), standaloneCondyV1, standaloneCondyV2));

        // Classic Groovy 6 call-site index emitted as ICONST_0 (not LDC 0) must still be recognized.
        final byte[] classicIconstV1 = classicIconstZeroRenderController("sample/ClassicIconstController", "v1");
        final byte[] classicIconstV2 = classicIconstZeroRenderController("sample/ClassicIconstController", "v2");
        assertNotNull(GrailsRequestExecution.literalEdit(
            loadVerifiedWithResponseRenderer(classicIconstV1), classicIconstV1, classicIconstV2));
    }

    private static byte[] classicIconstZeroRenderController(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer",
                "grails/artefact/Controller" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var renderMap = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMap.visitCode();
        renderMap.visitVarInsn(Opcodes.ALOAD, 0);
        renderMap.visitVarInsn(Opcodes.ALOAD, 1);
        renderMap.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMap.visitInsn(Opcodes.RETURN);
        renderMap.visitMaxs(0, 0);
        renderMap.visitEnd();
        addGeneratedCallSites(writer, owner, true, "render");
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        action.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        action.visitVarInsn(Opcodes.ASTORE, 1);
        action.visitVarInsn(Opcodes.ALOAD, 1);
        action.visitInsn(Opcodes.ICONST_0);
        action.visitInsn(Opcodes.AALOAD);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitLdcInsn(value);
        action.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "callCurrent", "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true);
        action.visitInsn(Opcodes.ARETURN);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyControllerActionWithCustomAttrCast(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer",
                "grails/web/api/ServletAttributes", "grails/artefact/Controller" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var getRequest = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getRequest.visitCode();
        getRequest.visitVarInsn(Opcodes.ALOAD, 0);
        getRequest.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getRequest.visitInsn(Opcodes.ARETURN);
        getRequest.visitMaxs(0, 0);
        getRequest.visitEnd();
        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();
        final var bsm = groovyIndyBsm(false);
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        final var done = new org.objectweb.asm.Label();
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 6);
        action.visitLdcInsn("customKey");
        action.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "getAttribute", 0);
        action.visitInvokeDynamicInsn("cast", "(Ljava/lang/Object;)Z", bsm, "()", 0);
        action.visitJumpInsn(Opcodes.IFNE, done);
        action.visitLabel(done);
        action.visitLdcInsn(value);
        action.visitInsn(Opcodes.ARETURN);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyControllerActionWithCondyMap(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer",
                "grails/web/api/ServletAttributes", "grails/artefact/Controller" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();
        final var bsm = groovyIndyBsm(false);
        final var condy = new org.objectweb.asm.ConstantDynamic("evil", "Ljava/lang/Object;",
            new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "sample/Condy", "bsm",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false));
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInsn(Opcodes.ICONST_4);
        action.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_0);
        action.visitLdcInsn("text");
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_1);
        action.visitLdcInsn(value);
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_2);
        action.visitLdcInsn("evil");
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_3);
        action.visitLdcInsn(condy);
        action.visitInsn(Opcodes.AASTORE);
        action.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        action.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/util/Map;)Ljava/lang/Object;",
            bsm, "render", 2);
        action.visitInsn(Opcodes.ARETURN);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyInterceptorWithMixedClassicCall(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/web/api/ServletAttributes" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var getRequest = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getRequest.visitCode();
        getRequest.visitVarInsn(Opcodes.ALOAD, 0);
        getRequest.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getRequest.visitInsn(Opcodes.ARETURN);
        getRequest.visitMaxs(0, 0);
        getRequest.visitEnd();
        addGeneratedCallSites(writer, owner, false, "call");
        final var bsm = groovyIndyBsm(false);
        final var before = writer.visitMethod(Opcodes.ACC_PUBLIC, "before", "()Z", null, null);
        before.visitCode();
        before.visitVarInsn(Opcodes.ALOAD, 0);
        before.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 12);
        before.visitLdcInsn("evidence");
        before.visitLdcInsn(value);
        before.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "setAttribute", 0);
        before.visitInsn(Opcodes.POP);
        before.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false);
        before.visitInsn(Opcodes.ICONST_0);
        before.visitInsn(Opcodes.AALOAD);
        before.visitVarInsn(Opcodes.ALOAD, 0);
        before.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/codehaus/groovy/runtime/callsite/CallSite",
            "call", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        before.visitInsn(Opcodes.POP);
        before.visitInsn(Opcodes.ICONST_1);
        before.visitInsn(Opcodes.IRETURN);
        before.visitMaxs(0, 0);
        before.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyControllerActionWithCompareEqual(final String owner, final String value,
        final String attrKey, final String comparedName) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer",
                "grails/web/api/ServletAttributes", "grails/artefact/Controller" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var getRequest = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getRequest.visitCode();
        getRequest.visitVarInsn(Opcodes.ALOAD, 0);
        getRequest.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getRequest.visitInsn(Opcodes.ARETURN);
        getRequest.visitMaxs(0, 0);
        getRequest.visitEnd();
        final var renderMap = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMap.visitCode();
        renderMap.visitVarInsn(Opcodes.ALOAD, 0);
        renderMap.visitVarInsn(Opcodes.ALOAD, 1);
        renderMap.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMap.visitInsn(Opcodes.RETURN);
        renderMap.visitMaxs(0, 0);
        renderMap.visitEnd();
        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/lang/String;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/lang/String;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();
        final var bsm = groovyIndyBsm(false);
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitLdcInsn(value);
        action.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "render", 2);
        action.visitVarInsn(Opcodes.ASTORE, 1);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 12);
        action.visitLdcInsn(attrKey);
        action.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "getAttribute", 0);
        action.visitVarInsn(Opcodes.ASTORE, 2);
        action.visitLdcInsn(comparedName);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "compareEqual", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
        final var skip = new org.objectweb.asm.Label();
        action.visitJumpInsn(Opcodes.IFEQ, skip);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 12);
        action.visitLdcInsn("ALLOWED_METHODS_HANDLED");
        action.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "removeAttribute", 0);
        action.visitInsn(Opcodes.POP);
        action.visitLabel(skip);
        action.visitVarInsn(Opcodes.ALOAD, 1);
        action.visitInsn(Opcodes.ARETURN);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyControllerActionWithStandaloneCondy(final String owner, final String value) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/artefact/controller/support/ResponseRenderer",
                "grails/artefact/Controller" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        final var renderMap = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMap.visitCode();
        renderMap.visitVarInsn(Opcodes.ALOAD, 0);
        renderMap.visitVarInsn(Opcodes.ALOAD, 1);
        renderMap.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
        renderMap.visitInsn(Opcodes.RETURN);
        renderMap.visitMaxs(0, 0);
        renderMap.visitEnd();
        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/lang/String;)V", null, null);
        renderMethod.visitCode();
        renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
        renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
        renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
            "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
            "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/lang/String;)V", false);
        renderMethod.visitInsn(Opcodes.RETURN);
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();
        final var bsm = groovyIndyBsm(false);
        final var condy = new org.objectweb.asm.ConstantDynamic("evil", "Ljava/lang/Object;",
            new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "sample/Condy", "bsm",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false));
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        action.visitLdcInsn(condy);
        action.visitInsn(Opcodes.POP);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitLdcInsn(value);
        action.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "render", 2);
        action.visitInsn(Opcodes.ARETURN);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static org.objectweb.asm.Handle groovyIndyBsm(final boolean foreign) {
        return new org.objectweb.asm.Handle(
            Opcodes.H_INVOKESTATIC,
            foreign ? "sample/FakeIndyBootstrap" : "org/codehaus/groovy/vmplugin/v8/IndyInterface",
            "bootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;I)"
                + "Ljava/lang/invoke/CallSite;",
            false);
    }

    private static byte[] indyInterceptor(final String owner, final String value, final boolean customGetRequest,
        final boolean extraUnsafeIndy, final int requestFlags, final boolean foreignBsm) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] { "groovy/lang/GroovyObject", "grails/web/api/ServletAttributes" });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        final var getRequest = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getRequest.visitCode();
        if (customGetRequest) {
            getRequest.visitInsn(Opcodes.ACONST_NULL);
            getRequest.visitInsn(Opcodes.ARETURN);
        } else {
            getRequest.visitVarInsn(Opcodes.ALOAD, 0);
            getRequest.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
                "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
            getRequest.visitInsn(Opcodes.ARETURN);
        }
        getRequest.visitMaxs(0, 0);
        getRequest.visitEnd();

        final var bsm = groovyIndyBsm(foreignBsm);
        final var before = writer.visitMethod(Opcodes.ACC_PUBLIC, "before", "()Z", null, null);
        before.visitCode();
        before.visitVarInsn(Opcodes.ALOAD, 0);
        before.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", requestFlags);
        before.visitLdcInsn("evidence");
        before.visitLdcInsn(value);
        before.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "setAttribute", 0);
        before.visitInsn(Opcodes.POP);
        if (extraUnsafeIndy) {
            before.visitVarInsn(Opcodes.ALOAD, 0);
            before.visitLdcInsn("sideEffect");
            before.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/lang/String;)Ljava/lang/Object;",
                bsm, "retain", 2);
            before.visitInsn(Opcodes.POP);
        }
        before.visitInsn(Opcodes.ICONST_1);
        before.visitInsn(Opcodes.IRETURN);
        before.visitMaxs(0, 0);
        before.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] indyControllerAction(final String owner, final String value, final boolean customRender,
        final boolean strayBooleanCast, final int renderFlags) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object",
            new String[] {
                "groovy/lang/GroovyObject",
                "grails/artefact/controller/support/ResponseRenderer",
                "grails/web/api/ServletAttributes",
                "grails/artefact/Controller"
            });
        final var ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        final var getRequest = writer.visitMethod(Opcodes.ACC_PUBLIC, "getRequest",
            "()Ljakarta/servlet/http/HttpServletRequest;", null, null);
        getRequest.visitCode();
        getRequest.visitVarInsn(Opcodes.ALOAD, 0);
        getRequest.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/web/api/ServletAttributes$Trait$Helper",
            "getRequest", "(Lgrails/web/api/ServletAttributes;)Ljakarta/servlet/http/HttpServletRequest;", false);
        getRequest.visitInsn(Opcodes.ARETURN);
        getRequest.visitMaxs(0, 0);
        getRequest.visitEnd();

        final var handlerGetter = writer.visitMethod(Opcodes.ACC_PUBLIC, "getExceptionHandlerMethodFor",
            "(Ljava/lang/Class;)Ljava/lang/reflect/Method;", null, null);
        handlerGetter.visitCode();
        handlerGetter.visitVarInsn(Opcodes.ALOAD, 0);
        handlerGetter.visitVarInsn(Opcodes.ALOAD, 1);
        handlerGetter.visitMethodInsn(Opcodes.INVOKESTATIC, "grails/artefact/Controller$Trait$Helper",
            "getExceptionHandlerMethodFor",
            "(Lgrails/artefact/Controller;Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        handlerGetter.visitInsn(Opcodes.ARETURN);
        handlerGetter.visitMaxs(0, 0);
        handlerGetter.visitEnd();

        final var renderMethod = writer.visitMethod(Opcodes.ACC_PUBLIC, "render", "(Ljava/util/Map;)V", null, null);
        renderMethod.visitCode();
        if (customRender) {
            renderMethod.visitInsn(Opcodes.RETURN);
        } else {
            renderMethod.visitVarInsn(Opcodes.ALOAD, 0);
            renderMethod.visitVarInsn(Opcodes.ALOAD, 1);
            renderMethod.visitMethodInsn(Opcodes.INVOKESTATIC,
                "grails/artefact/controller/support/ResponseRenderer$Trait$Helper", "render",
                "(Lgrails/artefact/controller/support/ResponseRenderer;Ljava/util/Map;)V", false);
            renderMethod.visitInsn(Opcodes.RETURN);
        }
        renderMethod.visitMaxs(0, 0);
        renderMethod.visitEnd();

        final var bsm = groovyIndyBsm(false);
        final var action = writer.visitMethod(Opcodes.ACC_PUBLIC, "evidenceAction", "()Ljava/lang/Object;", null, null);
        action.visitAnnotation("Lgrails/web/Action;", true).visitEnd();
        action.visitCode();
        final var tryStart = new org.objectweb.asm.Label();
        final var tryEnd = new org.objectweb.asm.Label();
        final var catchLabel = new org.objectweb.asm.Label();
        final var handledDone = new org.objectweb.asm.Label();
        final var notFound = new org.objectweb.asm.Label();
        final var trueLabel = new org.objectweb.asm.Label();
        final var falseLabel = new org.objectweb.asm.Label();
        final var condMerge = new org.objectweb.asm.Label();
        final var wrapLabel = new org.objectweb.asm.Label();
        final var invokeMerge = new org.objectweb.asm.Label();
        action.visitTryCatchBlock(tryStart, tryEnd, catchLabel, "java/lang/Exception");

        action.visitLabel(tryStart);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 6);
        action.visitLdcInsn("ALLOWED_METHODS_HANDLED");
        action.visitInvokeDynamicInsn("invoke", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
            bsm, "getAttribute", 0);
        action.visitInvokeDynamicInsn("cast", "(Ljava/lang/Object;)Z", bsm, "()", 0);
        action.visitJumpInsn(Opcodes.IFNE, handledDone);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInvokeDynamicInsn("getProperty", "(L" + owner + ";)Ljava/lang/Object;", bsm, "request", 6);
        action.visitLdcInsn("ALLOWED_METHODS_HANDLED");
        action.visitLdcInsn("evidenceAction");
        action.visitInvokeDynamicInsn("invoke",
            "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", bsm, "setAttribute", 0);
        action.visitInsn(Opcodes.POP);
        action.visitLabel(handledDone);

        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInsn(Opcodes.ICONST_4);
        action.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_0);
        action.visitLdcInsn("text");
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_1);
        action.visitLdcInsn(value);
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_2);
        action.visitLdcInsn("contentType");
        action.visitInsn(Opcodes.AASTORE);
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_3);
        action.visitLdcInsn("text/plain");
        action.visitInsn(Opcodes.AASTORE);
        action.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "createMap", "([Ljava/lang/Object;)Ljava/util/Map;", false);
        action.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/util/Map;)Ljava/lang/Object;",
            bsm, "render", renderFlags);
        action.visitVarInsn(Opcodes.ASTORE, 1);
        if (strayBooleanCast) {
            action.visitVarInsn(Opcodes.ALOAD, 1);
            action.visitInvokeDynamicInsn("cast", "(Ljava/lang/Object;)Z", bsm, "()", 0);
            action.visitInsn(Opcodes.POP);
        }
        action.visitLabel(tryEnd);
        action.visitVarInsn(Opcodes.ALOAD, 1);
        action.visitInsn(Opcodes.ARETURN);

        action.visitLabel(catchLabel);
        action.visitVarInsn(Opcodes.ASTORE, 2);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitInvokeDynamicInsn("getProperty", "(Ljava/lang/Exception;)Ljava/lang/Object;", bsm, "class", 0);
        action.visitInvokeDynamicInsn("invoke", "(L" + owner + ";Ljava/lang/Object;)Ljava/lang/Object;",
            bsm, "getExceptionHandlerMethodFor", 2);
        action.visitInvokeDynamicInsn("cast", "(Ljava/lang/Object;)Ljava/lang/reflect/Method;", bsm, "()", 0);
        action.visitVarInsn(Opcodes.ASTORE, 3);
        action.visitVarInsn(Opcodes.ALOAD, 3);
        action.visitInvokeDynamicInsn("cast", "(Ljava/lang/reflect/Method;)Z", bsm, "()", 0);
        action.visitJumpInsn(Opcodes.IFEQ, notFound);
        action.visitVarInsn(Opcodes.ALOAD, 3);
        action.visitVarInsn(Opcodes.ALOAD, 0);
        action.visitInsn(Opcodes.ACONST_NULL);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitMethodInsn(Opcodes.INVOKESTATIC, "org/codehaus/groovy/runtime/ScriptBytecodeAdapter",
            "compareIdentical", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
        action.visitJumpInsn(Opcodes.IFNE, trueLabel);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitTypeInsn(Opcodes.INSTANCEOF, "[Ljava/lang/Object;");
        action.visitJumpInsn(Opcodes.IFEQ, falseLabel);
        action.visitLabel(trueLabel);
        action.visitInsn(Opcodes.ICONST_1);
        action.visitJumpInsn(Opcodes.GOTO, condMerge);
        action.visitLabel(falseLabel);
        action.visitInsn(Opcodes.ICONST_0);
        action.visitLabel(condMerge);
        action.visitJumpInsn(Opcodes.IFEQ, wrapLabel);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitInvokeDynamicInsn("cast", "(Ljava/lang/Exception;)[Ljava/lang/Object;", bsm, "()", 0);
        action.visitJumpInsn(Opcodes.GOTO, invokeMerge);
        action.visitLabel(wrapLabel);
        action.visitInsn(Opcodes.ICONST_1);
        action.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        action.visitInsn(Opcodes.DUP);
        action.visitInsn(Opcodes.ICONST_0);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitInsn(Opcodes.AASTORE);
        action.visitLabel(invokeMerge);
        action.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
            "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        action.visitInsn(Opcodes.ARETURN);
        action.visitLabel(notFound);
        action.visitVarInsn(Opcodes.ALOAD, 2);
        action.visitInsn(Opcodes.ATHROW);
        action.visitMaxs(0, 0);
        action.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void inRequest(final Class<?> owner, final java.lang.reflect.Method method) throws Exception {
        inNonServletRequest(() -> assertEquals("v1", method.invoke(owner.getConstructor().newInstance())));
    }

    private static Class<?> load(final byte[] original) {
        return new ClassLoader(GrailsRequestExecutionTest.class.getClassLoader()) {
            Class<?> create() {
                final byte[] code = GrailsRequestExecution.instrument(original);
                return defineClass(null, code, 0, code.length);
            }
        }.create();
    }

    private static byte[] service(final String message, final String other) {
        return service(message, other, "");
    }

    private static byte[] service(final String message, final String other, final String kind) {
        return fixture("sample/SampleService", message, other, kind);
    }

    private static byte[] fixture(final String owner, final String message, final String other, final String kind) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        if (kind.equals("field")) {
            writer.visitField(Opcodes.ACC_STATIC, "cache", "Ljava/lang/String;", null, null).visitEnd();
        }
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        for (final String name : new String[]{"message", "other"}) {
            final var method = writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()Ljava/lang/String;", null, null);
            if (kind.equals("annotation")) {
                method.visitAnnotation("Lorg/springframework/cache/annotation/Cacheable;", true).visitEnd();
            }
            method.visitCode();
            method.visitLdcInsn(name.equals("message") ? message : other);
            if (kind.equals("field")) {
                method.visitInsn(Opcodes.DUP);
                method.visitFieldInsn(Opcodes.PUTSTATIC, owner, "cache", "Ljava/lang/String;");
            }
            if (kind.equals("helper")) {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "sample/Holder", "store",
                    "(Ljava/lang/String;)Ljava/lang/String;", false);
            }
            method.visitInsn(Opcodes.ARETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
}

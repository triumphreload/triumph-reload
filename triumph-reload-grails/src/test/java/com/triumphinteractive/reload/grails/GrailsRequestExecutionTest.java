package com.triumphinteractive.reload.grails;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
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
        final var config = new org.codehaus.groovy.control.CompilerConfiguration();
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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("render");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("getExceptionHandlerMethodFor");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(2);
        sites.visitLdcInsn("class");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("setAttribute");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("request");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("render");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("render");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("getAttribute");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(2);
        sites.visitLdcInsn("request");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("render");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("setAttribute");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("getAttribute");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(2);
        sites.visitLdcInsn("request");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("setAttribute");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("request");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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

        final var sites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$createCallSiteArray_1", "([Ljava/lang/String;)V", null, null);
        sites.visitCode();
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(0);
        sites.visitLdcInsn("render");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitVarInsn(Opcodes.ALOAD, 0);
        sites.visitLdcInsn(1);
        sites.visitLdcInsn("mutateStaticCache");
        sites.visitInsn(Opcodes.AASTORE);
        sites.visitInsn(Opcodes.RETURN);
        sites.visitMaxs(0, 0);
        sites.visitEnd();

        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();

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
        final var getSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "$getCallSiteArray",
            "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getSites.visitCode();
        getSites.visitInsn(Opcodes.ACONST_NULL);
        getSites.visitInsn(Opcodes.ARETURN);
        getSites.visitMaxs(0, 0);
        getSites.visitEnd();
        final var createSites = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "$createCallSiteArray_1",
            "([Ljava/lang/String;)V", null, null);
        createSites.visitCode();
        createSites.visitVarInsn(Opcodes.ALOAD, 0);
        createSites.visitInsn(Opcodes.ICONST_0);
        createSites.visitLdcInsn("render");
        createSites.visitInsn(Opcodes.AASTORE);
        createSites.visitInsn(Opcodes.RETURN);
        createSites.visitMaxs(0, 0);
        createSites.visitEnd();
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
        final var getCallSiteArray = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
            "$getCallSiteArray", "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", null, null);
        getCallSiteArray.visitCode();
        getCallSiteArray.visitInsn(Opcodes.ACONST_NULL);
        getCallSiteArray.visitInsn(Opcodes.ARETURN);
        getCallSiteArray.visitMaxs(0, 0);
        getCallSiteArray.visitEnd();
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

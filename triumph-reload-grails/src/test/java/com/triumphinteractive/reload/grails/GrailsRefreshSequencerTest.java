package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.grails.core.DefaultGrailsControllerClass;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.PropertyValues;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.MergedBeanDefinitionPostProcessor;
import org.springframework.beans.factory.config.SmartInstantiationAwareBeanPostProcessor;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.ChildBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AliasFor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.SimpleApplicationEventMulticaster;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.ApplicationObjectSupport;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.reload.FrameworkAppendConstructor;
import org.springframework.reload.FrameworkAppendHelper;
import org.springframework.reload.FrameworkAppendLifecycle;
import org.springframework.reload.FrameworkCallableConstructorProcessor;
import org.springframework.reload.FrameworkFieldAliasConstructor;
import org.springframework.reload.FrameworkFieldCache;
import org.springframework.reload.FrameworkFieldConstructorProcessor;
import org.springframework.reload.FrameworkFinalCallback;
import org.springframework.reload.FrameworkHelperConstructor;
import org.springframework.reload.FrameworkJdkCloseConstructor;
import org.springframework.reload.FrameworkLifecycleParent;
import org.springframework.reload.FrameworkPrepareChild;
import org.springframework.reload.FrameworkRelayConstructorProcessor;
import org.springframework.reload.FrameworkReturnedAliasConstructor;
import org.springframework.reload.FrameworkUnknownReceiverConstructor;
import org.springframework.reload.FrameworkValueOfConstructor;
import org.springframework.reload.FrameworkValueOfHelper;
import org.springframework.reload.FrameworkValueOfLifecycle;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.context.support.WebApplicationObjectSupport;
import com.triumphinteractive.reload.agent.DefinedClassBytes;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class GrailsRefreshSequencerTest {
    @AfterEach
    void clearRememberedControllerBytes() {
        GrailsRefreshSequencer.clearPreviousClassBytes();
    }

    @Test
    void classifiesEveryConventionalArtefactLocation() {
        assertEquals(GrailsArtefactType.CONTROLLER, ArtefactClassifier.classify(Path.of("grails-app/controllers/demo/BookController.groovy")));
        assertEquals(GrailsArtefactType.SERVICE, ArtefactClassifier.classify(Path.of("grails-app/services/demo/BookService.groovy")));
        assertEquals(GrailsArtefactType.DOMAIN, ArtefactClassifier.classify(Path.of("grails-app/domain/demo/Book.groovy")));
        assertEquals(GrailsArtefactType.TAGLIB, ArtefactClassifier.classify(Path.of("grails-app/taglib/demo/BookTagLib.groovy")));
        assertEquals(GrailsArtefactType.COMMAND, ArtefactClassifier.classify(Path.of("grails-app/commands/demo/ProbeCommand.groovy")));
        assertEquals(GrailsArtefactType.COMMAND, ArtefactClassifier.classify(Path.of("grails-app/commands/demo/ProbeCommand.java")));
        assertEquals(GrailsArtefactType.OTHER, ArtefactClassifier.classify(Path.of("grails-app/commands/demo/notes.txt")));
        assertEquals(GrailsArtefactType.URL_MAPPINGS, ArtefactClassifier.classify(Path.of("grails-app/controllers/UrlMappings.groovy")));
        assertEquals(GrailsArtefactType.INTERCEPTOR, ArtefactClassifier.classify(Path.of("grails-app/controllers/demo/AuthInterceptor.groovy")));
        assertEquals(GrailsArtefactType.VIEW, ArtefactClassifier.classify(Path.of("grails-app/views/book/show.gsp")));
        assertEquals(GrailsArtefactType.BOOTSTRAP, ArtefactClassifier.classify(
            Path.of("grails-app/init/demo/BootStrap.groovy")));
        assertEquals(GrailsArtefactType.OTHER, ArtefactClassifier.classify(
            Path.of("grails-app\\init\\demo\\BootStrap.java")));
        assertEquals(GrailsArtefactType.OTHER, ArtefactClassifier.classify(
            Path.of("grails-app/init/demo/Application.java")));
        assertEquals(GrailsArtefactType.OTHER, ArtefactClassifier.classify(
            Path.of("grails-app/init/demo/Other.groovy")));
        assertEquals(GrailsArtefactType.OTHER, ArtefactClassifier.classify(Path.of("src/main/groovy/demo/Command.groovy")));
        assertTrue(GrailsRefreshSequencer.refreshedByTriumph(Path.of("grails-app/controllers/demo/BookController.groovy")));
        assertTrue(GrailsRefreshSequencer.refreshedByTriumph(Path.of("grails-app/init/demo/BootStrap.groovy")));
        assertTrue(GrailsRefreshSequencer.refreshedByTriumph(Path.of("grails-app/views/book/show.gsp")));
        assertTrue(GrailsRefreshSequencer.refreshedByTriumph(Path.of("grails-app/i18n/messages.properties")));
        assertFalse(GrailsRefreshSequencer.refreshedByTriumph(Path.of("grails-app/views/book/show.gson")));
        assertFalse(GrailsRefreshSequencer.refreshedByTriumph(Path.of("src/main/resources/watched/app.css")));
    }

    @Test
    void classifiesNestedUrlMappingsByFileNameBeforeControllerLocation() {
        final Path path = Path.of(
            "samples/grails-scale/grails-app/controllers/com/triumphinteractive/reload/samples/grailsscale/UrlMappings.groovy");

        final GrailsArtefactType type = ArtefactClassifier.classify(path);

        assertEquals(GrailsArtefactType.URL_MAPPINGS, type);
        assertNotEquals(GrailsArtefactType.CONTROLLER, type);
        assertTrue(GrailsReloadPolicies.forType(type, false).requiresContextRebuild());
    }

    @Test
    void ordersLoadedArtefactsByDependencyDirectionAndClassName() {
        final List<GrailsRefreshSequencer.ChangedArtefact> ordered = GrailsRefreshSequencer.orderedLoadedArtefacts(List.of(
            artefact("grails-app/controllers/demo/ZuluInterceptor.groovy", GrailsArtefactType.INTERCEPTOR, ZuluInterceptor.class, false, false),
            artefact("grails-app/services/demo/ZuluService.groovy", GrailsArtefactType.SERVICE, ZuluService.class, false, false),
            artefact("grails-app/controllers/demo/UrlMappings.groovy", GrailsArtefactType.URL_MAPPINGS, ZuluMappings.class, false, false),
            artefact("grails-app/taglib/demo/AlphaTagLib.groovy", GrailsArtefactType.TAGLIB, AlphaTagLib.class, false, false),
            artefact("grails-app/domain/demo/AlphaDomain.groovy", GrailsArtefactType.DOMAIN, AlphaDomain.class, false, false),
            artefact("grails-app/controllers/demo/AlphaController.groovy", GrailsArtefactType.CONTROLLER, AlphaController.class, false, false),
            artefact("grails-app/services/demo/AlphaService.groovy", GrailsArtefactType.SERVICE, AlphaService.class, false, false),
            artefact("src/main/groovy/demo/Other.groovy", GrailsArtefactType.OTHER, Other.class, false, false)
        ));

        assertEquals(List.of(
            AlphaDomain.class,
            AlphaService.class,
            ZuluService.class,
            AlphaController.class,
            ZuluInterceptor.class,
            AlphaTagLib.class,
            ZuluMappings.class,
            Other.class
        ), ordered.stream().map(GrailsRefreshSequencer.ChangedArtefact::loadedClass).toList());
    }

    @Test
    void refreshesDependenciesBeforeDependentsAndRemovesMetaClassesLast() {
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/controllers/demo/AlphaController.groovy", GrailsArtefactType.CONTROLLER, AlphaController.class, false, false),
            artefact("grails-app/services/demo/ZuluService.groovy", GrailsArtefactType.SERVICE, ZuluService.class, false, false),
            artefact("grails-app/services/demo/AlphaService.groovy", GrailsArtefactType.SERVICE, AlphaService.class, false, false),
            artefact("grails-app/controllers/demo/ZuluInterceptor.groovy", GrailsArtefactType.INTERCEPTOR, ZuluInterceptor.class, false, false)
        ), runtime);

        assertFalse(report.contextRebuildRequired());
        assertFalse(report.degraded());
        assertTrue(report.failedSteps().isEmpty());
        assertEquals(List.of(
            "inform:AlphaService", "inform:ZuluService", "inform:AlphaController", "inform:ZuluInterceptor",
            "remove:AlphaService", "remove:ZuluService", "remove:AlphaController", "remove:ZuluInterceptor"
        ), runtime.invocations);
    }

    @Test
    void postRedefinitionControllerBodyRequiresRebuildWithoutPartialServiceRefresh() {
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refreshAfterRedefinition(
            List.of(
                artefact("grails-app/services/demo/AlphaService.java",
                    GrailsArtefactType.SERVICE, AlphaService.class, false, false),
                artefact("grails-app/controllers/demo/AlphaController.java",
                    GrailsArtefactType.CONTROLLER, AlphaController.class, false, false)),
            runtime);

        assertFalse(report.degraded());
        assertTrue(report.contextRebuildRequired());
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);

        final FakeRuntime normalRuntime = new FakeRuntime();
        new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/services/demo/AlphaService.java",
                GrailsArtefactType.SERVICE, AlphaService.class, false, false),
            artefact("grails-app/controllers/demo/AlphaController.java",
                GrailsArtefactType.CONTROLLER, AlphaController.class, false, false)), normalRuntime);
        assertEquals(List.of(
            "inform:AlphaService", "inform:AlphaController",
            "remove:AlphaService", "remove:AlphaController"
        ), normalRuntime.invocations);
    }

    @Test
    void postRedefinitionSkipsTagLibPluginNotificationButEvictsTagCaches() {
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refreshAfterRedefinition(
            List.of(artefact("grails-app/taglib/demo/AlphaTagLib.java",
                GrailsArtefactType.TAGLIB, AlphaTagLib.class, false, false)), runtime);

        assertFalse(report.degraded());
        assertEquals(List.of("evict", "remove:AlphaTagLib"), runtime.invocations);
    }

    @Test
    void everyDomainChangeRequiresContextRebuildWithoutPartialRuntimeCalls() {
        for (final boolean structural : List.of(false, true)) {
            for (final boolean newlyCreated : List.of(false, true)) {
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(List.of(
                    artefact("grails-app/domain/demo/Book.groovy", GrailsArtefactType.DOMAIN,
                        newlyCreated ? null : AlphaDomain.class, structural, newlyCreated)
                ), runtime);
                assertTrue(report.contextRebuildRequired());
                assertFalse(report.jvmRestartRequired());
                assertTrue(runtime.invocations.isEmpty());
            }
        }
    }

    @Test
    void everyBootstrapEditRequiresContextRebuildWithoutPartialRuntimeCalls() {
        for (final boolean structural : List.of(false, true)) {
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(List.of(
                artefact("grails-app/init/demo/BootStrap.groovy", GrailsArtefactType.OTHER,
                    AlphaService.class, structural, false)
            ), runtime);

            assertTrue(report.contextRebuildRequired());
            assertFalse(report.jvmRestartRequired());
            assertTrue(runtime.invocations.isEmpty());
        }
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("retainedEnhancedRedefinitionBoundaries")
    void retainedEnhancedRedefinitionBoundariesFailUpwardBeforeGrailsRuntimeMutation(
        final String boundary,
        final Path path,
        final GrailsArtefactType type,
        final boolean structural,
        final boolean requiresJvmRestart
    ) {
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(
            List.of(artefact(path.toString(), type, AlphaService.class, structural, false)), runtime);

        assertTrue(report.contextRebuildRequired(), boundary);
        assertEquals(requiresJvmRestart, report.jvmRestartRequired(), boundary);
        assertTrue(runtime.invocations.isEmpty(), boundary);
        assertTrue(report.steps().getLast().contains(requiresJvmRestart
            ? "JVM restart required" : "context rebuild required"), boundary);
    }

    private static Stream<Arguments> retainedEnhancedRedefinitionBoundaries() {
        return Stream.of(
            boundary("configuration", "grails-app/conf/application.groovy", GrailsArtefactType.OTHER, true, false),
            boundary("Groovy structural change", "grails-app/services/demo/BookService.groovy", GrailsArtefactType.SERVICE,
                true, false),
            boundary("command", "grails-app/commands/demo/BookCommand.groovy", GrailsArtefactType.COMMAND, true, false),
            boundary("interceptor", "grails-app/controllers/demo/AuthInterceptor.groovy", GrailsArtefactType.INTERCEPTOR,
                true, false),
            boundary("URL mappings", "grails-app/controllers/UrlMappings.groovy", GrailsArtefactType.URL_MAPPINGS,
                true, false),
            boundary("GORM domain or mapping", "grails-app/domain/demo/Book.groovy", GrailsArtefactType.DOMAIN, true, false)
        );
    }

    private static Arguments boundary(
        final String name,
        final String path,
        final GrailsArtefactType type,
        final boolean structural,
        final boolean requiresJvmRestart
    ) {
        return Arguments.of(name, Path.of(path), type, structural, requiresJvmRestart);
    }

    @Test
    void structuralGroovyTagLibAndInterceptorAfterRedefinitionRequireContextRebuild() {
        for (final GrailsRefreshSequencer.ChangedArtefact changed : List.of(
            artefact("grails-app/taglib/demo/AlphaTagLib.groovy",
                GrailsArtefactType.TAGLIB, AlphaTagLib.class, true, false),
            artefact("grails-app/controllers/demo/ZuluInterceptor.groovy",
                GrailsArtefactType.INTERCEPTOR, ZuluInterceptor.class, true, false))) {
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(changed), runtime);

            assertTrue(report.contextRebuildRequired(), changed.path()::toString);
            assertTrue(runtime.invocations.stream().noneMatch(step -> step.startsWith("recreate")),
                runtime.invocations::toString);
        }
    }

    @Test
    void newArtefactAlwaysRequiresRebuild() {
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/controllers/demo/BookController.groovy", GrailsArtefactType.CONTROLLER, AlphaController.class, false, true)
        ), runtime);

        assertTrue(report.contextRebuildRequired());
        assertTrue(runtime.invocations.isEmpty());
    }

    @Test
    void viewOnlyChangeThatClearsNoCacheIsReportedDegraded() {
        final GrailsRuntime runtime = new FakeRuntime() {
            @Override
            public GrailsOperationResult evictTemplateCaches() {
                return GrailsOperationResult.completed(0);
            }
        };

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(
            List.of(new GrailsRefreshSequencer.ChangedArtefact(
                Path.of("grails-app/views/book/show.gsp"), GrailsArtefactType.VIEW, String.class, false, false)),
            runtime);

        assertTrue(report.degraded(), "eviction that cleared nothing must not report a clean refresh");
        assertFalse(report.failedSteps().isEmpty());
    }

    @Test
    void viewOnlyChangeEvictsOnlyTemplateCaches() {
        final FakeRuntime runtime = new FakeRuntime();
        new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/views/book/show.gsp", GrailsArtefactType.VIEW, null, false, false)
        ), runtime);

        assertEquals(List.of("evict"), runtime.invocations);
    }

    @Test
    void nonStructuralControllerBodyRequiresContextRebuild() {
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(
                artefact("grails-app/controllers/demo/CustomerController.groovy",
                    GrailsArtefactType.CONTROLLER, AlphaController.class, false, false)),
                runtime);

        assertFalse(report.degraded());
        assertTrue(report.contextRebuildRequired());
        assertFalse(runtime.invocations.contains("refresh"), runtime.invocations::toString);
        assertFalse(runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
            runtime.invocations::toString);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void bodyOnlyMetadataGetterChangeMustNotLeaveGrailsServingTheOldValue() {
        for (final String changedGetter : List.of("getDefaultAction", "getNamespace")) {
            MetadataController.defaultAction = "index";
            MetadataController.namespace = "old";
            final byte[] original = ControllerRefreshEvidence.resourceBytes(MetadataController.class);
            final String previousValue = changedGetter.equals("getDefaultAction") ? "index" : "old";
            GrailsRefreshSequencer.rememberPreviousClassBytes(MetadataController.class,
                ControllerRefreshEvidence.returningConstant(original, changedGetter, previousValue));
            final MetadataCachingRuntime runtime = MetadataCachingRuntime.primed(MetadataController.class);
            if (changedGetter.equals("getDefaultAction")) {
                MetadataController.defaultAction = "show";
            } else {
                MetadataController.namespace = "admin";
            }
            try {
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/MetadataController.groovy",
                        GrailsArtefactType.CONTROLLER, MetadataController.class, false, false)), runtime);

                assertFalse(report.degraded(), changedGetter + " " + report.failedSteps());
                assertTrue(report.contextRebuildRequired(), changedGetter);
                assertTrue(runtime.invocations.isEmpty(), changedGetter + " " + runtime.invocations);
                assertEquals("index", runtime.servedDefaultAction(),
                    changedGetter + ": existing singleton must keep the cached default action");
                assertEquals("old", runtime.servedNamespace(),
                    changedGetter + ": existing singleton must keep the cached namespace");
            } finally {
                MetadataController.defaultAction = "index";
                MetadataController.namespace = "old";
            }
        }
    }

    @Test
    void postRedefinitionHandlerRefreshesStaleMetadataAndRebuildsForUnchangedGetter() {
        MetadataController.defaultAction = "index";
        MetadataController.namespace = "old";
        GrailsRefreshSequencer.rememberPreviousClassBytes(MetadataController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(MetadataController.class), "getDefaultAction", "index"));
        final MetadataCachingRuntime stale = MetadataCachingRuntime.primed(MetadataController.class);
        MetadataController.defaultAction = "show";
        try {
            final PostRedefinitionOutcome staleOutcome = handler(stale).afterRedefinition(List.of(Path.of(
                "grails-app/controllers/demo/MetadataController.groovy")));

            assertFalse(staleOutcome.success(), staleOutcome::detail);
            assertTrue(staleOutcome.contextRebuildRequired(), staleOutcome::detail);
            assertTrue(stale.invocations().isEmpty(), staleOutcome::detail);
            assertEquals("index", stale.servedDefaultAction(), staleOutcome::detail);
            assertEquals("old", stale.servedNamespace(), staleOutcome::detail);
        } finally {
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MetadataController.defaultAction = "index";
            MetadataController.namespace = "old";
        }

        GrailsRefreshSequencer.rememberPreviousClassBytes(MetadataController.class,
            ControllerRefreshEvidence.snapshotBytes(MetadataController.class));
        final MetadataCachingRuntime unchanged = MetadataCachingRuntime.primed(MetadataController.class);
        final PostRedefinitionOutcome unchangedOutcome = handler(unchanged).afterRedefinition(List.of(Path.of(
            "grails-app/controllers/demo/MetadataController.groovy")));

        assertFalse(unchangedOutcome.success(), unchangedOutcome::detail);
        assertTrue(unchangedOutcome.contextRebuildRequired(), unchangedOutcome::detail);
        assertTrue(unchanged.invocations().isEmpty(), unchangedOutcome::detail);
        assertEquals("index", unchanged.servedDefaultAction());
        assertEquals("old", unchanged.servedNamespace());
    }

    @Test
    void metadataDecisionMustNotExecuteApplicationCode() {
        CountingMetadataController.calls.clear();
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/CountingMetadataController.groovy",
                GrailsArtefactType.CONTROLLER, CountingMetadataController.class, false, false)), runtime);

        assertFalse(report.degraded(), report.failedSteps()::toString);
        assertTrue(report.contextRebuildRequired());
        assertTrue(CountingMetadataController.calls.isEmpty(),
            () -> "preflight executed application code: " + CountingMetadataController.calls);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void staticGetScopeChangeMustNotSkipNotification() {
        ScopeController.scope = "singleton";
        final DefaultGrailsControllerClass cached = new DefaultGrailsControllerClass(ScopeController.class);
        assertEquals("singleton", cached.getScope(), "registration must cache the initial scope");
        ScopeController.scope = "prototype";
        assertEquals("singleton", cached.getScope(), "DefaultGrailsControllerClass must keep the cached scope");
        assertEquals("prototype", new DefaultGrailsControllerClass(ScopeController.class).getScope(),
            "a fresh registration must observe the singleton-to-prototype change");
        ScopeController.calls.clear();
        final ScopeCachingRuntime runtime = new ScopeCachingRuntime("singleton");

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ScopeController.groovy",
                GrailsArtefactType.CONTROLLER, ScopeController.class, false, false)), runtime);

        assertFalse(report.degraded(), report.failedSteps()::toString);
        assertTrue(report.contextRebuildRequired());
        assertTrue(ScopeController.calls.isEmpty(),
            () -> "scope comparison executed application code: " + ScopeController.calls);
        assertTrue(runtime.invocations().isEmpty(), runtime.invocations()::toString);
        assertEquals("singleton", runtime.servedScope(),
            "existing singleton must keep the cached scope");
    }

    @Test
    void constantGetScopeIsNotAReasonUntilItsBytecodeChanges() {
        GrailsRefreshSequencer.rememberPreviousClassBytes(ConstantScopeController.class,
            ControllerRefreshEvidence.snapshotBytes(ConstantScopeController.class));
        final ScopeCachingRuntime unchanged = new ScopeCachingRuntime("prototype");
        final GrailsRefreshSequencer.RefreshReport skipped = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ConstantScopeController.groovy",
                GrailsArtefactType.CONTROLLER, ConstantScopeController.class, false, false)), unchanged);
        assertTrue(skipped.contextRebuildRequired());
        assertFalse(unchanged.invocations().stream().anyMatch(step -> step.startsWith("inform")),
            unchanged.invocations()::toString);

        GrailsRefreshSequencer.rememberPreviousClassBytes(ConstantScopeController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(ConstantScopeController.class), "getScope", "singleton"));
        final ScopeCachingRuntime changed = new ScopeCachingRuntime("singleton");
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ConstantScopeController.groovy",
                GrailsArtefactType.CONTROLLER, ConstantScopeController.class, false, false)), changed);
        assertTrue(report.contextRebuildRequired());
        assertTrue(changed.invocations().isEmpty(), changed.invocations()::toString);
        assertEquals("singleton", changed.servedScope(),
            "existing singleton must keep the cached scope");
    }

    @Test
    void ordinaryActionBodyAndEvidenceRequireContextRebuild() {
        MetadataController.defaultAction = "index";
        MetadataController.namespace = "old";
        GrailsRefreshSequencer.rememberPreviousClassBytes(MetadataController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(MetadataController.class), "evidence", "controller-v0"));
        final MetadataCachingRuntime runtime = MetadataCachingRuntime.primed(MetadataController.class);

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/MetadataController.groovy",
                GrailsArtefactType.CONTROLLER, MetadataController.class, false, false)), runtime);

        assertFalse(report.degraded());
        assertTrue(report.contextRebuildRequired(), report.steps()::toString);
        assertFalse(runtime.invocations.stream().anyMatch(step -> step.startsWith("inform")),
            runtime.invocations::toString);
        assertEquals("index", runtime.servedDefaultAction());
        assertEquals("old", runtime.servedNamespace());
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void beanPostProcessorCachedHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = HelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            proveNoopProcessorSkipsHelper(type, original, current, instrumentation);
            proveCachingProcessorRebuilds(type, original, current, instrumentation);
            proveUnreadableProcessorListRebuilds(type, original, current, instrumentation);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                InterfaceAfterCaptureProcessor.class);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                InterfaceBeforeCaptureProcessor.class);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                InterfaceInstantiationCaptureProcessor.class);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                AfterInstantiationCaptureProcessor.class);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                PropertiesCaptureProcessor.class);
            proveCapturedProcessorRebuilds(type, original, current, instrumentation,
                ConsumerCaptureProcessor.class);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            HelperController.calls.clear();
            CachingHelperProcessor.runs = 0;
        }
    }

    @Test
    void externalValueOfToStringRequiresContextRebuild() throws Exception {
        proveStaleProcessor(ValueOfEvidenceProcessor.class);
    }

    @Test
    void aliasThroughFieldRequiresContextRebuild() throws Exception {
        proveStaleProcessor(FieldAliasEvidenceProcessor.class);
    }

    @Test
    void arrayElementAliasRequiresContextRebuild() throws Exception {
        proveStaleProcessor(ArrayElementEvidenceProcessor.class);
    }

    @Test
    void requireNonNullToStringRequiresContextRebuild() throws Exception {
        proveStaleProcessor(RequireNonNullEvidenceProcessor.class);
    }

    @Test
    void singletonListAliasRequiresContextRebuild() throws Exception {
        proveStaleProcessor(SingletonListEvidenceProcessor.class);
    }

    @Test
    void overriddenHelperCaptureRequiresContextRebuild() throws Exception {
        proveStaleProcessor(OverriddenHelperCaptureProcessor.class);
    }

    @Test
    void proxyInstanceofRequiresContextRebuild() throws Exception {
        final Class<?> type = ProxyHostController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("proxyMarkerProcessor",
            new RootBeanDefinition(ProxyInstanceProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(ProxyEvidenceController.class);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("proxyEvidenceController", controller);
        try {
            context.refresh();
            final ProxyEvidenceController existing = context.getBean(ProxyEvidenceController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("new", new ProxyEvidenceController().message());
            assertEquals("old", existing.served());
            ProxyHostController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ProxyHostController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(ProxyHostController.calls.isEmpty(),
                () -> "classification called application code: " + ProxyHostController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ProxyEvidenceController().message());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ProxyHostController.calls.clear();
        }
    }

    @Test
    void customMulticasterCachesHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = MulticasterController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "served"), methodBody(current, "served"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("applicationEventMulticaster",
            new RootBeanDefinition(CachingMulticaster.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("multicasterController", controller);
        try {
            context.refresh();
            final MulticasterController existing = context.getBean(MulticasterController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new MulticasterController().served());
            MulticasterController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MulticasterController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(MulticasterController.calls.isEmpty(), MulticasterController.calls::toString);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new MulticasterController().served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MulticasterController.calls.clear();
        }
    }

    @Test
    void supplierBackedFrameworkTypeRequiresContextRebuild() throws Exception {
        final Class<?> type = MulticasterController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "served"), methodBody(current, "served"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final AtomicInteger supplierCalls = new AtomicInteger();
        context.registerBeanDefinition("applicationEventMulticaster",
            new RootBeanDefinition(SimpleApplicationEventMulticaster.class, () -> {
                supplierCalls.incrementAndGet();
                return new CachingMulticaster();
            }));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("multicasterController", controller);
        try {
            context.refresh();
            final MulticasterController existing = context.getBean(MulticasterController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new MulticasterController().served());
            MulticasterController.calls.clear();
            factory.arm();
            final int supplierCallsBefore = supplierCalls.get();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MulticasterController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(supplierCallsBefore, supplierCalls.get());
            assertTrue(MulticasterController.calls.isEmpty(), MulticasterController.calls::toString);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new MulticasterController().served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MulticasterController.calls.clear();
        }
    }

    @Test
    void unsafeArgumentAliasRequiresContextRebuild() throws Exception {
        installNativeUnsafeAlias();
        proveStaleProcessor(UnsafeAliasProcessor.class);
    }

    @Test
    void hierarchyOverrideCachesHelperRequiresContextRebuild() throws Exception {
        proveStaleProcessor(HierarchyCaptureLeaf.class);
    }

    @Test
    void earlyReferenceCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = EarlyActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        factory.setAllowCircularReferences(true);
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("earlyCacheProcessor", new RootBeanDefinition(EarlyCacheProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        controller.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_BY_TYPE);
        context.registerBeanDefinition("earlyActionController", controller);
        final RootBeanDefinition peer = new RootBeanDefinition(EarlyPeer.class);
        peer.setScope(BeanDefinition.SCOPE_SINGLETON);
        peer.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
        context.registerBeanDefinition("earlyPeer", peer);
        try {
            context.refresh();
            final EarlyActionController existing = context.getBean(EarlyActionController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new EarlyActionController().action());
            EarlyActionController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/EarlyActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(EarlyActionController.calls.isEmpty(), EarlyActionController.calls::toString);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            EarlyActionController.calls.clear();
        }
    }

    @Test
    void determineCandidateConstructorsCachesEvidenceRequiresContextRebuild() throws Exception {
        proveStaleProcessor(CandidateConstructorProcessor.class);
    }

    @Test
    void predictBeanTypeCachesEvidenceRequiresContextRebuild() throws Exception {
        final Class<?> type = StaleEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition(
            "predictBeanTypeProcessor", new RootBeanDefinition(PredictBeanTypeEvidenceProcessor.class));
        final RootBeanDefinition peer = new RootBeanDefinition(PredictBeanTypePeer.class);
        peer.setScope(BeanDefinition.SCOPE_SINGLETON);
        peer.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
        context.registerBeanDefinition("predictBeanTypePeer", peer);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("staleEvidenceController", controller);
        try {
            context.refresh();
            final StaleEvidenceController existing = context.getBean(StaleEvidenceController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            StaleEvidenceController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/StaleEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(StaleEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + StaleEvidenceController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StaleEvidenceController.calls.clear();
        }
    }

    @Test
    void constructorHelperCapturesEvidenceRequiresContextRebuild() throws Exception {
        final Class<?> processor = excludedConstructorHelperProcessor();
        assertEquals("org.springframework.reload", processor.getPackageName());
        proveStaleProcessor(processor);
    }

    @Test
    void callableReferenceCachesHelperRequiresContextRebuild() throws Exception {
        assertEquals("org.springframework.reload", FrameworkCallableConstructorProcessor.class.getPackageName());
        proveStaleProcessor(FrameworkCallableConstructorProcessor.class);
    }

    @Test
    void excludedRelayCachesHelperRequiresContextRebuild() throws Exception {
        assertEquals("org.springframework.reload", FrameworkRelayConstructorProcessor.class.getPackageName());
        proveStaleProcessor(FrameworkRelayConstructorProcessor.class);
    }

    @Test
    void excludedFieldCacheCachesHelperRequiresContextRebuild() throws Exception {
        assertEquals("org.springframework.reload", FrameworkFieldConstructorProcessor.class.getPackageName());
        assertEquals("org.springframework.reload", FrameworkFieldCache.class.getPackageName());
        proveStaleProcessor(FrameworkFieldConstructorProcessor.class);
    }

    @Test
    void supplierCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = SuppliedActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "supply"), methodBody(current, "supply"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(
            SuppliedActionController.class, SuppliedActionController::supply);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(null, definition.getInitMethodName());
        context.registerBeanDefinition("suppliedActionController", definition);
        SuppliedActionController.supplied = 0;
        try {
            context.refresh();
            assertTrue(SuppliedActionController.supplied > 0);
            final SuppliedActionController existing = context.getBean(SuppliedActionController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            final int supplied = SuppliedActionController.supplied;
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new SuppliedActionController().action());
            SuppliedActionController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SuppliedActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(supplied, SuppliedActionController.supplied);
            assertTrue(SuppliedActionController.calls.isEmpty(), SuppliedActionController.calls::toString);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SuppliedActionController.calls.clear();
            SuppliedActionController.supplied = 0;
        }
    }

    @Test
    void catchHandlerCaptureRequiresContextRebuild() throws Exception {
        proveStaleProcessor(CatchEvidenceProcessor.class);
    }

    @Test
    void overriddenCaptureRequiresContextRebuild() throws Exception {
        proveStaleProcessor(OverrideEvidenceProcessor.class);
    }

    private static void proveStaleProcessor(final Class<?> processorType) throws Exception {
        final Class<?> type = StaleEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("staleProcessor", new RootBeanDefinition(processorType));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("staleEvidenceController", controller);
        try {
            context.refresh();
            final StaleEvidenceController existing = context.getBean(StaleEvidenceController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served(), processorType::getSimpleName);
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served(), processorType::getSimpleName);
            StaleEvidenceController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/StaleEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(StaleEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + StaleEvidenceController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertTrue(report.contextRebuildRequired(),
                () -> processorType.getSimpleName() + " " + report.steps());
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StaleEvidenceController.calls.clear();
        }
    }

    private static void proveNoopProcessorSkipsHelper(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation
    ) throws Exception {
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("noopHelperProcessor", new RootBeanDefinition(NoopHelperProcessor.class));
        context.registerBeanDefinition("helperController", new RootBeanDefinition(type));
        try {
            context.refresh();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            HelperController.calls.clear();
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original), "without registry");
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original, new GuardedBeanFactory()),
                "empty factory");
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory), () -> {
                final StringBuilder names = new StringBuilder();
                for (final BeanPostProcessor processor : factory.getBeanPostProcessors()) {
                    names.append(processor.getClass().getName()).append('\n');
                }
                names.append("defs=");
                for (final String beanName : factory.getBeanDefinitionNames()) {
                    names.append(beanName).append(':')
                        .append(factory.getBeanDefinition(beanName).getBeanClassName()).append('\n');
                }
                return names.toString();
            });
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/services/demo/HelperService.groovy",
                    GrailsArtefactType.SERVICE, type, false, false)), runtime);

            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertFalse(report.contextRebuildRequired(), report.steps()::toString);
            assertEquals(List.of("remove:HelperController"), runtime.invocations);
        } finally {
            factory.disarm();
            context.close();
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    private static void proveCachingProcessorRebuilds(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation
    ) throws Exception {
        instrumentation.redefineClasses(new ClassDefinition(type, original));
        publishDefined(type, original);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("cachingHelperProcessor",
            new RootBeanDefinition(CachingHelperProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("helperController", controller);
        CachingHelperProcessor.runs = 0;
        try {
            context.refresh();
            final HelperController existing = context.getBean(HelperController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            final int runs = CachingHelperProcessor.runs;
            assertTrue(runs > 0);
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            HelperController.calls.clear();
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(runs, CachingHelperProcessor.runs);
            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachingHelperProcessor.runs = 0;
        }
    }

    private static void proveCapturedProcessorRebuilds(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation,
        final Class<?> processorType
    ) throws Exception {
        instrumentation.redefineClasses(new ClassDefinition(type, original));
        publishDefined(type, original);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("captureProcessor", new RootBeanDefinition(processorType));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("helperController", controller);
        try {
            context.refresh();
            final HelperController existing = context.getBean(HelperController.class);
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertNotEquals("new", existing.served(), processorType::getSimpleName);
            HelperController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertEquals("new", existing.helper());
            assertNotEquals("new", existing.served(), processorType::getSimpleName);
            assertTrue(report.contextRebuildRequired(),
                () -> processorType.getSimpleName() + " " + report.steps());
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    private static void proveUnreadableProcessorListRebuilds(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation
    ) throws Exception {
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        factory.armProcessorFailure();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        publishDefined(type, current);
        GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
        HelperController.calls.clear();
        try {
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void stringConcatNamespaceRecipeChangeMustStillNotify() {
        ConcatNamespaceController.calls.clear();
        final byte[] current = ControllerRefreshEvidence.resourceBytes(ConcatNamespaceController.class);
        GrailsRefreshSequencer.rememberPreviousClassBytes(ConcatNamespaceController.class,
            replaceBootstrapPrefix(current, "getNamespace", "new-", "old-"));
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ConcatNamespaceController.groovy",
                GrailsArtefactType.CONTROLLER, ConcatNamespaceController.class, false, false)), runtime);

        assertTrue(report.contextRebuildRequired(), report.steps()::toString);
        assertTrue(ConcatNamespaceController.calls.isEmpty(),
            () -> "decision executed application code: " + ConcatNamespaceController.calls);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void missingPreviousMetadataGetterBytesMustNotify() {
        for (final Class<?> type : List.of(
            ConstantDefaultActionController.class,
            ConstantNamespaceController.class,
            ConstantScopeController.class
        )) {
            GrailsRefreshSequencer.clearPreviousClassBytes();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/" + type.getSimpleName() + ".groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(report.degraded(), type.getSimpleName() + " " + report.failedSteps());
            assertTrue(report.contextRebuildRequired(), type.getSimpleName() + " " + report.steps());
            assertTrue(runtime.invocations.isEmpty(),
                () -> type.getSimpleName() + " must not notify, invocations=" + runtime.invocations);
        }
    }

    @Test
    void metadataGetterHelperChangeMustNotify() {
        DelegatingDefaultActionController.calls.clear();
        GrailsRefreshSequencer.rememberPreviousClassBytes(DelegatingDefaultActionController.class,
            ControllerRefreshEvidence.returningConstant(
                ControllerRefreshEvidence.resourceBytes(DelegatingDefaultActionController.class),
                "actionName", "index"));
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/DelegatingDefaultActionController.groovy",
                GrailsArtefactType.CONTROLLER, DelegatingDefaultActionController.class, false, false)), runtime);

        assertTrue(report.contextRebuildRequired());
        assertTrue(DelegatingDefaultActionController.calls.isEmpty(),
            () -> "decision executed application code: " + DelegatingDefaultActionController.calls);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void applicationHelperCalledFromNamespaceMustNotLeaveCachedNamespace() {
        NamespaceSource.value = "old";
        final MetadataCachingRuntime runtime = MetadataCachingRuntime.primed(ExternalNamespaceController.class);
        assertEquals("old", runtime.servedNamespace());
        NamespaceSource.value = "new";
        assertEquals("new", ExternalNamespaceController.getNamespace());
        assertEquals("old", runtime.servedNamespace(), "Grails keeps the namespace read at registration");
        GrailsRefreshSequencer.rememberPreviousClassBytes(ExternalNamespaceController.class,
            ControllerRefreshEvidence.snapshotBytes(ExternalNamespaceController.class));
        ExternalNamespaceController.calls.clear();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ExternalNamespaceController.groovy",
                GrailsArtefactType.CONTROLLER, ExternalNamespaceController.class, false, false)), runtime);

        assertTrue(report.contextRebuildRequired(), report.steps()::toString);
        assertFalse(report.degraded(), report.failedSteps()::toString);
        assertEquals("old", runtime.servedNamespace(),
            () -> "cached namespace must stay old, invocations=" + runtime.invocations());
        assertTrue(runtime.invocations().isEmpty(), runtime.invocations()::toString);
        assertTrue(ExternalNamespaceController.calls.isEmpty(),
            () -> "decision called application code: " + ExternalNamespaceController.calls);
    }

    @Test
    void reflectiveNamespaceEvidenceChangeMustNotify() {
        final Class<?> type = ReflectionNamespaceController.class;
        final byte[] current = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "evidence", "old");
        final org.grails.core.DefaultGrailsControllerClass observed = new org.grails.core.DefaultGrailsControllerClass(type);
        assertEquals("new", observed.getNamespace());
        ReflectionNamespaceController.calls.clear();
        GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
        final MetadataCachingRuntime runtime = MetadataCachingRuntime.registered(type, "old");
        assertEquals("old", runtime.servedNamespace(), "registration keeps the namespace read before the edit");

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/ReflectionNamespaceController.groovy",
                GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

        assertTrue(report.contextRebuildRequired(), report.steps()::toString);
        assertFalse(report.degraded(), report.failedSteps()::toString);
        assertEquals("old", runtime.servedNamespace(),
            () -> "cached namespace must stay old, invocations=" + runtime.invocations());
        assertTrue(runtime.invocations().isEmpty(), runtime.invocations()::toString);
        assertTrue(ReflectionNamespaceController.calls.isEmpty(),
            () -> "classification called application code: " + ReflectionNamespaceController.calls);
    }

    @Test
    void metadataGetterIncrementOperandChangeMustNotify() {
        IncrementNamespaceController.calls.clear();
        GrailsRefreshSequencer.rememberPreviousClassBytes(IncrementNamespaceController.class,
            rewriteIinc(ControllerRefreshEvidence.resourceBytes(IncrementNamespaceController.class),
                "getNamespace", 1, 2));
        final FakeRuntime runtime = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/IncrementNamespaceController.groovy",
                GrailsArtefactType.CONTROLLER, IncrementNamespaceController.class, false, false)), runtime);

        assertTrue(report.contextRebuildRequired());
        assertTrue(IncrementNamespaceController.calls.isEmpty(),
            () -> "decision executed application code: " + IncrementNamespaceController.calls);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    @Test
    void bodyOnlyInterceptorStillNotifiesPlugins() {
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(
                artefact("grails-app/controllers/demo/ZuluInterceptor.groovy",
                    GrailsArtefactType.INTERCEPTOR, ZuluInterceptor.class, false, false)),
                runtime);
        assertFalse(report.degraded());
        assertEquals(List.of("inform:ZuluInterceptor", "remove:ZuluInterceptor"), runtime.invocations,
            "unchanged constructors can call helpers whose changed bodies rebuild matcher state");
    }

    @Test
    void bodyOnlySkipsApplicationRefreshAndStructuralInPlaceBatchStillRefreshes() {
        final FakeRuntime bodyOnly = new FakeRuntime();

        final GrailsRefreshSequencer.RefreshReport bodyReport = new GrailsRefreshSequencer().refreshAfterRedefinition(
            List.of(
                artefact("grails-app/services/demo/AlphaService.java",
                    GrailsArtefactType.SERVICE, AlphaService.class, false, false),
                artefact("grails-app/controllers/demo/ZuluInterceptor.groovy",
                    GrailsArtefactType.INTERCEPTOR, ZuluInterceptor.class, false, false),
                artefact("grails-app/taglib/demo/AlphaTagLib.java",
                    GrailsArtefactType.TAGLIB, AlphaTagLib.class, false, false)),
            bodyOnly);

        assertFalse(bodyReport.degraded());
        assertFalse(bodyReport.contextRebuildRequired());
        assertFalse(bodyOnly.invocations.contains("refresh"));
        assertEquals(List.of(
            "inform:ZuluInterceptor", "evict",
            "remove:AlphaService", "remove:ZuluInterceptor", "remove:AlphaTagLib"
        ), bodyOnly.invocations);

        // A structural view does not require a context rebuild. Paired with a body-only service
        // the batch stays in place, and the structural flag still requests handler re-initialisation.
        final FakeRuntime structural = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport structuralReport = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(
                artefact("grails-app/views/book/show.gsp", GrailsArtefactType.VIEW, null, true, false),
                artefact("grails-app/services/demo/AlphaService.java",
                    GrailsArtefactType.SERVICE, AlphaService.class, false, false)),
            structural);

        assertFalse(structuralReport.contextRebuildRequired());
        assertTrue(structural.invocations.contains("refresh"));
        assertEquals(List.of("refresh", "evict", "remove:AlphaService"),
            structural.invocations);

        // Newly created artefacts require a context rebuild. Refreshing them in place would mutate
        // the serving context before replacement, so they still do not call refreshApplication.
        final FakeRuntime created = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport createdReport = new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/controllers/demo/BookController.groovy",
                GrailsArtefactType.CONTROLLER, AlphaController.class, false, true)),
            created);

        assertTrue(createdReport.contextRebuildRequired());
        assertFalse(created.invocations.contains("refresh"));
        assertTrue(created.invocations.isEmpty());
    }

    @Test
    void reportsDegradedRefreshAndContinuesRemainingSteps() {
        final FakeRuntime runtime = new FakeRuntime();
        runtime.refreshResult = GrailsOperationResult.failed("refresh unavailable");

        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer().refresh(List.of(
            artefact("grails-app/views/book/show.gsp", GrailsArtefactType.VIEW, null, true, false),
            artefact("grails-app/services/demo/AlphaService.groovy",
                GrailsArtefactType.SERVICE, AlphaService.class, false, false)
        ), runtime);

        assertTrue(report.degraded());
        assertEquals(1, report.failedSteps().size());
        assertTrue(report.failedSteps().getFirst().contains("refresh application"));
        assertEquals(List.of("inform:AlphaService", "refresh", "evict", "remove:AlphaService"), runtime.invocations);
    }

    @Test
    void companionObjectValueOfMustRequestContextRebuild() throws Exception {
        final Class<?> type = CompanionObjectController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        CompanionObjectController.self = null;
        final CompanionObjectController existing = new CompanionObjectController();
        CompanionObjectController.self = existing;
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            ControllerRefreshEvidence.rememberCompanionSnapshots(type);
            final CompanionObjectController fresh = new CompanionObjectController();
            CompanionObjectController.self = fresh;
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            CompanionObjectController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CompanionObjectController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(CompanionObjectController.calls.isEmpty(),
                () -> "classification called application code: " + CompanionObjectController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CompanionObjectController.calls.clear();
            CompanionObjectController.self = null;
        }
    }

    @Test
    void smartInitializingSingletonRequiresContextRebuild() throws Exception {
        final Class<?> type = SingletonCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final SingletonCallbackController existing = new SingletonCallbackController();
        existing.afterSingletonsInstantiated();
        assertEquals("old", existing.cached());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        assertEquals(methodBody(original, "afterSingletonsInstantiated"),
            methodBody(current, "afterSingletonsInstantiated"),
            "afterSingletonsInstantiated must stay unchanged");
        assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
            "only index() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final SingletonCallbackController fresh = new SingletonCallbackController();
            fresh.afterSingletonsInstantiated();
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            SingletonCallbackController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SingletonCallbackController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(SingletonCallbackController.calls.isEmpty(),
                () -> "classification called application code: " + SingletonCallbackController.calls);
            assertEquals("old", existing.cached());
            assertEquals("new", fresh.cached());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SingletonCallbackController.calls.clear();
        }
    }

    @Test
    void inheritedMarkerFieldMustRequestContextRebuild() throws Exception {
        final Class<?> type = InheritedMarkerController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final InheritedMarkerController existing = new InheritedMarkerController();
        existing.peer = existing;
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals("", methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet stays on the superclass");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final InheritedMarkerController fresh = new InheritedMarkerController();
            fresh.peer = fresh;
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            InheritedMarkerController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InheritedMarkerController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(InheritedMarkerController.calls.isEmpty(),
                () -> "classification called application code: " + InheritedMarkerController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InheritedMarkerController.calls.clear();
        }
    }

    @Test
    void catchTypeHoldingControllerMustRequestContextRebuild() throws Exception {
        final Class<?> type = CatchHolderController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final CatchHolderController existing = new CatchHolderController();
        existing.afterPropertiesSet();
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final CatchHolderController fresh = new CatchHolderController();
            fresh.afterPropertiesSet();
            assertEquals(existing.index(), fresh.index());
            CatchHolderController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CatchHolderController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(CatchHolderController.calls.isEmpty(),
                () -> "classification called application code: " + CatchHolderController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CatchHolderController.calls.clear();
        }
    }

    @Test
    void frameworkLifecycleCallbackMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkCallbackController existing = new FrameworkCallbackController();
        existing.initApplicationContext();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "initApplicationContext"), methodBody(current, "initApplicationContext"),
            "initApplicationContext must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkCallbackController fresh = new FrameworkCallbackController();
            fresh.initApplicationContext();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkCallbackController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkCallbackController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkCallbackController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkCallbackController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkCallbackController.calls.clear();
        }
    }

    @Test
    void companionObjectConvertOfStaticSelfMustRequestContextRebuild() throws Exception {
        final Class<?> type = ObjectConvertController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        ObjectConvertController.self = null;
        final ObjectConvertController existing = new ObjectConvertController();
        ObjectConvertController.self = existing;
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            ControllerRefreshEvidence.rememberCompanionSnapshots(type);
            final ObjectConvertController fresh = new ObjectConvertController();
            ObjectConvertController.self = fresh;
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            ObjectConvertController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ObjectConvertController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(ObjectConvertController.calls.isEmpty(),
                () -> "classification called application code: " + ObjectConvertController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ObjectConvertController.calls.clear();
            ObjectConvertController.self = null;
        }
    }

    @Test
    void explicitIllegalArgumentAndJoinMustRequestContextRebuild() throws Exception {
        final Class<?> type = ExplicitJoinCatchController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ExplicitJoinCatchController existing = new ExplicitJoinCatchController();
        existing.afterPropertiesSet();
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final ExplicitJoinCatchController fresh = new ExplicitJoinCatchController();
            fresh.afterPropertiesSet();
            assertEquals(existing.index(), fresh.index());
            ExplicitJoinCatchController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ExplicitJoinCatchController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(ExplicitJoinCatchController.calls.isEmpty(),
                () -> "classification called application code: " + ExplicitJoinCatchController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ExplicitJoinCatchController.calls.clear();
        }
    }

    @Test
    void frameworkParentSetApplicationContextMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkParentCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            final FrameworkParentCallbackController existing = new FrameworkParentCallbackController();
            existing.setApplicationContext(context);
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initApplicationContext"), methodBody(current, "initApplicationContext"),
                "initApplicationContext must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                final FrameworkParentCallbackController fresh = new FrameworkParentCallbackController();
                fresh.setApplicationContext(context);
                assertEquals("old", existing.index());
                assertEquals("new", fresh.index());
                FrameworkParentCallbackController.calls.clear();
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/FrameworkParentCallbackController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(FrameworkParentCallbackController.calls.isEmpty(),
                    () -> "classification called application code: " + FrameworkParentCallbackController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                FrameworkParentCallbackController.calls.clear();
            }
        }
    }

    @Test
    void webApplicationObjectSupportCallbackMustRequestContextRebuild() throws Exception {
        final Class<?> type = WebApplicationCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        try (GenericWebApplicationContext context = new GenericWebApplicationContext()) {
            context.refresh();
            final WebApplicationCallbackController existing = new WebApplicationCallbackController();
            existing.setApplicationContext(context);
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initApplicationContext"), methodBody(current, "initApplicationContext"),
                "initApplicationContext must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                final WebApplicationCallbackController fresh = new WebApplicationCallbackController();
                fresh.setApplicationContext(context);
                assertEquals("old", existing.index());
                assertEquals("new", fresh.index());
                WebApplicationCallbackController.calls.clear();
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/WebApplicationCallbackController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(WebApplicationCallbackController.calls.isEmpty(),
                    () -> "classification called application code: " + WebApplicationCallbackController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                WebApplicationCallbackController.calls.clear();
            }
        }
    }

    @Test
    void applicationObjectSupportSuperCallbackMustRequestContextRebuild() throws Exception {
        final Class<?> type = ApplicationObjectSupportCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        try (GenericWebApplicationContext context = new GenericWebApplicationContext()) {
            context.refresh();
            final ApplicationObjectSupportCallbackController existing = new ApplicationObjectSupportCallbackController();
            existing.setApplicationContext(context);
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initApplicationContext"), methodBody(current, "initApplicationContext"),
                "initApplicationContext must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                final ApplicationObjectSupportCallbackController fresh = new ApplicationObjectSupportCallbackController();
                fresh.setApplicationContext(context);
                assertEquals("old", existing.index());
                assertEquals("new", fresh.index());
                ApplicationObjectSupportCallbackController.calls.clear();
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/ApplicationObjectSupportCallbackController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(ApplicationObjectSupportCallbackController.calls.isEmpty(),
                    () -> "classification called application code: " + ApplicationObjectSupportCallbackController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                ApplicationObjectSupportCallbackController.calls.clear();
            }
        }
    }

    @Test
    void frameworkConstructorHelpersMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkHelperCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkHelperCallbackController existing = new FrameworkHelperCallbackController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "message", "new");
        assertNotEquals(methodBody(original, "message"), methodBody(current, "message"),
            "only message() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkHelperCallbackController fresh = new FrameworkHelperCallbackController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkHelperCallbackController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkHelperCallbackController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkHelperCallbackController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkHelperCallbackController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkHelperCallbackController.calls.clear();
        }
    }

    @Test
    void superPrepareToStringMustRequestContextRebuild() throws Exception {
        final Class<?> type = SuperPrepareController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final SuperPrepareController existing = new SuperPrepareController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final SuperPrepareController fresh = new SuperPrepareController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            SuperPrepareController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SuperPrepareController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(SuperPrepareController.calls.isEmpty(),
                () -> "classification called application code: " + SuperPrepareController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SuperPrepareController.calls.clear();
        }
    }

    @Test
    void frameworkValueOfConstructorMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkValueOfController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkValueOfController existing = new FrameworkValueOfController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkValueOfController fresh = new FrameworkValueOfController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkValueOfController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkValueOfController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkValueOfController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkValueOfController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkValueOfController.calls.clear();
        }
    }

    @Test
    void frameworkLifecycleValueOfMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkLifecycleValueOfController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkLifecycleValueOfController existing = new FrameworkLifecycleValueOfController();
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkLifecycleValueOfController fresh = new FrameworkLifecycleValueOfController();
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkLifecycleValueOfController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            assertTrue(FrameworkLifecycleValueOfController.calls.isEmpty(),
                () -> "predicates called application code: " + FrameworkLifecycleValueOfController.calls);
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkLifecycleValueOfController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkLifecycleValueOfController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkLifecycleValueOfController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkLifecycleValueOfController.calls.clear();
        }
    }

    @Test
    void frameworkLifecycleAppendMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkLifecycleAppendController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkLifecycleAppendController existing = new FrameworkLifecycleAppendController();
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkLifecycleAppendController fresh = new FrameworkLifecycleAppendController();
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkLifecycleAppendController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            assertTrue(FrameworkLifecycleAppendController.calls.isEmpty(),
                () -> "predicates called application code: " + FrameworkLifecycleAppendController.calls);
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkLifecycleAppendController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkLifecycleAppendController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkLifecycleAppendController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkLifecycleAppendController.calls.clear();
        }
    }

    @Test
    void frameworkLifecycleHelperValueOfMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkLifecycleHelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkLifecycleHelperController existing = new FrameworkLifecycleHelperController();
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkLifecycleHelperController fresh = new FrameworkLifecycleHelperController();
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkLifecycleHelperController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkLifecycleHelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkLifecycleHelperController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkLifecycleHelperController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkLifecycleHelperController.calls.clear();
        }
    }

    @Test
    void frameworkConstructorAppendMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkAppendController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkAppendController existing = new FrameworkAppendController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkAppendController fresh = new FrameworkAppendController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkAppendController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkAppendController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkAppendController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkAppendController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkAppendController.calls.clear();
        }
    }

    @Test
    void frameworkHelperAppendMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkAppendHelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkAppendHelperController existing = new FrameworkAppendHelperController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkAppendHelperController fresh = new FrameworkAppendHelperController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkAppendHelperController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkAppendHelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkAppendHelperController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkAppendHelperController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkAppendHelperController.calls.clear();
        }
    }

    @Test
    void frameworkFieldAliasMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkFieldAliasController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkFieldAliasController existing = new FrameworkFieldAliasController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkFieldAliasController fresh = new FrameworkFieldAliasController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkFieldAliasController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkFieldAliasController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkFieldAliasController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkFieldAliasController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkFieldAliasController.calls.clear();
        }
    }

    @Test
    void frameworkIndyConstructorMustRequestContextRebuild() throws Exception {
        assertIndyRebuild(FrameworkIndyControllers.constructorController(), false);
    }

    @Test
    void frameworkIndyHelperMustRequestContextRebuild() throws Exception {
        assertIndyRebuild(FrameworkIndyControllers.helperController(), false);
    }

    @Test
    void frameworkIndyLifecycleMustRequestContextRebuild() throws Exception {
        assertIndyRebuild(FrameworkIndyControllers.lifecycleController(), true);
    }

    @Test
    void spelValueFieldMustRequestContextRebuild() throws Exception {
        final Class<?> type = SpelValueController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final SpelValueController existing = new SpelValueController();
        existing.rememberInjection();
        assertEquals("old", existing.index());
        final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final SpelValueController fresh = new SpelValueController();
            fresh.rememberInjection();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            SpelValueController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SpelValueController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(SpelValueController.calls.isEmpty(),
                () -> "classification called application code: " + SpelValueController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SpelValueController.calls.clear();
        }
    }

    @Test
    void whitespaceSpelValueFieldMustRequestContextRebuild() throws Exception {
        final Class<?> type = WhitespaceSpelController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(type.getClassLoader());
        final AnnotationConfigApplicationContext existingContext = openSpelContext(type);
        try {
            final WhitespaceSpelController existing = existingContext.getBean(WhitespaceSpelController.class);
            assertEquals("old", existing.index());
            final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
            assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
                "toString must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                try (AnnotationConfigApplicationContext freshContext = openSpelContext(type)) {
                    final WhitespaceSpelController fresh = freshContext.getBean(WhitespaceSpelController.class);
                    assertEquals("old", existing.index());
                    assertEquals("new", fresh.index());
                }
                WhitespaceSpelController.calls.clear();
                assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
                assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
                assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/WhitespaceSpelController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(WhitespaceSpelController.calls.isEmpty(),
                    () -> "classification called application code: " + WhitespaceSpelController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                WhitespaceSpelController.calls.clear();
            }
        } finally {
            existingContext.close();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    @Test
    void reflectiveSpelValueFieldMustRequestContextRebuild() throws Exception {
        final Class<?> type = ReflectiveSpelController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(type.getClassLoader());
        final AnnotationConfigApplicationContext existingContext = openSpelContext(type);
        try {
            final ReflectiveSpelController existing = existingContext.getBean(ReflectiveSpelController.class);
            assertEquals("old", existing.index());
            final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
            assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
                "toString must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                try (AnnotationConfigApplicationContext freshContext = openSpelContext(type)) {
                    final ReflectiveSpelController fresh = freshContext.getBean(ReflectiveSpelController.class);
                    assertEquals("old", existing.index());
                    assertEquals("new", fresh.index());
                }
                ReflectiveSpelController.calls.clear();
                assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
                assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
                assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/ReflectiveSpelController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(ReflectiveSpelController.calls.isEmpty(),
                    () -> "classification called application code: " + ReflectiveSpelController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                ReflectiveSpelController.calls.clear();
            }
        } finally {
            existingContext.close();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    @Test
    void propertyAccessSpelFieldMustRequestContextRebuild() throws Exception {
        final Class<?> type = PropertyAccessSpelController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(type.getClassLoader());
        final AnnotationConfigApplicationContext existingContext = openPropertyAccessContext();
        try {
            final PropertyAccessSpelController existing = existingContext.getBean(PropertyAccessSpelController.class);
            assertEquals("old", existing.index());
            final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
            assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
                "toString must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                try (AnnotationConfigApplicationContext freshContext = openPropertyAccessContext()) {
                    final PropertyAccessSpelController fresh =
                        freshContext.getBean(PropertyAccessSpelController.class);
                    assertEquals("old", existing.index());
                    assertEquals("new", fresh.index());
                }
                PropertyAccessSpelController.calls.clear();
                assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
                assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
                assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/PropertyAccessSpelController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(PropertyAccessSpelController.calls.isEmpty(),
                    () -> "classification called application code: " + PropertyAccessSpelController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                PropertyAccessSpelController.calls.clear();
            }
        } finally {
            existingContext.close();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    @Test
    void constructorSpelParameterMustRequestContextRebuild() throws Exception {
        final Class<?> type = ConstructorSpelController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(type.getClassLoader());
        final AnnotationConfigApplicationContext existingContext = openSpelContext(type);
        try {
            final ConstructorSpelController existing = existingContext.getBean(ConstructorSpelController.class);
            assertEquals("old", existing.index());
            final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
            assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
                "toString must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                try (AnnotationConfigApplicationContext freshContext = openSpelContext(type)) {
                    final ConstructorSpelController fresh = freshContext.getBean(ConstructorSpelController.class);
                    assertEquals("old", existing.index());
                    assertEquals("new", fresh.index());
                }
                ConstructorSpelController.calls.clear();
                assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
                assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
                assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/ConstructorSpelController.groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                assertTrue(ConstructorSpelController.calls.isEmpty(),
                    () -> "classification called application code: " + ConstructorSpelController.calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                ConstructorSpelController.calls.clear();
            }
        } finally {
            existingContext.close();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    @Test
    void autowiredFieldServiceEvidenceBodyStillSkipsContextRebuild() throws Exception {
        final Class<?> type = AutowiredEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            AutowiredEvidenceController.calls.clear();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/services/demo/AutowiredEvidenceService.groovy",
                    GrailsArtefactType.SERVICE, type, false, false)), runtime);

            assertTrue(AutowiredEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + AutowiredEvidenceController.calls);
            assertFalse(report.contextRebuildRequired(), report.steps()::toString);
            assertEquals(List.of("remove:AutowiredEvidenceController"), runtime.invocations);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            AutowiredEvidenceController.calls.clear();
        }
    }

    @Test
    void metaAnnotatedValueMustRequestContextRebuild() throws Exception {
        assertInjectedEvidenceRequestsRebuild(MetaValueController.class, "MetaValueController");
    }

    @Test
    void annotationDefaultValueMustRequestContextRebuild() throws Exception {
        assertInjectedEvidenceRequestsRebuild(DefaultedEvidenceController.class, "DefaultedEvidenceController");
    }

    @Test
    void literalValueServiceEvidenceBodyStillSkipsContextRebuild() throws Exception {
        assertEvidenceBodySkips(LiteralValueController.class, "LiteralValueController");
    }

    @Test
    void placeholderValueServiceEvidenceBodyStillSkipsContextRebuild() throws Exception {
        assertEvidenceBodySkips(PlaceholderValueController.class, "PlaceholderValueController");
    }

    @Test
    void systemPropertyInitializerRequiresContextRebuild() throws Exception {
        final Class<?> type = SystemPropertyEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final Properties previousProperties = System.getProperties();
        final Properties installed = new Properties(previousProperties) {
            @Override
            public String getProperty(final String key) {
                if ("reload.evidence".equals(key)) {
                    SystemPropertyEvidenceController.propertyReads.incrementAndGet();
                    return SystemPropertyEvidenceController.evidence();
                }
                return super.getProperty(key);
            }
        };
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            System.setProperties(installed);
            final SystemPropertyEvidenceController existing = new SystemPropertyEvidenceController();
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final SystemPropertyEvidenceController fresh = new SystemPropertyEvidenceController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            SystemPropertyEvidenceController.calls.clear();
            SystemPropertyEvidenceController.propertyReads.set(0);
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SystemPropertyEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, SystemPropertyEvidenceController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(SystemPropertyEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + SystemPropertyEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            System.setProperties(previousProperties);
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SystemPropertyEvidenceController.calls.clear();
            SystemPropertyEvidenceController.propertyReads.set(0);
        }
    }

    @Test
    void threadGroupActiveCountRequiresContextRebuild() throws Exception {
        final EvidenceThreadGroup group = new EvidenceThreadGroup();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread thread = new Thread(group, () -> {
            try {
                proveThreadGroupActiveCount();
            } catch (final Throwable thrown) {
                failure.set(thrown);
            }
        }, "active-count-evidence");
        thread.start();
        thread.join();
        final Throwable thrown = failure.get();
        if (thrown instanceof Exception exception) {
            throw exception;
        }
        if (thrown instanceof Error error) {
            throw error;
        }
        if (thrown != null) {
            throw new AssertionError(thrown);
        }
    }

    private static void proveThreadGroupActiveCount() throws Exception {
        final Class<?> type = ActiveCountEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final ActiveCountEvidenceController existing = new ActiveCountEvidenceController();
        assertEquals("1", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", ActiveCountEvidenceController.evidence());
            final ActiveCountEvidenceController fresh = new ActiveCountEvidenceController();
            assertEquals("1", existing.index());
            assertEquals("2", fresh.index());
            ActiveCountEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ActiveCountEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(ActiveCountEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + ActiveCountEvidenceController.calls);
            assertEquals("1", existing.index());
            assertEquals("2", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ActiveCountEvidenceController.calls.clear();
        }
    }

    @Test
    void objectsCompareRequiresContextRebuild() throws Exception {
        final Class<?> type = ComparatorEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        ComparatorEvidenceController.source = new EvidenceComparator();
        final ComparatorEvidenceController existing = new ComparatorEvidenceController();
        assertEquals("0", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", ComparatorEvidenceController.evidence());
            final ComparatorEvidenceController fresh = new ComparatorEvidenceController();
            assertEquals("0", existing.index());
            assertEquals("1", fresh.index());
            ComparatorEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ComparatorEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(ComparatorEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + ComparatorEvidenceController.calls);
            assertEquals("0", existing.index());
            assertEquals("1", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ComparatorEvidenceController.calls.clear();
            ComparatorEvidenceController.source = null;
        }
    }

    @Test
    void intSupplierRequiresContextRebuild() throws Exception {
        final Class<?> type = IntSupplierEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        IntSupplierEvidenceController.provider = new EvidenceIntSupplier();
        final IntSupplierEvidenceController existing = new IntSupplierEvidenceController();
        assertEquals("1", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", IntSupplierEvidenceController.evidence());
            final IntSupplierEvidenceController fresh = new IntSupplierEvidenceController();
            assertEquals("1", existing.index());
            assertEquals("2", fresh.index());
            IntSupplierEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/IntSupplierEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(IntSupplierEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + IntSupplierEvidenceController.calls);
            assertEquals("1", existing.index());
            assertEquals("2", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            IntSupplierEvidenceController.calls.clear();
            IntSupplierEvidenceController.provider = null;
        }
    }

    @Test
    void interfaceListAddRequiresContextRebuild() throws Exception {
        final Class<?> type = ListAddEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        ListAddEvidenceController.source = new EvidenceList();
        final ListAddEvidenceController existing = new ListAddEvidenceController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", ListAddEvidenceController.evidence());
            final ListAddEvidenceController fresh = new ListAddEvidenceController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            ListAddEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ListAddEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(ListAddEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + ListAddEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ListAddEvidenceController.calls.clear();
            ListAddEvidenceController.source = null;
        }
    }

    @Test
    void mutableListFieldAddRequiresContextRebuild() throws Exception {
        final Class<?> type = MutableAllocatedListController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        MutableAllocatedListMutator.install();
        final MutableAllocatedListController existing = new MutableAllocatedListController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", MutableAllocatedListController.evidence());
            final MutableAllocatedListController fresh = new MutableAllocatedListController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            MutableAllocatedListController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MutableAllocatedListController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(MutableAllocatedListController.calls.isEmpty(),
                () -> "classification called application code: " + MutableAllocatedListController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MutableAllocatedListController.calls.clear();
            MutableAllocatedListController.source = new ArrayList<>();
        }
    }

    @Test
    void staticFinalArrayListServiceAddStillSkips() throws Exception {
        final Class<?> type = FinalArrayListController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FinalArrayListController existing = new FinalArrayListController();
        assertEquals("kept", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", FinalArrayListController.evidence());
            FinalArrayListController.calls.clear();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/services/demo/FinalArrayListService.groovy",
                    GrailsArtefactType.SERVICE, type, false, false)), runtime);

            assertTrue(FinalArrayListController.calls.isEmpty(),
                () -> "classification called application code: " + FinalArrayListController.calls);
            assertEquals("kept", existing.index());
            assertFalse(report.contextRebuildRequired(), report.steps()::toString);
            assertEquals(List.of("remove:FinalArrayListController"), runtime.invocations);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FinalArrayListController.calls.clear();
        }
    }

    @Test
    void inputStreamReadRequiresContextRebuild() throws Exception {
        final Class<?> type = StreamEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        StreamEvidenceController.stream = new EvidenceStream();
        final StreamEvidenceController existing = new StreamEvidenceController();
        assertEquals("111", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", StreamEvidenceController.evidence());
            final StreamEvidenceController fresh = new StreamEvidenceController();
            assertEquals("111", existing.index());
            assertEquals("110", fresh.index());
            StreamEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/StreamEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(StreamEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + StreamEvidenceController.calls);
            assertEquals("111", existing.index());
            assertEquals("110", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StreamEvidenceController.calls.clear();
            StreamEvidenceController.stream = null;
        }
    }

    @Test
    void urlConstructorRequiresContextRebuild() throws Exception {
        try {
            URL.setURLStreamHandlerFactory(protocol ->
                "triumph-evidence".equals(protocol) ? new EvidenceHandler() : null);
        } catch (final Error alreadyInstalled) {
            if (alreadyInstalled == null) {
                throw alreadyInstalled;
            }
        }
        final Class<?> type = UrlEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final UrlEvidenceController existing = new UrlEvidenceController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", UrlEvidenceController.evidence());
            final UrlEvidenceController fresh = new UrlEvidenceController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            UrlEvidenceController.calls.clear();
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/UrlEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(UrlEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + UrlEvidenceController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            UrlEvidenceController.calls.clear();
        }
    }

    @Test
    void configuredInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InitCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.registerBeanDefinition("initCachedController", definition);
            context.refresh();
            final InitCachedController existing = context.getBean(InitCachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final InitCachedController fresh = new InitCachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InitCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(InitCachedController.initializeRan);
            assertTrue(InitCachedController.calls.isEmpty(),
                () -> "classification called application code: " + InitCachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
        }
    }

    @Test
    void staticInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = StaticInitController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("staticInitController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final StaticInitController existing = context.getBean(StaticInitController.class);
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.index());
            assertEquals("new", StaticInitController.evidence());
            StaticInitController.calls.clear();
            StaticInitController.initializeRan = false;
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("missingDestroy")));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/StaticInitController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(StaticInitController.initializeRan);
            assertTrue(StaticInitController.calls.isEmpty(),
                () -> "classification called application code: " + StaticInitController.calls);
            assertEquals("old", existing.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            StaticInitController.calls.clear();
            StaticInitController.initializeRan = false;
            StaticInitController.cached = null;
        }
    }

    @Test
    void qualifiedInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = CachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        final String qualified = type.getName() + ".initialize";
        definition.setInitMethodName(qualified);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("cachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final CachedController existing = context.getBean(CachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            final CachedController fresh = new CachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            CachedController.calls.clear();
            CachedController.initializeRan = false;
            factory.arm();
            assertEquals(Set.of(qualified), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, current, Set.of(qualified)),
                "a resolved qualified init method whose helper is unchanged must still skip");
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("initialize")),
                "a bare init-method name must still be analyzed");
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, Set.of(qualified)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(CachedController.initializeRan);
            assertTrue(CachedController.calls.isEmpty(),
                () -> "classification called application code: " + CachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachedController.calls.clear();
            CachedController.initializeRan = false;
        }
    }

    @Test
    void qualifiedStaticInitOverloadRequiresContextRebuild() throws Exception {
        final Class<?> type = QualifiedStaticInitController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        final String qualified = type.getName() + ".initialize";
        definition.setInitMethodName(qualified);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("qualifiedStaticInitController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final QualifiedStaticInitController existing = context.getBean(QualifiedStaticInitController.class);
            assertEquals("old", existing.index());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.index());
            assertEquals("new", QualifiedStaticInitController.evidence());
            QualifiedStaticInitController.calls.clear();
            QualifiedStaticInitController.initializeRan = false;
            factory.arm();
            assertEquals(Set.of(qualified), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("missingDestroy")));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("initialize")));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, Set.of(qualified)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/QualifiedStaticInitController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(QualifiedStaticInitController.initializeRan);
            assertTrue(QualifiedStaticInitController.calls.isEmpty(),
                () -> "classification called application code: " + QualifiedStaticInitController.calls);
            assertEquals("old", existing.index());
            assertEquals("new", QualifiedStaticInitController.evidence());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            QualifiedStaticInitController.calls.clear();
            QualifiedStaticInitController.initializeRan = false;
            QualifiedStaticInitController.cached = null;
        }
    }

    @Test
    void interfaceDefaultInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InterfaceInitController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("interfaceInitController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final InterfaceInitController existing = context.getBean(InterfaceInitController.class);
            assertEquals("old", existing.served());
            assertTrue(methodBody(original, "initialize").isEmpty(), "initialize() must be inherited");
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "remember"), methodBody(current, "remember"),
                "remember() must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            ControllerRefreshEvidence.rememberCompanionSnapshots(type);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            final InterfaceInitController fresh = new InterfaceInitController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InterfaceInitController.calls.clear();
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, current, Set.of("initialize")),
                "an unchanged interface default must not force a rebuild");
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InterfaceInitController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(InterfaceInitController.calls.isEmpty(),
                () -> "classification called application code: " + InterfaceInitController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InterfaceInitController.calls.clear();
        }
    }

    @Test
    void unresolvedQualifiedLifecycleRequiresContextRebuild() throws Exception {
        final Class<?> type = PlainIndexedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodName(type.getName() + ".missingLifecycle");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        factory.registerBeanDefinition("plainIndexedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            PlainIndexedController.calls.clear();
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("missingDestroy")));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/PlainIndexedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(PlainIndexedController.calls.isEmpty(),
                () -> "classification called application code: " + PlainIndexedController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            PlainIndexedController.calls.clear();
        }
    }

    @Test
    void inheritedInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InitCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition parent = new RootBeanDefinition();
        parent.setAbstract(true);
        parent.setInitMethodName("initialize");
        final ChildBeanDefinition child = new ChildBeanDefinition("initCachedParent");
        child.setBeanClass(type);
        child.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("initCachedParent", parent);
        context.registerBeanDefinition("initCachedController", child);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final InitCachedController existing = context.getBean(InitCachedController.class);
            assertEquals("old", existing.served());
            assertEquals(null, child.getInitMethodName());
            assertEquals("initialize", factory.getMergedBeanDefinition("initCachedController").getInitMethodName());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final InitCachedController fresh = new InitCachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InitCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(InitCachedController.initializeRan);
            assertTrue(InitCachedController.calls.isEmpty(),
                () -> "classification called application code: " + InitCachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
        }
    }

    @Test
    void everyConfiguredInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = MultiInitController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodNames("prepare", "initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("multiInitController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final MultiInitController existing = context.getBean(MultiInitController.class);
            assertEquals("old", existing.served());
            assertEquals("prepare", definition.getInitMethodName());
            assertEquals("initialize", definition.getInitMethodNames()[1]);
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "prepare"), methodBody(current, "prepare"),
                "prepare() must stay unchanged");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final MultiInitController fresh = new MultiInitController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            MultiInitController.calls.clear();
            MultiInitController.initializeRan = false;
            MultiInitController.prepareRan = false;
            factory.arm();
            assertEquals(Set.of("prepare", "initialize"),
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MultiInitController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(MultiInitController.initializeRan);
            assertFalse(MultiInitController.prepareRan);
            assertTrue(MultiInitController.calls.isEmpty(),
                () -> "classification called application code: " + MultiInitController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MultiInitController.calls.clear();
            MultiInitController.initializeRan = false;
            MultiInitController.prepareRan = false;
        }
    }

    @Test
    void unreadableParentLifecycleRequiresContextRebuild() throws Exception {
        final Class<?> type = PlainIndexedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
            "only index() should change");
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final ChildBeanDefinition child = new ChildBeanDefinition("missingInitParent");
        child.setBeanClass(type);
        child.setScope(BeanDefinition.SCOPE_SINGLETON);
        factory.registerBeanDefinition("plainIndexedController", child);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            PlainIndexedController.calls.clear();
            factory.arm();
            assertEquals(null, child.getInitMethodName());
            assertEquals(null, child.getDestroyMethodName());
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/PlainIndexedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(PlainIndexedController.calls.isEmpty(),
                () -> "classification called application code: " + PlainIndexedController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            PlainIndexedController.calls.clear();
        }
    }

    @Test
    void registeredServiceWithMissingDestroyStillSkips() throws Exception {
        final Class<?> type = PlainIndexedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
            "only index() should change");
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        definition.setDestroyMethodName("missingDestroy");
        context.registerBeanDefinition("plainIndexedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            PlainIndexedController.calls.clear();
            factory.arm();
            assertEquals(Set.of("missingDestroy"),
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("missingDestroy")));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/services/demo/PlainIndexedService.groovy",
                    GrailsArtefactType.SERVICE, type, false, false)), runtime);

            assertTrue(PlainIndexedController.calls.isEmpty(),
                () -> "classification called application code: " + PlainIndexedController.calls);
            assertFalse(report.contextRebuildRequired(), report.steps()::toString);
            assertEquals(List.of("remove:PlainIndexedController"), runtime.invocations);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            PlainIndexedController.calls.clear();
        }
    }

    @Test
    void supplierTargetTypeInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InitCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition();
        definition.setTargetType(type);
        definition.setInstanceSupplier(InitCachedController::new);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("initCachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            assertEquals(null, definition.getBeanClassName());
            context.refresh();
            final InitCachedController existing = context.getBean(InitCachedController.class);
            assertEquals("old", existing.served());
            assertEquals(null, definition.getBeanClassName());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final InitCachedController fresh = new InitCachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            factory.arm();
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(factory, type);
            assertFalse(configured.isEmpty(), configured::toString);
            assertFalse(configured.contains("initialize"), configured::toString);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, configured));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InitCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(InitCachedController.initializeRan);
            assertTrue(InitCachedController.calls.isEmpty(),
                () -> "classification called application code: " + InitCachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
        }
    }

    @Test
    void suppliedSubclassTargetTypeRequiresContextRebuild() throws Exception {
        final Class<?> type = TargetTypedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
            "only index() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        TargetTypedController.supplied = 0;
        TargetTypedController.CachedChild.initializeRan = false;
        try {
            proveUnrelatedConcreteDefinitionSkips(type, original, current, instrumentation);
            proveSuppliedSubclassRebuilds(type, original, current, instrumentation);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            TargetTypedController.calls.clear();
            TargetTypedController.supplied = 0;
            TargetTypedController.CachedChild.initializeRan = false;
        }
    }

    private static void proveUnrelatedConcreteDefinitionSkips(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation
    ) throws Exception {
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(UnrelatedConcreteProduct.class);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("unrelatedConcreteProduct", definition);
        try {
            context.refresh();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            TargetTypedController.calls.clear();
            factory.arm();
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(factory, type);
            assertEquals(Set.of(), configured, configured::toString);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, configured));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original), "without registry");
            final GuardedBeanFactory definitionOnly = new GuardedBeanFactory();
            definitionOnly.registerBeanDefinition("unrelatedConcreteProduct", definition);
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original, definitionOnly),
                "definition only");
            ControllerRefreshEvidence.processorReject = null;
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory),
                () -> "refreshed " + ControllerRefreshEvidence.processorReject);
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/TargetTypedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(TargetTypedController.calls.isEmpty(),
                () -> "classification called application code: " + TargetTypedController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    private static void proveSuppliedSubclassRebuilds(
        final Class<?> type,
        final byte[] original,
        final byte[] current,
        final Instrumentation instrumentation
    ) throws Exception {
        instrumentation.redefineClasses(new ClassDefinition(type, original));
        publishDefined(type, original);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition();
        definition.setTargetType(type);
        definition.setInstanceSupplier(TargetTypedController::supplyChild);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("targetTypedController", definition);
        TargetTypedController.supplied = 0;
        try {
            assertEquals(null, definition.getBeanClassName());
            context.refresh();
            assertTrue(TargetTypedController.supplied > 0);
            final TargetTypedController existing = context.getBean(TargetTypedController.class);
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.index());
            assertEquals("old", existing.served());
            final TargetTypedController.CachedChild fresh = new TargetTypedController.CachedChild();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            TargetTypedController.calls.clear();
            TargetTypedController.CachedChild.initializeRan = false;
            final int supplied = TargetTypedController.supplied;
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(factory, type);
            assertFalse(configured.isEmpty(), configured::toString);
            assertFalse(configured.contains("initialize"), configured::toString);
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, configured));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/TargetTypedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(supplied, TargetTypedController.supplied);
            assertFalse(TargetTypedController.CachedChild.initializeRan);
            assertTrue(TargetTypedController.calls.isEmpty(),
                () -> "classification called application code: " + TargetTypedController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", fresh.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            GrailsRefreshSequencer.clearPreviousClassBytes();
        }
    }

    @Test
    void supertypeInstanceSupplierInitRequiresContextRebuild() throws Exception {
        final Class<?> type = SupertypeSupplierController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(SupertypeSupplierBase.class);
        definition.setInstanceSupplier(SupertypeSupplierController::supply);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("supertypeSupplierController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final SupertypeSupplierController existing = context.getBean(SupertypeSupplierController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final SupertypeSupplierController fresh = new SupertypeSupplierController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            SupertypeSupplierController.calls.clear();
            SupertypeSupplierController.initializeRan = false;
            SupertypeSupplierController.supplied = 0;
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SupertypeSupplierController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, SupertypeSupplierController.supplied);
            assertFalse(SupertypeSupplierController.initializeRan);
            assertTrue(SupertypeSupplierController.calls.isEmpty(),
                () -> "classification called application code: " + SupertypeSupplierController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SupertypeSupplierController.calls.clear();
            SupertypeSupplierController.initializeRan = false;
            SupertypeSupplierController.supplied = 0;
        }
    }

    @Test
    void factoryMethodInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InitCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(InitCachedControllerFactory.class);
        definition.setFactoryMethodName("create");
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("initCachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        InitCachedControllerFactory.creates = 0;
        try {
            context.refresh();
            assertNotEquals(type.getName(), definition.getBeanClassName());
            assertTrue(InitCachedControllerFactory.creates > 0);
            final InitCachedController existing = context.getBean(InitCachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final InitCachedController fresh = new InitCachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            InitCachedControllerFactory.creates = 0;
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InitCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, InitCachedControllerFactory.creates);
            assertFalse(InitCachedController.initializeRan);
            assertTrue(InitCachedController.calls.isEmpty(),
                () -> "classification called application code: " + InitCachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            InitCachedControllerFactory.creates = 0;
        }
    }

    @Test
    void factoryBeanMethodInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = InitCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition source = new RootBeanDefinition(InitCachedControllerSource.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition definition = new RootBeanDefinition();
        definition.setFactoryBeanName("initCachedControllerSource");
        definition.setFactoryMethodName("create");
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("initCachedControllerSource", source);
        context.registerBeanDefinition("initCachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        InitCachedControllerSource.creates = 0;
        try {
            assertEquals(null, definition.getBeanClassName());
            context.refresh();
            assertEquals(null, definition.getBeanClassName());
            assertTrue(InitCachedControllerSource.creates > 0);
            final InitCachedController existing = context.getBean(InitCachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
                "only index() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.index());
            final InitCachedController fresh = new InitCachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            InitCachedControllerSource.creates = 0;
            factory.arm();
            assertEquals(Set.of("initialize"), ControllerRefreshEvidence.configuredLifecycleMethods(factory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InitCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, InitCachedControllerSource.creates);
            assertFalse(InitCachedController.initializeRan);
            assertTrue(InitCachedController.calls.isEmpty(),
                () -> "classification called application code: " + InitCachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InitCachedController.calls.clear();
            InitCachedController.initializeRan = false;
            InitCachedControllerSource.creates = 0;
        }
    }

    @Test
    void inheritedFactoryOverloadInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = CachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition source = new RootBeanDefinition(OverloadedFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition definition = new RootBeanDefinition();
        definition.setFactoryBeanName("source");
        definition.setFactoryMethodName("create");
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("source", source);
        context.registerBeanDefinition("cachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        SourceFactory.creates = 0;
        try {
            assertEquals(null, definition.getBeanClassName());
            context.refresh();
            assertEquals(null, definition.getBeanClassName());
            assertTrue(SourceFactory.creates > 0);
            final CachedController existing = context.getBean(CachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            final CachedController fresh = new CachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            CachedController.calls.clear();
            CachedController.initializeRan = false;
            SourceFactory.creates = 0;
            factory.arm();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(factory, type)));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, SourceFactory.creates);
            assertFalse(CachedController.initializeRan);
            assertTrue(CachedController.calls.isEmpty(),
                () -> "classification called application code: " + CachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachedController.calls.clear();
            CachedController.initializeRan = false;
            SourceFactory.creates = 0;
        }
    }

    @Test
    void registryEnumerationFailureRequiresContextRebuild() throws Exception {
        final Class<?> type = CachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory parentFactory = new GuardedBeanFactory();
        final GenericApplicationContext parentContext = new GenericApplicationContext(parentFactory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setInitMethodName("initialize");
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        parentContext.registerBeanDefinition("cachedController", controller);
        final GuardedBeanFactory childFactory = new GuardedBeanFactory();
        final GenericApplicationContext childContext = new GenericApplicationContext(childFactory);
        final RootBeanDefinition marker = new RootBeanDefinition(type);
        marker.setInitMethodName("served");
        marker.setScope(BeanDefinition.SCOPE_SINGLETON);
        childContext.registerBeanDefinition("marker", marker);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            parentContext.refresh();
            final CachedController existing = parentContext.getBean(CachedController.class);
            assertEquals("old", existing.served());
            childContext.refresh();
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            final CachedController fresh = new CachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            CachedController.calls.clear();
            CachedController.initializeRan = false;
            childFactory.arm();
            assertEquals(Set.of("served"),
                ControllerRefreshEvidence.configuredLifecycleMethods(childFactory, type));
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, Set.of("served")));
            childFactory.setParentBeanFactory(parentFactory);
            parentFactory.armNameFailure();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original,
                ControllerRefreshEvidence.configuredLifecycleMethods(childFactory, type)));
            final FakeRuntime runtime = new RegistryRuntime(childFactory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(CachedController.initializeRan);
            assertTrue(CachedController.calls.isEmpty(),
                () -> "classification called application code: " + CachedController.calls);
            assertEquals("old", existing.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            childFactory.disarm();
            parentFactory.disarm();
            childContext.close();
            parentContext.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachedController.calls.clear();
            CachedController.initializeRan = false;
        }
    }

    @Test
    void examinedRegistryChainWithoutLifecycleRequiresRebuildForControllerBody() throws Exception {
        final Class<?> type = CachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory[] registries = linkedFactories(8);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            for (final GuardedBeanFactory registry : registries) {
                registry.arm();
            }
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(registries[0], type);
            assertEquals(8, registryCount(registries[0]));
            assertEquals(Set.of(), configured);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original, configured));
            final FakeRuntime runtime = new RegistryRuntime(registries[0]);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(CachedController.calls.isEmpty(),
                () -> "classification called application code: " + CachedController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            disarm(registries);
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachedController.calls.clear();
            CachedController.initializeRan = false;
        }
    }

    @Test
    void ninthParentRegistryInitMethodRequiresContextRebuild() throws Exception {
        final Class<?> type = CachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final GuardedBeanFactory[] registries = linkedFactories(9);
        final GenericApplicationContext context = new GenericApplicationContext(registries[8]);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("cachedController", definition);
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            context.refresh();
            final CachedController existing = context.getBean(CachedController.class);
            assertEquals("old", existing.served());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "initialize"), methodBody(current, "initialize"),
                "initialize() must stay unchanged");
            assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"),
                "constructor bytecode must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            final CachedController fresh = new CachedController();
            fresh.initialize();
            assertEquals("new", fresh.served());
            assertEquals("old", existing.served());
            CachedController.calls.clear();
            CachedController.initializeRan = false;
            for (final GuardedBeanFactory registry : registries) {
                registry.arm();
            }
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(registries[0], type);
            assertEquals(9, registryCount(registries[0]),
                () -> "registryCount=" + registryCount(registries[0]) + " configuredNames=" + configured);
            assertFalse(configured.isEmpty(), () -> "configuredNames=0 registryCount=9");
            assertFalse(configured.contains("initialize"),
                () -> "registryCount=9 configuredNames=" + configured);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, original, configured),
                () -> "initializerChanged=false configuredNames=" + configured);
            final FakeRuntime runtime = new RegistryRuntime(registries[0]);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/CachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertFalse(CachedController.initializeRan);
            assertTrue(CachedController.calls.isEmpty(),
                () -> "classification called application code: " + CachedController.calls);
            assertEquals("old", existing.served(), "inheritedSingletonServed");
            assertEquals("new", fresh.served(), "freshServed");
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            disarm(registries);
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            CachedController.calls.clear();
            CachedController.initializeRan = false;
        }
    }

    @Test
    void repeatedParentRegistryIsUnproved() {
        final GuardedBeanFactory first = new GuardedBeanFactory();
        final GuardedBeanFactory second = new GuardedBeanFactory();
        first.setParentBeanFactory(second);
        second.setParentBeanFactory(first);
        first.arm();
        second.arm();
        try {
            final Class<?> type = CachedController.class;
            final byte[] bytes = ControllerRefreshEvidence.resourceBytes(type);
            final Set<String> configured = ControllerRefreshEvidence.configuredLifecycleMethods(first, type);
            assertFalse(configured.isEmpty(), configured::toString);
            assertFalse(configured.contains("initialize"), configured::toString);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, bytes));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, bytes, configured), configured::toString);
        } finally {
            first.disarm();
            second.disarm();
        }
    }

    @Test
    void systemPropertyNamespaceMustNotLeaveCachedNamespace() throws Exception {
        final Class<?> type = SystemPropertyNamespaceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final Properties previousProperties = System.getProperties();
        final Properties installed = new Properties(previousProperties) {
            @Override
            public String getProperty(final String key) {
                if ("reload.namespace".equals(key)) {
                    SystemPropertyNamespaceController.propertyReads.incrementAndGet();
                    return SystemPropertyNamespaceController.evidence();
                }
                return super.getProperty(key);
            }
        };
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            System.setProperties(installed);
            final MetadataCachingRuntime runtime = MetadataCachingRuntime.primed(type);
            assertEquals("old", runtime.servedNamespace());
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "getNamespace"), methodBody(current, "getNamespace"),
                "getNamespace() must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", runtime.servedNamespace(), "Grails keeps the namespace read at registration");
            assertEquals("new", SystemPropertyNamespaceController.getNamespace());
            SystemPropertyNamespaceController.calls.clear();
            SystemPropertyNamespaceController.propertyReads.set(0);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.metadataChanged(type, original));
            assertEquals(0, SystemPropertyNamespaceController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(SystemPropertyNamespaceController.calls.isEmpty(),
                () -> "classification called application code: " + SystemPropertyNamespaceController.calls);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SystemPropertyNamespaceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations().isEmpty(), runtime.invocations()::toString);
            assertEquals("old", runtime.servedNamespace(),
                () -> "cached namespace must stay old, invocations=" + runtime.invocations());
        } finally {
            System.setProperties(previousProperties);
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SystemPropertyNamespaceController.calls.clear();
            SystemPropertyNamespaceController.propertyReads.set(0);
        }
    }

    @Test
    void unprovableNamespaceDoesNotHideCachedHelperBody() throws Exception {
        final Class<?> type = UnprovableNamespaceHelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final Properties previousProperties = System.getProperties();
        final Properties installed = new Properties(previousProperties) {
            @Override
            public String getProperty(final String key) {
                if ("reload.namespace".equals(key)) {
                    UnprovableNamespaceHelperController.propertyReads.incrementAndGet();
                    return "old";
                }
                return super.getProperty(key);
            }
        };
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            System.setProperties(installed);
            final UnprovableNamespaceHelperController existing = new UnprovableNamespaceHelperController();
            existing.remember();
            assertEquals("old", existing.served(), "singleton must cache the helper before the edit");
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
            assertEquals(methodBody(original, "getNamespace"), methodBody(current, "getNamespace"),
                "getNamespace() must stay unchanged");
            assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
                "only helper() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", existing.served(), "the cached singleton must keep the helper it already read");
            final UnprovableNamespaceHelperController fresh = new UnprovableNamespaceHelperController();
            fresh.remember();
            assertEquals("new", fresh.served(), "a new instance must observe the redefined helper");
            assertEquals("old", existing.served());
            UnprovableNamespaceHelperController.calls.clear();
            UnprovableNamespaceHelperController.propertyReads.set(0);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.metadataChanged(type, original));
            assertEquals(0, UnprovableNamespaceHelperController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(UnprovableNamespaceHelperController.calls.isEmpty(),
                () -> "classification called application code: " + UnprovableNamespaceHelperController.calls);
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/UnprovableNamespaceHelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals("old", existing.served(), "cached helper must stay old when the context is not rebuilt");
            assertEquals("new", fresh.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertFalse(report.degraded(), report.failedSteps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            assertEquals(0, UnprovableNamespaceHelperController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(UnprovableNamespaceHelperController.calls.isEmpty(),
                () -> "classification called application code: " + UnprovableNamespaceHelperController.calls);
        } finally {
            System.setProperties(previousProperties);
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            UnprovableNamespaceHelperController.calls.clear();
            UnprovableNamespaceHelperController.propertyReads.set(0);
        }
    }

    @Test
    void zeroRecipientMetadataNotificationRequiresContextRebuild() throws Exception {
        final Class<?> type = SystemPropertyNamespaceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final Properties previousProperties = System.getProperties();
        final Properties installed = new Properties(previousProperties) {
            @Override
            public String getProperty(final String key) {
                if ("reload.namespace".equals(key)) {
                    SystemPropertyNamespaceController.propertyReads.incrementAndGet();
                    return SystemPropertyNamespaceController.evidence();
                }
                return super.getProperty(key);
            }
        };
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            System.setProperties(installed);
            final DefaultGrailsControllerClass cached = new DefaultGrailsControllerClass(type);
            assertEquals("old", cached.getNamespace(), "registration must cache the namespace evidence() returned");
            final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
            assertEquals(methodBody(original, "getNamespace"), methodBody(current, "getNamespace"),
                "getNamespace() must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("old", cached.getNamespace(), "DefaultGrailsControllerClass keeps the cached namespace");
            assertEquals("new", SystemPropertyNamespaceController.getNamespace());
            SystemPropertyNamespaceController.calls.clear();
            SystemPropertyNamespaceController.propertyReads.set(0);
            assertEquals("old", cached.getNamespace());
            assertEquals(0, SystemPropertyNamespaceController.propertyReads.get(),
                "reading the cached descriptor invoked the getter");
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertTrue(ControllerRefreshEvidence.metadataChanged(type, original));
            assertEquals(0, SystemPropertyNamespaceController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(SystemPropertyNamespaceController.calls.isEmpty(),
                () -> "classification called application code: " + SystemPropertyNamespaceController.calls);
            final FakeRuntime runtime = new FakeRuntime() {
                @Override
                public GrailsOperationResult informOfClassChange(final Class<?> changed) {
                    return completedInform(changed, 0);
                }
            };
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SystemPropertyNamespaceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertEquals(0, SystemPropertyNamespaceController.propertyReads.get(),
                "classification called System.getProperty");
            assertTrue(SystemPropertyNamespaceController.calls.isEmpty(),
                () -> "classification called application code: " + SystemPropertyNamespaceController.calls);
            assertEquals("old", cached.getNamespace(), "zero recipients must not replace the cached descriptor");
            assertEquals(0, SystemPropertyNamespaceController.propertyReads.get(),
                "reading the cached descriptor invoked the getter");
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertFalse(report.degraded(), report.failedSteps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            assertEquals("new", SystemPropertyNamespaceController.getNamespace());
        } finally {
            System.setProperties(previousProperties);
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SystemPropertyNamespaceController.calls.clear();
            SystemPropertyNamespaceController.propertyReads.set(0);
        }
    }

    @Test
    void stringLiteralSeparatorCollisionRequiresContextRebuild() throws Exception {
        final Class<?> type = LiteralCollisionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = helperReturning(original, false);
        final byte[] current = helperReturning(original, true);
        assertEquals(methodBody(previous, "<init>"), methodBody(current, "<init>"),
            "constructor bytecode must stay unchanged");
        assertNotEquals(methodBody(previous, "helper"), methodBody(current, "helper"),
            "helper constants must change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, previous));
        try {
            final LiteralCollisionController existing = new LiteralCollisionController();
            assertEquals("x;87;ldc:s:y", existing.index());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            final LiteralCollisionController fresh = new LiteralCollisionController();
            assertEquals("x;87;ldc:s:y", existing.index());
            assertEquals("y", existing.helper());
            assertEquals("y", fresh.index());
            LiteralCollisionController.calls.clear();
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, current),
                "an unchanged helper must not force a rebuild");
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, previous));
            assertTrue(ControllerRefreshEvidence.initializerChanged(type, previous));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/LiteralCollisionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(LiteralCollisionController.calls.isEmpty(),
                () -> "classification called application code: " + LiteralCollisionController.calls);
            assertEquals("x;87;ldc:s:y", existing.index());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            LiteralCollisionController.calls.clear();
        }
    }

    @Test
    void storedStringSeparatorCollisionRequiresContextRebuild() throws Exception {
        final Class<?> type = HelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = helperAssigning(original, false);
        final byte[] current = helperAssigning(original, true);
        final byte[] repeated = helperAssigning(original, true);
        assertNotEquals(methodBody(previous, "helper"), methodBody(current, "helper"));
        assertEquals(methodBody(current, "helper"), methodBody(repeated, "helper"));
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("cachingHelperProcessor", new RootBeanDefinition(CachingHelperProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("helperController", controller);
        CachingHelperProcessor.runs = 0;
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, previous));
            publishDefined(type, previous);
            context.refresh();
            final HelperController existing = context.getBean(HelperController.class);
            assertEquals("y", existing.helper());
            assertEquals("y", existing.served());
            final int runs = CachingHelperProcessor.runs;
            assertTrue(runs > 0);
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
            assertEquals("x;58:1;ldc:java.lang.String:y", existing.helper());
            assertEquals("y", existing.served());
            HelperController.calls.clear();
            factory.arm();
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, repeated, factory),
                "identical method bodies must keep the same fingerprint");
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, previous, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(runs, CachingHelperProcessor.runs);
            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertEquals("y", existing.served());
            assertEquals("x;58:1;ldc:java.lang.String:y", existing.helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            HelperController.calls.clear();
            CachingHelperProcessor.runs = 0;
        }
    }

    @Test
    void stringFactoryReturnClassifiesWithoutThrowing() {
        final Class<?> type = PlainIndexedController.class;
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final RootBeanDefinition source = new RootBeanDefinition(StringFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition definition = new RootBeanDefinition();
        definition.setFactoryBeanName("source");
        definition.setFactoryMethodName("create");
        definition.setInitMethodName("initialize");
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        factory.registerBeanDefinition("source", source);
        factory.registerBeanDefinition("stringProduct", definition);
        PlainIndexedController.calls.clear();
        factory.arm();
        final byte[] bytes = ControllerRefreshEvidence.resourceBytes(type);
        final Set<String> methods = ControllerRefreshEvidence.configuredLifecycleMethods(factory, type);
        assertFalse(ControllerRefreshEvidence.initializerChanged(type, bytes));
        assertTrue(ControllerRefreshEvidence.initializerChanged(type, bytes, methods));
        assertTrue(PlainIndexedController.calls.isEmpty(),
            () -> "classification called application code: " + PlainIndexedController.calls);
    }

    @Test
    void stringFactoryReturnRequiresRebuildForConstantControllerEdit() throws Exception {
        final Class<?> type = PlainIndexedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "index", "new");
        assertNotEquals(methodBody(original, "index"), methodBody(current, "index"),
            "only index() should change");
        assertEquals(String.class, StringFactory.class.getDeclaredMethod("create").getReturnType());
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition source = new RootBeanDefinition(StringFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition();
        product.setFactoryBeanName("renderedTextSource");
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("plainIndexedController", controller);
        context.registerBeanDefinition("renderedTextSource", source);
        context.registerBeanDefinition("renderedText", product);
        StringFactory.creates = 0;
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        try {
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            PlainIndexedController.calls.clear();
            factory.arm();
            assertEquals(0, StringFactory.creates);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/PlainIndexedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, StringFactory.creates);
            assertTrue(PlainIndexedController.calls.isEmpty(),
                () -> "classification called application code: " + PlainIndexedController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            StringFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            PlainIndexedController.calls.clear();
        }
    }

    @Test
    void capturingStringFactoryStoresHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = HelperController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(CapturingStringFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("helperController"));
        context.registerBeanDefinition("helperController", controller);
        context.registerBeanDefinition("capturedText", product);
        CapturingStringFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(CapturingStringFactory.creates > 0);
            final HelperController existing = context.getBean(HelperController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new HelperController().helper());
            CapturingStringFactory.creates = 0;
            HelperController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HelperController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, CapturingStringFactory.creates);
            assertTrue(HelperController.calls.isEmpty(),
                () -> "classification called application code: " + HelperController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new HelperController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            CapturingStringFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            HelperController.calls.clear();
        }
    }

    @Test
    void arrayStoreFactoryStoresHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = ArrayController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(ArrayStoreFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("controller"));
        context.registerBeanDefinition("controller", controller);
        context.registerBeanDefinition("capturedText", product);
        ArrayStoreFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(ArrayStoreFactory.creates > 0);
            final ArrayController existing = context.getBean(ArrayController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new ArrayController().helper());
            ArrayStoreFactory.creates = 0;
            ArrayController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ArrayController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, ArrayStoreFactory.creates);
            assertTrue(ArrayController.calls.isEmpty(),
                () -> "classification called application code: " + ArrayController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ArrayController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            ArrayStoreFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ArrayController.calls.clear();
        }
    }

    @Test
    void helperMediatedArrayStoreRequiresContextRebuild() throws Exception {
        final Class<?> type = ArrayController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(MediatedArrayStoreFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("controller"));
        context.registerBeanDefinition("controller", controller);
        context.registerBeanDefinition("capturedText", product);
        MediatedArrayStoreFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(MediatedArrayStoreFactory.creates > 0);
            final ArrayController existing = context.getBean(ArrayController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new ArrayController().helper());
            MediatedArrayStoreFactory.creates = 0;
            ArrayController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ArrayController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, MediatedArrayStoreFactory.creates);
            assertTrue(ArrayController.calls.isEmpty(),
                () -> "classification called application code: " + ArrayController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ArrayController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            MediatedArrayStoreFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ArrayController.calls.clear();
        }
    }

    @Test
    void namedHelperFactoryStoresHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = ArrayController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(NamedHelperFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("controller"));
        context.registerBeanDefinition("controller", controller);
        context.registerBeanDefinition("capturedText", product);
        NamedHelperFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(NamedHelperFactory.creates > 0);
            final ArrayController existing = context.getBean(ArrayController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new ArrayController().helper());
            NamedHelperFactory.creates = 0;
            ArrayController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ArrayController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, NamedHelperFactory.creates);
            assertTrue(ArrayController.calls.isEmpty(),
                () -> "classification called application code: " + ArrayController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ArrayController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            NamedHelperFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ArrayController.calls.clear();
        }
    }

    @Test
    void fieldRelayFactoryStoresHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = ArrayController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(FieldRelayFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("controller"));
        context.registerBeanDefinition("controller", controller);
        context.registerBeanDefinition("capturedText", product);
        FieldRelayFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(FieldRelayFactory.creates > 0);
            final ArrayController existing = context.getBean(ArrayController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new ArrayController().helper());
            FieldRelayFactory.creates = 0;
            ArrayController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ArrayController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, FieldRelayFactory.creates);
            assertTrue(ArrayController.calls.isEmpty(),
                () -> "classification called application code: " + ArrayController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ArrayController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            FieldRelayFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ArrayController.calls.clear();
        }
    }

    @Test
    void evidenceSupplierCachesEvidenceRequiresContextRebuild() throws Exception {
        final Class<?> type = EvidenceSupplierController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "supply"), methodBody(current, "supply"));
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(
            EvidenceSupplierController.class, EvidenceSupplierController::supply);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(null, definition.getInitMethodName());
        context.registerBeanDefinition("evidenceSupplierController", definition);
        EvidenceSupplierController.supplied = 0;
        try {
            context.refresh();
            assertTrue(EvidenceSupplierController.supplied > 0);
            final EvidenceSupplierController existing = context.getBean(EvidenceSupplierController.class);
            assertEquals("old", existing.evidence());
            assertEquals("old", existing.served());
            final int supplied = EvidenceSupplierController.supplied;
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.evidence());
            assertEquals("old", existing.served());
            assertEquals("new", new EvidenceSupplierController().evidence());
            EvidenceSupplierController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/EvidenceSupplierController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(supplied, EvidenceSupplierController.supplied);
            assertTrue(EvidenceSupplierController.calls.isEmpty(),
                () -> "classification called application code: " + EvidenceSupplierController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            EvidenceSupplierController.calls.clear();
            EvidenceSupplierController.supplied = 0;
        }
    }

    @Test
    void objectSupplierCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = NoArgActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(Object.class, ObjectActionSupplier::supply);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals("java.lang.Object", definition.getBeanClassName());
        assertEquals(null, definition.getFactoryMethodName());
        context.registerBeanDefinition("objectAction", definition);
        ObjectActionSupplier.supplied = 0;
        try {
            context.refresh();
            assertTrue(ObjectActionSupplier.supplied > 0);
            final NoArgActionController existing = (NoArgActionController) context.getBean("objectAction");
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            final int supplied = ObjectActionSupplier.supplied;
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new NoArgActionController().action());
            ObjectActionSupplier.supplied = supplied;
            NoArgActionController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/NoArgActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(supplied, ObjectActionSupplier.supplied);
            assertTrue(NoArgActionController.calls.isEmpty(),
                () -> "classification called application code: " + NoArgActionController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new NoArgActionController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            NoArgActionController.calls.clear();
            ObjectActionSupplier.supplied = 0;
        }
    }

    @Test
    void noArgControllerFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = NoArgActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition product = new RootBeanDefinition(NoArgActionFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(true, product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("noArgActionController", product);
        NoArgActionFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(NoArgActionFactory.creates > 0);
            final NoArgActionController existing = context.getBean(NoArgActionController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new NoArgActionController().action());
            NoArgActionFactory.creates = 0;
            NoArgActionController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/NoArgActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, NoArgActionFactory.creates);
            assertTrue(NoArgActionController.calls.isEmpty(),
                () -> "classification called application code: " + NoArgActionController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new NoArgActionController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            NoArgActionFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            NoArgActionController.calls.clear();
        }
    }

    @Test
    void delegatedControllerFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = DelegatedActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition product = new RootBeanDefinition(DelegatedActionFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(true, product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("delegatedActionController", product);
        DelegatedActionFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(DelegatedActionFactory.creates > 0);
            final DelegatedActionController existing = context.getBean(DelegatedActionController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new DelegatedActionController().action());
            DelegatedActionFactory.creates = 0;
            DelegatedActionController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/DelegatedActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, DelegatedActionFactory.creates);
            assertTrue(DelegatedActionController.calls.isEmpty(),
                () -> "classification called application code: " + DelegatedActionController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new DelegatedActionController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            DelegatedActionFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            DelegatedActionController.calls.clear();
        }
    }

    @Test
    void inheritedControllerFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = InheritedActionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition source = new RootBeanDefinition(InheritedActionFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition();
        product.setFactoryBeanName("inheritedActionFactory");
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(true, product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("inheritedActionFactory", source);
        context.registerBeanDefinition("inheritedActionController", product);
        InheritedActionFactoryBase.creates = 0;
        try {
            context.refresh();
            assertTrue(InheritedActionFactoryBase.creates > 0);
            final InheritedActionController existing = context.getBean(InheritedActionController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new InheritedActionController().action());
            InheritedActionFactoryBase.creates = 0;
            InheritedActionController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/InheritedActionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, InheritedActionFactoryBase.creates);
            assertTrue(InheritedActionController.calls.isEmpty(),
                () -> "classification called application code: " + InheritedActionController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new InheritedActionController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            InheritedActionFactoryBase.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            InheritedActionController.calls.clear();
        }
    }

    @Test
    void inheritedFactoryOverloadShadowsCapturingCreateRequiresContextRebuild() throws Exception {
        final Class<?> type = ShadowedCreateController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition source = new RootBeanDefinition(ShadowedCreateFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition();
        product.setFactoryBeanName("shadowedCreateFactory");
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertEquals(true, product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("shadowedCreateFactory", source);
        context.registerBeanDefinition("shadowedCreateController", product);
        ShadowedCreateFactoryBase.creates = 0;
        try {
            context.refresh();
            assertTrue(ShadowedCreateFactoryBase.creates > 0);
            final ShadowedCreateController existing = context.getBean(ShadowedCreateController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new ShadowedCreateController().action());
            ShadowedCreateFactoryBase.creates = 0;
            ShadowedCreateController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ShadowedCreateController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, ShadowedCreateFactoryBase.creates);
            assertTrue(ShadowedCreateController.calls.isEmpty(),
                () -> "classification called application code: " + ShadowedCreateController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new ShadowedCreateController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            ShadowedCreateFactoryBase.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ShadowedCreateController.calls.clear();
        }
    }

    @Test
    void holderArgumentFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = HolderArgumentController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        assertEquals(String.class, HolderArgumentFactory.class.getDeclaredMethod(
            "create", HolderArgumentFactory.Holder.class).getReturnType());
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition holder = new RootBeanDefinition(HolderArgumentFactory.Holder.class);
        holder.setScope(BeanDefinition.SCOPE_SINGLETON);
        holder.getConstructorArgumentValues().addGenericArgumentValue(
            new RuntimeBeanReference("holderArgumentController"));
        final RootBeanDefinition product = new RootBeanDefinition(HolderArgumentFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("actionHolder"));
        context.registerBeanDefinition("holderArgumentController", controller);
        context.registerBeanDefinition("actionHolder", holder);
        context.registerBeanDefinition("cachedAction", product);
        HolderArgumentFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(HolderArgumentFactory.creates > 0);
            final HolderArgumentController existing = context.getBean(HolderArgumentController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("cachedAction"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new HolderArgumentController().action());
            HolderArgumentFactory.creates = 0;
            HolderArgumentController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/HolderArgumentController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, HolderArgumentFactory.creates);
            assertTrue(HolderArgumentController.calls.isEmpty(),
                () -> "classification called application code: " + HolderArgumentController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new HolderArgumentController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            HolderArgumentFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            HolderArgumentController.calls.clear();
        }
    }

    @Test
    void fieldBackedNoArgFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = FieldBackedNoArgController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        assertEquals(String.class, FieldBackedNoArgFactory.class.getDeclaredMethod("create").getReturnType());
        assertEquals(0, FieldBackedNoArgFactory.class.getDeclaredMethod("create").getParameterCount());
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition source = new RootBeanDefinition(FieldBackedNoArgFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        source.getPropertyValues().add("controller", new RuntimeBeanReference("fieldBackedNoArgController"));
        final RootBeanDefinition product = new RootBeanDefinition();
        product.setFactoryBeanName("fieldBackedNoArgFactory");
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertTrue(product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("fieldBackedNoArgController", controller);
        context.registerBeanDefinition("fieldBackedNoArgFactory", source);
        context.registerBeanDefinition("fieldBackedAction", product);
        FieldBackedNoArgFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(FieldBackedNoArgFactory.creates > 0);
            final FieldBackedNoArgController existing = context.getBean(FieldBackedNoArgController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("fieldBackedAction"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new FieldBackedNoArgController().action());
            FieldBackedNoArgFactory.creates = 0;
            FieldBackedNoArgController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FieldBackedNoArgController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, FieldBackedNoArgFactory.creates);
            assertTrue(FieldBackedNoArgController.calls.isEmpty(),
                () -> "classification called application code: " + FieldBackedNoArgController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new FieldBackedNoArgController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            FieldBackedNoArgFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FieldBackedNoArgController.calls.clear();
        }
    }

    @Test
    void delegatedNoArgFactoryCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = DelegatedNoArgController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        assertEquals(String.class, DelegatedNoArgFactory.class.getDeclaredMethod("create").getReturnType());
        assertEquals(0, DelegatedNoArgFactory.class.getDeclaredMethod("create").getParameterCount());
        assertEquals(String.class, CaptureDelegate.class.getDeclaredMethod(
            "cache", DelegatedNoArgController.class).getReturnType());
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition source = new RootBeanDefinition(DelegatedNoArgFactory.class);
        source.setScope(BeanDefinition.SCOPE_SINGLETON);
        source.getPropertyValues().add("controller", new RuntimeBeanReference("delegatedNoArgController"));
        final RootBeanDefinition product = new RootBeanDefinition();
        product.setFactoryBeanName("delegatedNoArgFactory");
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        assertTrue(product.getConstructorArgumentValues().isEmpty());
        context.registerBeanDefinition("delegatedNoArgController", controller);
        context.registerBeanDefinition("delegatedNoArgFactory", source);
        context.registerBeanDefinition("delegatedNoArgAction", product);
        DelegatedNoArgFactory.creates = 0;
        CaptureDelegate.caches = 0;
        try {
            context.refresh();
            assertTrue(DelegatedNoArgFactory.creates > 0);
            assertTrue(CaptureDelegate.caches > 0);
            final DelegatedNoArgController existing = context.getBean(DelegatedNoArgController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("delegatedNoArgAction"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            assertEquals("new", new DelegatedNoArgController().action());
            DelegatedNoArgFactory.creates = 0;
            CaptureDelegate.caches = 0;
            DelegatedNoArgController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/DelegatedNoArgController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, DelegatedNoArgFactory.creates);
            assertEquals(0, CaptureDelegate.caches);
            assertTrue(DelegatedNoArgController.calls.isEmpty(),
                () -> "classification called application code: " + DelegatedNoArgController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertEquals("new", new DelegatedNoArgController().action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            DelegatedNoArgFactory.creates = 0;
            CaptureDelegate.caches = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            DelegatedNoArgController.calls.clear();
        }
    }

    @Test
    void beanDefinitionExpressionCachesActionRequiresContextRebuild() throws Exception {
        final Class<?> type = ExpressionCachedController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "action", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "setCached"), methodBody(current, "setCached"));
        assertNotEquals(methodBody(original, "action"), methodBody(current, "action"),
            "only action() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition definition = new RootBeanDefinition(type);
        definition.setScope(BeanDefinition.SCOPE_SINGLETON);
        final String expression = "#" + "{@controller.action()}";
        definition.getPropertyValues().add("cached", expression);
        context.registerBeanDefinition("controller", definition);
        try {
            context.refresh();
            assertEquals(expression, definition.getPropertyValues().getPropertyValue("cached").getValue());
            final ExpressionCachedController existing = context.getBean(ExpressionCachedController.class);
            assertEquals("old", existing.action());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.action());
            assertEquals("old", existing.served());
            ExpressionCachedController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ExpressionCachedController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertTrue(ExpressionCachedController.calls.isEmpty(),
                () -> "classification called application code: " + ExpressionCachedController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.action());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ExpressionCachedController.calls.clear();
        }
    }

    @Test
    void arrayRelayFactoryStoresHelperRequiresContextRebuild() throws Exception {
        final Class<?> type = ArrayRelayController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "helper", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertNotEquals(methodBody(original, "helper"), methodBody(current, "helper"),
            "only helper() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        final RootBeanDefinition product = new RootBeanDefinition(ArrayRelayFactory.class);
        product.setFactoryMethodName("create");
        product.setScope(BeanDefinition.SCOPE_SINGLETON);
        product.getConstructorArgumentValues().addGenericArgumentValue(new RuntimeBeanReference("controller"));
        context.registerBeanDefinition("controller", controller);
        context.registerBeanDefinition("capturedText", product);
        ArrayRelayFactory.creates = 0;
        try {
            context.refresh();
            assertTrue(ArrayRelayFactory.creates > 0);
            final ArrayRelayController existing = context.getBean(ArrayRelayController.class);
            assertEquals("old", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("created", context.getBean("capturedText"));
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            assertEquals("new", existing.helper());
            assertEquals("old", existing.served());
            assertEquals("new", new ArrayRelayController().helper());
            ArrayRelayFactory.creates = 0;
            ArrayRelayController.calls.clear();
            factory.arm();
            assertTrue(ControllerRefreshEvidence.unprovedStoredChange(type, original, factory));
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/ArrayRelayController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(0, ArrayRelayFactory.creates);
            assertTrue(ArrayRelayController.calls.isEmpty(),
                () -> "classification called application code: " + ArrayRelayController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.helper());
            assertEquals("new", new ArrayRelayController().helper());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            ArrayRelayFactory.creates = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            ArrayRelayController.calls.clear();
        }
    }

    @Test
    void mergedDefinitionProcessorCachesEvidenceRequiresContextRebuild() throws Exception {
        final Class<?> type = MergedDefinitionEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "setCached"), methodBody(current, "setCached"));
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("mergedDefinitionEvidenceProcessor",
            new RootBeanDefinition(MergedDefinitionEvidenceProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("mergedDefinitionEvidenceController", controller);
        MergedDefinitionEvidenceProcessor.runs = 0;
        try {
            context.refresh();
            assertTrue(MergedDefinitionEvidenceProcessor.runs > 0);
            final MergedDefinitionEvidenceController existing = context.getBean(MergedDefinitionEvidenceController.class);
            assertEquals("old", existing.evidence());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final MergedDefinitionEvidenceController fresh = new MergedDefinitionEvidenceController();
            assertEquals("new", existing.evidence());
            assertEquals("old", existing.served());
            assertEquals("new", fresh.served());
            final int runs = MergedDefinitionEvidenceProcessor.runs;
            MergedDefinitionEvidenceController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MergedDefinitionEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(runs, MergedDefinitionEvidenceProcessor.runs);
            assertTrue(MergedDefinitionEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + MergedDefinitionEvidenceController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            assertEquals("new", fresh.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            MergedDefinitionEvidenceProcessor.runs = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MergedDefinitionEvidenceController.calls.clear();
        }
    }

    @Test
    void inheritedMergedInterfaceCachesEvidenceRequiresContextRebuild() throws Exception {
        final Class<?> type = MergedDefinitionEvidenceController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "<init>"), methodBody(current, "<init>"));
        assertEquals(methodBody(original, "setCached"), methodBody(current, "setCached"));
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        final GuardedBeanFactory factory = new GuardedBeanFactory();
        final GenericApplicationContext context = new GenericApplicationContext(factory);
        context.registerBeanDefinition("inheritedMergedEvidenceProcessor",
            new RootBeanDefinition(InheritedMergedEvidenceProcessor.class));
        final RootBeanDefinition controller = new RootBeanDefinition(type);
        controller.setScope(BeanDefinition.SCOPE_SINGLETON);
        context.registerBeanDefinition("mergedDefinitionEvidenceController", controller);
        InheritedMergedEvidenceProcessor.runs = 0;
        try {
            context.refresh();
            assertTrue(InheritedMergedEvidenceProcessor.runs > 0);
            final MergedDefinitionEvidenceController existing =
                context.getBean(MergedDefinitionEvidenceController.class);
            assertEquals("old", existing.evidence());
            assertEquals("old", existing.served());
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final MergedDefinitionEvidenceController fresh = new MergedDefinitionEvidenceController();
            assertEquals("new", existing.evidence());
            assertEquals("old", existing.served());
            assertEquals("new", fresh.served());
            final int runs = InheritedMergedEvidenceProcessor.runs;
            MergedDefinitionEvidenceController.calls.clear();
            factory.arm();
            final FakeRuntime runtime = new RegistryRuntime(factory);
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/MergedDefinitionEvidenceController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);
            assertEquals(runs, InheritedMergedEvidenceProcessor.runs);
            assertTrue(MergedDefinitionEvidenceController.calls.isEmpty(),
                () -> "classification called application code: " + MergedDefinitionEvidenceController.calls);
            assertEquals("old", existing.served());
            assertEquals("new", existing.evidence());
            assertEquals("new", fresh.served());
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            factory.disarm();
            InheritedMergedEvidenceProcessor.runs = 0;
            context.close();
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            MergedDefinitionEvidenceController.calls.clear();
        }
    }

    @Test
    void frameworkFinalCallbackMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkFinalCallbackController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkFinalCallbackController existing = new FrameworkFinalCallbackController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkFinalCallbackController fresh = new FrameworkFinalCallbackController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkFinalCallbackController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkFinalCallbackController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkFinalCallbackController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkFinalCallbackController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkFinalCallbackController.calls.clear();
        }
    }

    @Test
    void companionSwitchValueOfMustRequestContextRebuild() throws Exception {
        final Class<?> type = SwitchCompanionController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        SwitchCompanionController.self = null;
        final SwitchCompanionController existing = new SwitchCompanionController();
        SwitchCompanionController.self = existing;
        existing.afterPropertiesSet();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "afterPropertiesSet"), methodBody(current, "afterPropertiesSet"),
            "afterPropertiesSet must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            ControllerRefreshEvidence.rememberCompanionSnapshots(type);
            final SwitchCompanionController fresh = new SwitchCompanionController();
            SwitchCompanionController.self = fresh;
            fresh.afterPropertiesSet();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            SwitchCompanionController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/SwitchCompanionController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(SwitchCompanionController.calls.isEmpty(),
                () -> "classification called application code: " + SwitchCompanionController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            SwitchCompanionController.calls.clear();
            SwitchCompanionController.self = null;
        }
    }

    @Test
    void frameworkUnknownReceiverMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkUnknownReceiverController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkUnknownReceiverController existing = new FrameworkUnknownReceiverController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkUnknownReceiverController fresh = new FrameworkUnknownReceiverController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkUnknownReceiverController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkUnknownReceiverController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkUnknownReceiverController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkUnknownReceiverController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkUnknownReceiverController.calls.clear();
        }
    }

    @Test
    void frameworkReturnedAliasMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkReturnedAliasController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkReturnedAliasController existing = new FrameworkReturnedAliasController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkReturnedAliasController fresh = new FrameworkReturnedAliasController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkReturnedAliasController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkReturnedAliasController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkReturnedAliasController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkReturnedAliasController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkReturnedAliasController.calls.clear();
        }
    }

    @Test
    void frameworkJdkCloseMustRequestContextRebuild() throws Exception {
        final Class<?> type = FrameworkJdkCloseController.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final FrameworkJdkCloseController existing = new FrameworkJdkCloseController();
        assertEquals("old", existing.index());
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertEquals(methodBody(original, "implCloseChannel"), methodBody(current, "implCloseChannel"),
            "implCloseChannel must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final FrameworkJdkCloseController fresh = new FrameworkJdkCloseController();
            assertEquals("old", existing.index());
            assertEquals("new", fresh.index());
            FrameworkJdkCloseController.calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/FrameworkJdkCloseController.groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(FrameworkJdkCloseController.calls.isEmpty(),
                () -> "classification called application code: " + FrameworkJdkCloseController.calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            FrameworkJdkCloseController.calls.clear();
        }
    }

    @Test
    void addedUnusedPrivateControllerHelperRequiresContextRebuild() {
        final Class<?> type = UnusedHelperController.class;
        final byte[] current = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] previous = withoutMethod(current, "unusedConstant");
        assertTrue(methodBody(current, "unusedConstant").contains("unused"));
        assertEquals("", methodBody(previous, "unusedConstant"));
        assertEquals(methodBody(current, "index"), methodBody(previous, "index"));
        GrailsRefreshSequencer.rememberPreviousClassBytes(type, previous);
        UnusedHelperController.calls.clear();
        assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, previous));
        assertFalse(ControllerRefreshEvidence.initializerChanged(type, previous));
        assertFalse(ControllerRefreshEvidence.metadataChanged(type, previous));
        assertTrue(UnusedHelperController.calls.isEmpty(),
            () -> "predicates called application code: " + UnusedHelperController.calls);
        final FakeRuntime runtime = new FakeRuntime();
        final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
            .refreshAfterRedefinition(List.of(artefact(
                "grails-app/controllers/demo/UnusedHelperController.groovy",
                GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

        assertTrue(UnusedHelperController.calls.isEmpty(),
            () -> "classification called application code: " + UnusedHelperController.calls);
        assertTrue(report.contextRebuildRequired(), report.steps()::toString);
        assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
    }

    private static void assertIndyRebuild(final Class<?> type, final boolean lifecycle) throws Exception {
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final Object existing = type.getDeclaredConstructor().newInstance();
        if (lifecycle) {
            type.getMethod("afterPropertiesSet").invoke(existing);
        }
        assertEquals("old", type.getMethod("index").invoke(existing));
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            final Object fresh = type.getDeclaredConstructor().newInstance();
            if (lifecycle) {
                type.getMethod("afterPropertiesSet").invoke(fresh);
            }
            assertEquals("old", type.getMethod("index").invoke(existing));
            assertEquals("new", type.getMethod("index").invoke(fresh));
            final List<String> calls = callsOf(type);
            calls.clear();
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/controllers/demo/" + type.getSimpleName() + ".groovy",
                    GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

            assertTrue(calls.isEmpty(), () -> "classification called application code: " + calls);
            assertTrue(report.contextRebuildRequired(), report.steps()::toString);
            assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            callsOf(type).clear();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> callsOf(final Class<?> type) throws ReflectiveOperationException {
        return (List<String>) type.getField("calls").get(null);
    }

    private static byte[] helperReturning(final byte[] original, final boolean twoConstants) {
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
                if (!"helper".equals(name) || !"()Ljava/lang/String;".equals(descriptor)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (twoConstants) {
                            super.visitLdcInsn("x");
                            super.visitInsn(Opcodes.POP);
                            super.visitLdcInsn("y");
                        } else {
                            super.visitLdcInsn("x;87;ldc:s:y");
                        }
                        super.visitInsn(Opcodes.ARETURN);
                    }

                    @Override
                    public void visitInsn(final int opcode) {
                    }

                    @Override
                    public void visitIntInsn(final int opcode, final int operand) {
                    }

                    @Override
                    public void visitVarInsn(final int opcode, final int variable) {
                    }

                    @Override
                    public void visitTypeInsn(final int opcode, final String type) {
                    }

                    @Override
                    public void visitFieldInsn(
                        final int opcode,
                        final String owner,
                        final String field,
                        final String fieldDescriptor
                    ) {
                    }

                    @Override
                    public void visitMethodInsn(
                        final int opcode,
                        final String owner,
                        final String method,
                        final String methodDescriptor,
                        final boolean interfaceMethod
                    ) {
                    }

                    @Override
                    public void visitInvokeDynamicInsn(
                        final String method,
                        final String methodDescriptor,
                        final org.objectweb.asm.Handle bootstrap,
                        final Object... arguments
                    ) {
                    }

                    @Override
                    public void visitJumpInsn(final int opcode, final org.objectweb.asm.Label label) {
                    }

                    @Override
                    public void visitLabel(final org.objectweb.asm.Label label) {
                    }

                    @Override
                    public void visitLdcInsn(final Object value) {
                    }

                    @Override
                    public void visitIincInsn(final int variable, final int increment) {
                    }

                    @Override
                    public void visitTableSwitchInsn(
                        final int minimum,
                        final int maximum,
                        final org.objectweb.asm.Label defaultLabel,
                        final org.objectweb.asm.Label... labels
                    ) {
                    }

                    @Override
                    public void visitLookupSwitchInsn(
                        final org.objectweb.asm.Label defaultLabel,
                        final int[] keys,
                        final org.objectweb.asm.Label[] labels
                    ) {
                    }

                    @Override
                    public void visitMultiANewArrayInsn(final String arrayDescriptor, final int dimensions) {
                    }

                    @Override
                    public void visitTryCatchBlock(
                        final org.objectweb.asm.Label start,
                        final org.objectweb.asm.Label end,
                        final org.objectweb.asm.Label handler,
                        final String type
                    ) {
                    }

                    @Override
                    public void visitFrame(
                        final int type,
                        final int numLocal,
                        final Object[] local,
                        final int numStack,
                        final Object[] stack
                    ) {
                    }

                    @Override
                    public void visitLineNumber(final int line, final org.objectweb.asm.Label start) {
                    }

                    @Override
                    public void visitLocalVariable(
                        final String variableName,
                        final String variableDescriptor,
                        final String variableSignature,
                        final org.objectweb.asm.Label start,
                        final org.objectweb.asm.Label end,
                        final int index
                    ) {
                    }

                    @Override
                    public void visitMaxs(final int maxStack, final int maxLocals) {
                        super.visitMaxs(1, 1);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] helperAssigning(final byte[] original, final boolean collidingLiteral) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(final String left, final String right) {
                if (left.equals(right)) {
                    return left;
                }
                try {
                    return super.getCommonSuperClass(left, right);
                } catch (final RuntimeException | LinkageError exception) {
                    return "java/lang/Object";
                }
            }
        };
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"helper".equals(name) || !"()Ljava/lang/String;".equals(descriptor)) {
                    return method;
                }
                method.visitCode();
                if (collidingLiteral) {
                    method.visitLdcInsn("x;58:1;ldc:java.lang.String:y");
                    method.visitVarInsn(Opcodes.ASTORE, 1);
                } else {
                    method.visitLdcInsn("x");
                    method.visitVarInsn(Opcodes.ASTORE, 1);
                    method.visitLdcInsn("y");
                    method.visitVarInsn(Opcodes.ASTORE, 1);
                }
                method.visitVarInsn(Opcodes.ALOAD, 1);
                method.visitInsn(Opcodes.ARETURN);
                method.visitMaxs(1, 2);
                method.visitEnd();
                return null;
            }
        }, ClassReader.SKIP_FRAMES);
        return writer.toByteArray();
    }

    private static byte[] replaceStringConstant(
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

    private static GuardedBeanFactory[] linkedFactories(final int count) {
        final GuardedBeanFactory[] registries = new GuardedBeanFactory[count];
        for (int index = 0; index < count; index++) {
            registries[index] = new GuardedBeanFactory();
        }
        for (int index = 0; index < count - 1; index++) {
            registries[index].setParentBeanFactory(registries[index + 1]);
        }
        return registries;
    }

    private static int registryCount(final DefaultListableBeanFactory start) {
        int count = 0;
        DefaultListableBeanFactory current = start;
        while (current != null && count < 16) {
            count++;
            final Object parent = current.getParentBeanFactory();
            current = parent instanceof DefaultListableBeanFactory next ? next : null;
        }
        return count;
    }

    private static void disarm(final GuardedBeanFactory[] registries) {
        for (final GuardedBeanFactory registry : registries) {
            registry.disarm();
        }
    }

    private static void publishDefined(final Class<?> type, final byte[] bytes) {
        DefinedClassBytes.committed(type, bytes);
    }

    private static AnnotationConfigApplicationContext openSpelContext(final Class<?> type) {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setClassLoader(type.getClassLoader());
        context.registerBean(type);
        context.refresh();
        return context;
    }

    private static AnnotationConfigApplicationContext openPropertyAccessContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final Class<?> type = PropertyAccessSpelController.class;
        context.setClassLoader(type.getClassLoader());
        context.registerBean("source", type);
        context.refresh();
        return context;
    }

    private static void assertInjectedEvidenceRequestsRebuild(final Class<?> type, final String simpleName)
        throws Exception {
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        assertFalse(new String(original, java.nio.charset.StandardCharsets.ISO_8859_1).contains("#{"),
            "expression must live on the annotation type");
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(type.getClassLoader());
        final AnnotationConfigApplicationContext existingContext = openSpelContext(type);
        try {
            final Object existing = existingContext.getBean(type);
            assertEquals("old", indexOf(existing));
            final byte[] current = replaceStringConstant(original, "evidence", "old", "new");
            assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
                "toString must stay unchanged");
            assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
                "only evidence() should change");
            final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.redefineClasses(new ClassDefinition(type, current));
            try {
                publishDefined(type, current);
                GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
                try (AnnotationConfigApplicationContext freshContext = openSpelContext(type)) {
                    assertEquals("old", indexOf(existing));
                    assertEquals("new", indexOf(freshContext.getBean(type)));
                }
                clearCalls(type);
                assertTrue(ControllerRefreshEvidence.initializerChanged(type, original));
                assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
                assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
                final FakeRuntime runtime = new FakeRuntime();
                final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                    .refreshAfterRedefinition(List.of(artefact(
                        "grails-app/controllers/demo/" + simpleName + ".groovy",
                        GrailsArtefactType.CONTROLLER, type, false, false)), runtime);

                final List<String> calls = staticCalls(type);
                assertTrue(calls.isEmpty(), () -> "classification called application code: " + calls);
                assertTrue(report.contextRebuildRequired(), report.steps()::toString);
                assertTrue(runtime.invocations.isEmpty(), runtime.invocations::toString);
            } finally {
                instrumentation.redefineClasses(new ClassDefinition(type, original));
                publishDefined(type, original);
                GrailsRefreshSequencer.clearPreviousClassBytes();
                clearCalls(type);
            }
        } finally {
            existingContext.close();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    private static void assertEvidenceBodySkips(final Class<?> type, final String simpleName) throws Exception {
        final byte[] original = ControllerRefreshEvidence.resourceBytes(type);
        final byte[] current = ControllerRefreshEvidence.returningConstant(original, "evidence", "new");
        assertEquals(methodBody(original, "toString"), methodBody(current, "toString"),
            "toString must stay unchanged");
        assertNotEquals(methodBody(original, "evidence"), methodBody(current, "evidence"),
            "only evidence() should change");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        try {
            publishDefined(type, current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(type, original);
            clearCalls(type);
            assertFalse(ControllerRefreshEvidence.initializerChanged(type, original));
            assertFalse(ControllerRefreshEvidence.metadataChanged(type, original));
            assertFalse(ControllerRefreshEvidence.unprovedStoredChange(type, original));
            final FakeRuntime runtime = new FakeRuntime();
            final GrailsRefreshSequencer.RefreshReport report = new GrailsRefreshSequencer()
                .refreshAfterRedefinition(List.of(artefact(
                    "grails-app/services/demo/" + simpleName + ".groovy",
                    GrailsArtefactType.SERVICE, type, false, false)), runtime);

            final List<String> calls = staticCalls(type);
            assertTrue(calls.isEmpty(), () -> "classification called application code: " + calls);
            assertFalse(report.contextRebuildRequired(), report.steps()::toString);
            assertEquals(List.of("remove:" + simpleName), runtime.invocations);
        } finally {
            instrumentation.redefineClasses(new ClassDefinition(type, original));
            publishDefined(type, original);
            GrailsRefreshSequencer.clearPreviousClassBytes();
            clearCalls(type);
        }
    }

    private static String indexOf(final Object instance) throws Exception {
        return (String) instance.getClass().getMethod("index").invoke(instance);
    }

    @SuppressWarnings("unchecked")
    private static List<String> staticCalls(final Class<?> type) throws Exception {
        final java.lang.reflect.Field field = type.getDeclaredField("calls");
        field.setAccessible(true);
        return (List<String>) field.get(null);
    }

    private static void clearCalls(final Class<?> type) throws Exception {
        staticCalls(type).clear();
    }

    private static byte[] withoutMethod(final byte[] bytes, final String methodName) {
        final ClassReader reader = new ClassReader(bytes);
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
                if (methodName.equals(name)) {
                    return null;
                }
                return super.visitMethod(access, name, descriptor, signature, exceptions);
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
                    public void visitLdcInsn(final Object value) {
                        body.append("ldc:").append(value).append(';');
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
                    public void visitFieldInsn(
                        final int opcode,
                        final String owner,
                        final String field,
                        final String fieldDescriptor
                    ) {
                        body.append(opcode).append(':').append(owner).append('.').append(field)
                            .append(fieldDescriptor).append(';');
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return body.toString();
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
                        final org.objectweb.asm.Handle bootstrap,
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

    private static byte[] rewriteIinc(
        final byte[] original,
        final String methodName,
        final int fromIncrement,
        final int toIncrement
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
                    public void visitIincInsn(final int variable, final int increment) {
                        super.visitIincInsn(variable, increment == fromIncrement ? toIncrement : increment);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static GrailsPostRedefinitionHandler handler(final GrailsRuntime runtime) {
        return new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.CONTROLLER, MetadataController.class, false, false)));
    }

    private static GrailsRefreshSequencer.ChangedArtefact artefact(
        final String path,
        final GrailsArtefactType type,
        final Class<?> loadedClass,
        final boolean structural,
        final boolean newlyCreated
    ) {
        return new GrailsRefreshSequencer.ChangedArtefact(Path.of(path), type, loadedClass, structural, newlyCreated);
    }

    private static final class AlphaController {
    }

    private static final class AlphaDomain {
    }

    private static final class AlphaService {
    }

    private static final class AlphaTagLib {
    }

    private static final class Other {
    }

    private static final class ZuluInterceptor {
    }

    private static final class ZuluMappings {
    }

    private static final class ZuluService {
    }

    private static class FakeRuntime implements GrailsRuntime {
        private final List<String> invocations = new ArrayList<>();
        private GrailsOperationResult refreshResult = GrailsOperationResult.completed();

        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            return completedInform(changed, 1);
        }

        protected final GrailsOperationResult completedInform(final Class<?> changed, final int completedCount) {
            invocations.add("inform:" + changed.getSimpleName());
            return GrailsOperationResult.completed(completedCount);
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            invocations.add("refresh");
            return refreshResult;
        }

        @Override
        public GrailsOperationResult republishUrlMappings() {
            invocations.add("mappings");
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult evictTemplateCaches() {
            invocations.add("evict");
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult evictMessageSourceCache() {
            invocations.add("evict-messages");
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult removeMetaClass(final Class<?> type) {
            invocations.add("remove:" + type.getSimpleName());
            return GrailsOperationResult.completed();
        }
    }

    private static final class MetadataController {
        private static String defaultAction = "index";
        private static String namespace = "old";

        public static String getDefaultAction() {
            return defaultAction;
        }

        public static String getNamespace() {
            return namespace;
        }

        public static String evidence() {
            return "controller-v1";
        }

        public String index() {
            return "index-body";
        }
    }

    private static final class NamespaceSource {
        private static String value = "old";

        private static String current() {
            return value;
        }
    }

    private static final class ExternalNamespaceController {
        private static final List<String> calls = new ArrayList<>();

        public static String getDefaultAction() {
            return "index";
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return NamespaceSource.current();
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "external-namespace";
        }
    }

    private static final class MetadataCachingRuntime implements GrailsRuntime {
        private final List<String> invocations = new ArrayList<>();
        private final Class<?> controller;
        private String servedDefaultAction;
        private String servedNamespace;

        private MetadataCachingRuntime(final Class<?> controller) {
            this.controller = controller;
        }

        static MetadataCachingRuntime primed(final Class<?> controller) {
            final MetadataCachingRuntime runtime = new MetadataCachingRuntime(controller);
            runtime.servedDefaultAction = invoke(controller, "getDefaultAction");
            runtime.servedNamespace = invoke(controller, "getNamespace");
            return runtime;
        }

        static MetadataCachingRuntime registered(final Class<?> controller, final String namespace) {
            final MetadataCachingRuntime runtime = new MetadataCachingRuntime(controller);
            runtime.servedDefaultAction = "index";
            runtime.servedNamespace = namespace;
            return runtime;
        }

        String servedDefaultAction() {
            return servedDefaultAction;
        }

        String servedNamespace() {
            return servedNamespace;
        }

        List<String> invocations() {
            return List.copyOf(invocations);
        }

        @Override
        public Optional<GrailsRuntime.ControllerMetadata> controllerMetadata(final Class<?> controllerClass) {
            if (controllerClass != controller) {
                return Optional.empty();
            }
            return Optional.of(new GrailsRuntime.ControllerMetadata(servedDefaultAction, servedNamespace));
        }

        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            invocations.add("inform:" + changed.getSimpleName());
            if (changed == controller) {
                servedDefaultAction = invoke(changed, "getDefaultAction");
                servedNamespace = invoke(changed, "getNamespace");
            }
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            invocations.add("refresh");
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
            invocations.add("remove:" + type.getSimpleName());
            return GrailsOperationResult.completed();
        }

        private static String invoke(final Class<?> type, final String name) {
            try {
                final Method method = type.getDeclaredMethod(name);
                method.setAccessible(true);
                final Object value = method.invoke(null);
                return value == null ? null : String.valueOf(value);
            } catch (final ReflectiveOperationException exception) {
                throw new IllegalStateException(exception);
            }
        }
    }

    private static final class CountingMetadataController {
        private static final List<String> calls = new ArrayList<>();
        private static String defaultAction = "index";
        private static String namespace = "old";

        public static String getDefaultAction() {
            calls.add("getDefaultAction");
            return defaultAction;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return namespace;
        }

        public static String evidence() {
            calls.add("evidence");
            return "controller-v1";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "counting-metadata";
        }
    }

    private static final class ConcatNamespaceController {
        private static final List<String> calls = new ArrayList<>();

        public static String getNamespace() {
            calls.add("getNamespace");
            return "new-" + System.getProperty("tenant");
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class ConstantDefaultActionController {
        public static String getDefaultAction() {
            return "index";
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class ConstantNamespaceController {
        public static String getNamespace() {
            return "old";
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class DelegatingDefaultActionController {
        private static final List<String> calls = new ArrayList<>();

        public static String getDefaultAction() {
            calls.add("getDefaultAction");
            return actionName();
        }

        public static String actionName() {
            return "show";
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class IncrementNamespaceController {
        private static final List<String> calls = new ArrayList<>();

        public static String getNamespace() {
            int i = 0;
            i++;
            if (i < 0) {
                calls.add("getNamespace");
            }
            return "ns";
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class ConstantScopeController {
        public static String getScope() {
            return "prototype";
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class ScopeController {
        private static final List<String> calls = new ArrayList<>();
        private static String scope = "singleton";

        public static String getScope() {
            calls.add("getScope");
            return scope == null ? "singleton" : scope;
        }

        public static String evidence() {
            return "controller-v1";
        }
    }

    private static final class ScopeCachingRuntime implements GrailsRuntime {
        private final List<String> invocations = new ArrayList<>();
        private String servedScope;

        private ScopeCachingRuntime(final String servedScope) {
            this.servedScope = servedScope;
        }

        private String servedScope() {
            return servedScope;
        }

        private List<String> invocations() {
            return List.copyOf(invocations);
        }

        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            invocations.add("inform:" + changed.getSimpleName());
            if (changed == ScopeController.class) {
                servedScope = ScopeController.scope;
            } else if (changed == ConstantScopeController.class) {
                servedScope = "prototype";
            }
            return GrailsOperationResult.completed();
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            invocations.add("refresh");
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
            invocations.add("remove:" + type.getSimpleName());
            return GrailsOperationResult.completed();
        }
    }

    private interface ReloadMarker {
    }

    private static class InheritedMarkerBase {
        ReloadMarker peer;
        String cached;

        public void afterPropertiesSet() {
            cached = String.valueOf(peer);
        }
    }

    private static final class InheritedMarkerController extends InheritedMarkerBase implements ReloadMarker {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class CompanionObjectController {
        private static final List<String> calls = new ArrayList<>();
        private static Object self;
        private String cached;

        public void afterPropertiesSet() {
            cached = new Read().read();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }

        private static final class Read {
            private String read() {
                return String.valueOf(self);
            }
        }
    }

    public static final class SingletonCallbackController implements SmartInitializingSingleton {
        static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        public void afterSingletonsInstantiated() {
            calls.add("afterSingletonsInstantiated");
            cached = index();
        }

        public String index() {
            return "old";
        }

        public String cached() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "singleton-callback";
        }
    }

    private static final class CatchHolderController extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        public void afterPropertiesSet() {
            try {
                Integer.parseInt("x");
            } catch (final RuntimeException caught) {
                cached = String.valueOf(caught);
            }
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkCallbackController extends ApplicationObjectSupport {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        protected void initApplicationContext() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class ObjectConvertController {
        private static final List<String> calls = new ArrayList<>();
        private static ObjectConvertController self;
        private String cached;

        public void afterPropertiesSet() {
            cached = Convert.convert(self);
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }

        private static final class Convert {
            private static String convert(final Object value) {
                return String.valueOf(value);
            }
        }
    }

    private static final class ExplicitJoinCatchController extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        public void afterPropertiesSet() {
            try {
                CompletableFuture.completedFuture(Boolean.TRUE).join();
                throw new IllegalArgumentException("rejected");
            } catch (final RuntimeException caught) {
                cached = String.valueOf(caught);
            }
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkParentCallbackController extends FrameworkLifecycleParent {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        protected void initApplicationContext() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class WebApplicationCallbackController extends WebApplicationObjectSupport {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        protected void initApplicationContext() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public Object getBean(final String name) {
            calls.add("getBean");
            return name;
        }

        public Object getMetaClass() {
            calls.add("getMetaClass");
            return null;
        }

        public void setMetaClass(final Object metaClass) {
            calls.add("setMetaClass");
        }

        public Object getArtefact(final String artefactType, final String name) {
            calls.add("getArtefact");
            return name;
        }

        public Object getGrailsClass() {
            calls.add("getGrailsClass");
            return null;
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "controller";
        }
    }

    private static final class ApplicationObjectSupportCallbackController extends ApplicationObjectSupport {
        private static final List<String> calls = new ArrayList<>();
        private String cached;

        @Override
        protected void initApplicationContext(final ApplicationContext context) {
            super.initApplicationContext(context);
        }

        @Override
        protected void initApplicationContext() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkHelperCallbackController extends FrameworkHelperConstructor {
        private static final List<String> calls = new ArrayList<>();

        @Override
        protected String message() {
            return "old";
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "controller";
        }
    }

    private static final class SuperPrepareController extends FrameworkPrepareChild {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkValueOfController extends FrameworkValueOfConstructor {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkLifecycleValueOfController extends FrameworkValueOfLifecycle {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkLifecycleAppendController extends FrameworkAppendLifecycle {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkLifecycleHelperController extends FrameworkValueOfHelper {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkAppendController extends FrameworkAppendConstructor {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkAppendHelperController extends FrameworkAppendHelper {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkFieldAliasController extends FrameworkFieldAliasConstructor {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkFinalCallbackController extends FrameworkFinalCallback {
        private static final List<String> calls = new ArrayList<>();

        @SuppressWarnings("this-escape")
        private FrameworkFinalCallbackController() {
            seal();
        }

        @Override
        protected void remember() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class SwitchCompanionController {
        private static final List<String> calls = new ArrayList<>();
        private static Object self;
        private String cached;

        public void afterPropertiesSet() {
            cached = new Read().read(1);
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        private String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }

        private static final class Read {
            private String read(final int mode) {
                final Object selected;
                switch (mode) {
                    case 0:
                        selected = null;
                        break;
                    default:
                        selected = self;
                        break;
                }
                return String.valueOf(selected);
            }
        }
    }

    private static final class FrameworkUnknownReceiverController extends FrameworkUnknownReceiverConstructor {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkReturnedAliasController extends FrameworkReturnedAliasConstructor {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class FrameworkJdkCloseController extends FrameworkJdkCloseConstructor {
        private static final List<String> calls = new ArrayList<>();

        @Override
        protected void implCloseChannel() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class UnusedHelperController {
        private static final List<String> calls = new ArrayList<>();

        public String index() {
            return "index";
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        private String evidence() {
            return "old";
        }

        private String unusedConstant() {
            return "unused";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "controller";
        }
    }

    private static final class SpelValueController {
        private static final List<String> calls = new ArrayList<>();

        @Value("#{T(com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest$SpelValueController).evidence()}")
        private String cached;

        private void rememberInjection() {
            cached = evidence();
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    public static final class WhitespaceSpelController {
        private static final List<String> calls = new ArrayList<>();

        @Value("#{T (com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest$WhitespaceSpelController).evidence()}")
        private String cached;

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    public static final class ReflectiveSpelController {
        private static final List<String> calls = new ArrayList<>();

        @Value("#{T(java.lang.Class).forName("
            + "'com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest$ReflectiveSpelController', "
            + "true, T(java.lang.Thread).currentThread().getContextClassLoader()).newInstance().evidence()}")
        private String cached;

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    public static final class PropertyAccessSpelController {
        private static final List<String> calls = new ArrayList<>();

        @Value("#{@source.evidence}")
        private String cached;

        public String index() {
            return cached;
        }

        public String getEvidence() {
            calls.add("getEvidence");
            return evidence();
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    public static final class ConstructorSpelController {
        private static final List<String> calls = new ArrayList<>();
        private final String cached;

        public ConstructorSpelController(@Value("#{T(com.triumphinteractive.reload.grails."
            + "GrailsRefreshSequencerTest$ConstructorSpelController).evidence()}") final String injected) {
            cached = injected;
        }

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class AutowiredEvidenceController {
        private static final List<String> calls = new ArrayList<>();

        @Autowired
        private Object service;

        public String index() {
            return evidence();
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
    @Value("#{T(com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest$MetaValueController).evidence()}")
    public @interface MetaEvidence {
    }

    public static final class MetaValueController {
        private static final List<String> calls = new ArrayList<>();

        @MetaEvidence
        private String cached;

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    @Value("")
    public @interface DefaultedEvidence {
        @AliasFor(annotation = Value.class, attribute = "value")
        String value() default "#{T(com.triumphinteractive.reload.grails.GrailsRefreshSequencerTest$DefaultedEvidenceController).evidence()}";
    }

    public static final class DefaultedEvidenceController {
        private static final List<String> calls = new ArrayList<>();

        @DefaultedEvidence
        private String cached;

        public String index() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    private static final class LiteralValueController {
        private static final List<String> calls = new ArrayList<>();

        @Value("literal-evidence")
        private String cached;

        public String index() {
            return evidence();
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    private static final class PlaceholderValueController {
        private static final List<String> calls = new ArrayList<>();

        @Value("${reload.evidence}")
        private String cached;

        public String index() {
            return evidence();
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return "ns";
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

    public static final class SystemPropertyEvidenceController {
        static final List<String> calls = new ArrayList<>();
        static final AtomicInteger propertyReads = new AtomicInteger();
        private final String cached;

        public SystemPropertyEvidenceController() {
            cached = System.getProperty("reload.evidence");
        }

        public String index() {
            return cached;
        }

        public static String evidence() {
            calls.add("evidence");
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return evidence();
        }
    }

    public static final class UnprovableNamespaceHelperController {
        static final List<String> calls = new ArrayList<>();
        static final AtomicInteger propertyReads = new AtomicInteger();
        private String cached = "unset";

        public String helper() {
            return "old";
        }

        public void remember() {
            cached = helper();
        }

        public String served() {
            return cached;
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return System.getProperty("reload.namespace");
        }
    }

    public static final class SystemPropertyNamespaceController {
        static final List<String> calls = new ArrayList<>();
        static final AtomicInteger propertyReads = new AtomicInteger();

        public static String getDefaultAction() {
            return "index";
        }

        public static String getNamespace() {
            calls.add("getNamespace");
            return System.getProperty("reload.namespace");
        }

        public static String evidence() {
            calls.add("evidence");
            return "old";
        }
    }

    public interface InterfaceCachedInit {
        String evidence();

        void remember(String value);

        default void initialize() {
            remember(evidence());
        }
    }

    public static final class InterfaceInitController implements InterfaceCachedInit {
        static final List<String> calls = new ArrayList<>();
        private String cached = "unset";

        @Override
        public void remember(final String value) {
            cached = value;
        }

        @Override
        public String evidence() {
            calls.add("evidence");
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "interface-init";
        }
    }

    public static final class StaticInitController {
        static final List<String> calls = new ArrayList<>();
        static boolean initializeRan;
        static String cached;

        public static void initialize() {
            initializeRan = true;
            calls.add("initialize");
            cached = evidence();
        }

        public static String evidence() {
            calls.add("evidence");
            return "old";
        }

        public String index() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "static-init";
        }
    }

    public static final class EvidenceThreadGroup extends ThreadGroup {
        public EvidenceThreadGroup() {
            super("evidence");
        }

        @Override
        public int activeCount() {
            ActiveCountEvidenceController.calls.add("activeCount");
            return "new".equals(ActiveCountEvidenceController.evidence()) ? 2 : 1;
        }
    }

    public static final class ActiveCountEvidenceController {
        static final List<String> calls = new ArrayList<>();
        private final int cached;

        public ActiveCountEvidenceController() {
            cached = Thread.activeCount();
        }

        public String index() {
            return Integer.toString(cached);
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "active-count";
        }
    }

    public static final class EvidenceComparator implements Comparator<String> {
        @Override
        public int compare(final String left, final String right) {
            ComparatorEvidenceController.calls.add("compare");
            return "new".equals(ComparatorEvidenceController.evidence()) ? 1 : 0;
        }
    }

    public static final class ComparatorEvidenceController {
        static final List<String> calls = new ArrayList<>();
        static Comparator<String> source;
        private final int cached;

        public ComparatorEvidenceController() {
            cached = Objects.compare("x", "y", source);
        }

        public String index() {
            return Integer.toString(cached);
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "compare-evidence";
        }
    }

    public static final class EvidenceIntSupplier implements IntSupplier {
        @Override
        public int getAsInt() {
            IntSupplierEvidenceController.calls.add("getAsInt");
            return "new".equals(IntSupplierEvidenceController.evidence()) ? 2 : 1;
        }
    }

    public static final class IntSupplierEvidenceController {
        static final List<String> calls = new ArrayList<>();
        static IntSupplier provider;

        private final int cached;

        public IntSupplierEvidenceController() {
            cached = provider.getAsInt();
        }

        public String index() {
            return Integer.toString(cached);
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "supplier-evidence";
        }
    }

    public static final class EvidenceList extends AbstractList<String> {
        @Override
        public boolean add(final String ignored) {
            ListAddEvidenceController.calls.add("add");
            return "new".equals(ListAddEvidenceController.evidence());
        }

        @Override
        public String get(final int index) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int size() {
            return 0;
        }
    }

    public static final class ListAddEvidenceController {
        static final List<String> calls = new ArrayList<>();
        static List<String> source;
        private final String index;

        public ListAddEvidenceController() {
            index = source.add("x") ? "new" : "old";
        }

        public String index() {
            return index;
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "list-add";
        }
    }

    public static final class MutableAllocatedEvidenceList extends AbstractList<String> {
        @Override
        public boolean add(final String ignored) {
            MutableAllocatedListController.calls.add("add");
            return "old".equals(MutableAllocatedListController.evidence());
        }

        @Override
        public String get(final int index) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int size() {
            return 0;
        }
    }

    public static final class MutableAllocatedListController {
        static final List<String> calls = new ArrayList<>();
        static List<String> source = new ArrayList<>();
        private final String cached;

        public MutableAllocatedListController() {
            cached = source.add("x") ? "old" : "new";
        }

        public String index() {
            return cached;
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "mutable-list";
        }
    }

    public static final class MutableAllocatedListMutator {
        public static void install() {
            MutableAllocatedListController.source = new MutableAllocatedEvidenceList();
        }
    }

    public static final class EvidenceStream extends InputStream {
        @Override
        public int read() {
            StreamEvidenceController.calls.add("read");
            return "new".equals(StreamEvidenceController.evidence()) ? 'n' : 'o';
        }
    }

    public static final class StreamEvidenceController {
        static final List<String> calls = new ArrayList<>();
        static InputStream stream;
        private final int cached;

        public StreamEvidenceController() throws Exception {
            cached = stream.read();
        }

        public String index() {
            return Integer.toString(cached);
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "stream-evidence";
        }
    }

    public static final class EvidenceHandler extends URLStreamHandler {
        @Override
        protected URLConnection openConnection(final URL url) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void parseURL(final URL url, final String spec, final int start, final int limit) {
            UrlEvidenceController.calls.add("parseURL");
            final String host = "new".equals(UrlEvidenceController.evidence()) ? "new" : "old";
            setURL(url, "triumph-evidence", host, -1, null, null, null, null, null);
        }
    }

    public static final class UrlEvidenceController {
        static final List<String> calls = new ArrayList<>();
        private final String index;

        @SuppressWarnings("deprecation")
        public UrlEvidenceController() throws Exception {
            index = new URL("triumph-evidence://host").getHost();
        }

        public String index() {
            return index;
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "url-evidence";
        }
    }

    public static final class QualifiedStaticInitController {
        static final List<String> calls = new ArrayList<>();
        static boolean initializeRan;
        static String cached;

        public static void initialize() {
            initializeRan = true;
            calls.add("initialize");
            cached = evidence();
        }

        public void initialize(final int ignored) {
        }

        public static String evidence() {
            return "old";
        }

        public String index() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "qualified-static-init";
        }
    }

    public static final class InitCachedController {
        static final List<String> calls = new ArrayList<>();
        static boolean initializeRan;
        private String cached;

        public void initialize() {
            initializeRan = true;
            cached = index();
        }

        public String index() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "init-cached";
        }
    }

    public static class SupertypeSupplierBase {
    }

    public static final class SupertypeSupplierController extends SupertypeSupplierBase {
        static final List<String> calls = new ArrayList<>();
        static int supplied;
        static boolean initializeRan;
        private String cached;

        public static SupertypeSupplierController supply() {
            supplied++;
            return new SupertypeSupplierController();
        }

        public void initialize() {
            initializeRan = true;
            cached = index();
        }

        public String index() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "supertype-supplier";
        }
    }

    public static final class InitCachedControllerFactory {
        static int creates;

        private InitCachedControllerFactory() {
        }

        public static InitCachedController create() {
            creates++;
            return new InitCachedController();
        }
    }

    public static final class InitCachedControllerSource {
        static int creates;

        public InitCachedController create() {
            creates++;
            return new InitCachedController();
        }
    }

    public static final class CachedController {
        static final List<String> calls = new ArrayList<>();
        static boolean initializeRan;
        private String cached;

        public void initialize() {
            initializeRan = true;
            cached = evidence();
        }

        public String evidence() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "cached";
        }
    }

    public static class SourceFactory {
        static int creates;

        public CachedController create() {
            creates++;
            return new CachedController();
        }
    }

    public static final class OverloadedFactory extends SourceFactory {
        public int create(final int ignored) {
            return ignored;
        }
    }

    public static final class StringFactory {
        static int creates;

        public String create() {
            creates++;
            return "text";
        }
    }

    public static final class CapturingStringFactory {
        static int creates;

        private CapturingStringFactory() {
        }

        public static String create(final HelperController controller) {
            creates++;
            controller.cached = controller.helper();
            return "created";
        }
    }

    public static final class ArrayController {
        static final List<String> calls = new ArrayList<>();
        String[] cached = new String[1];

        public String helper() {
            return "old";
        }

        public String served() {
            return cached[0];
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "array-controller";
        }
    }

    public static final class ArrayStoreFactory {
        static int creates;

        private ArrayStoreFactory() {
        }

        public static String create(final ArrayController controller) {
            creates++;
            controller.cached[0] = controller.helper();
            return "created";
        }
    }

    public static final class MediatedArrayStoreFactory {
        static int creates;

        private MediatedArrayStoreFactory() {
        }

        public static String create(final ArrayController controller) {
            creates++;
            store(controller.cached, controller.helper());
            return "created";
        }

        public static void store(final String[] target, final String value) {
            target[0] = value;
        }
    }

    public static final class NamedHelperFactory {
        static int creates;

        private NamedHelperFactory() {
        }

        public static String create(final ArrayController controller) {
            creates++;
            cache(controller);
            return "created";
        }

        public static void cache(final ArrayController controller) {
            controller.cached[0] = controller.helper();
        }
    }

    public static final class FieldRelayFactory {
        static int creates;
        static final Holder HOLDER = new Holder();

        private FieldRelayFactory() {
        }

        public static String create(final ArrayController controller) {
            creates++;
            HOLDER.held = controller;
            HOLDER.capture();
            return "created";
        }

        static final class Holder {
            ArrayController held;

            void capture() {
                held.cached[0] = held.helper();
            }
        }
    }

    public static final class NoArgActionController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "no-arg-action";
        }
    }

    public static final class NoArgActionFactory {
        static int creates;

        private NoArgActionFactory() {
        }

        public static NoArgActionController create() {
            creates++;
            final NoArgActionController created = new NoArgActionController();
            created.cached = created.action();
            return created;
        }
    }

    public static final class DelegatedActionController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "delegated-action";
        }
    }

    public static final class DelegatedActionFactory {
        static int creates;
        private static final Builder builder = new Builder();

        private DelegatedActionFactory() {
        }

        public static DelegatedActionController create() {
            return builder.build();
        }

        static final class Builder {
            DelegatedActionController build() {
                creates++;
                final DelegatedActionController controller = new DelegatedActionController();
                controller.cached = controller.action();
                return controller;
            }
        }
    }

    public static final class InheritedActionController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "inherited-action";
        }
    }

    public static class InheritedActionFactoryBase {
        static int creates;

        public InheritedActionController create() {
            creates++;
            final InheritedActionController controller = new InheritedActionController();
            controller.cached = controller.action();
            return controller;
        }
    }

    public static final class InheritedActionFactory extends InheritedActionFactoryBase {
    }

    public static final class ShadowedCreateController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            calls.add("action");
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "shadowed-create";
        }
    }

    public static class ShadowedCreateFactoryBase {
        static int creates;

        public ShadowedCreateController create() {
            creates++;
            final ShadowedCreateController controller = new ShadowedCreateController();
            controller.cached = controller.action();
            return controller;
        }
    }

    public static final class ShadowedCreateFactory extends ShadowedCreateFactoryBase {
        public String create(final String ignored) {
            return ignored;
        }
    }

    public static final class HolderArgumentController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "holder-argument";
        }
    }

    public static final class HolderArgumentFactory {
        static int creates;

        private HolderArgumentFactory() {
        }

        public static String create(final Holder holder) {
            creates++;
            holder.controller.cached = holder.controller.action();
            return "created";
        }

        public static final class Holder {
            public final HolderArgumentController controller;

            public Holder(final HolderArgumentController controller) {
                this.controller = controller;
            }
        }
    }

    public static final class FieldBackedNoArgController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "field-backed-no-arg";
        }
    }

    public static final class FieldBackedNoArgFactory {
        static int creates;
        private FieldBackedNoArgController controller;

        public void setController(final FieldBackedNoArgController controller) {
            this.controller = controller;
        }

        public String create() {
            creates++;
            controller.cached = controller.action();
            return "created";
        }
    }

    public static final class DelegatedNoArgController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String action() {
            calls.add("action");
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "delegated-no-arg";
        }
    }

    public static final class CaptureDelegate {
        static int caches;

        private CaptureDelegate() {
        }

        public static String cache(final DelegatedNoArgController controller) {
            caches++;
            controller.cached = controller.action();
            return "created";
        }
    }

    public static final class DelegatedNoArgFactory {
        static int creates;
        private DelegatedNoArgController controller;

        public void setController(final DelegatedNoArgController controller) {
            this.controller = controller;
        }

        public String create() {
            creates++;
            return CaptureDelegate.cache(controller);
        }
    }

    public static final class ExpressionCachedController {
        static final List<String> calls = new ArrayList<>();
        private String cached;

        public void setCached(final String value) {
            cached = value;
        }

        public String action() {
            calls.add("action");
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "expression-cached";
        }
    }

    public static final class ArrayRelayController {
        static final List<String> calls = new ArrayList<>();
        String[] cached = new String[1];

        public String helper() {
            return "old";
        }

        public String served() {
            return cached[0];
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "array-relay";
        }
    }

    public static final class ArrayRelayFactory {
        static int creates;
        static final Holder holder = new Holder();

        private ArrayRelayFactory() {
        }

        public static String create(final ArrayRelayController controller) {
            creates++;
            holder.items[0] = controller;
            holder.capture();
            return "created";
        }

        static final class Holder {
            final ArrayRelayController[] items = new ArrayRelayController[1];

            void capture() {
                items[0].cached[0] = items[0].helper();
            }
        }
    }

    public static final class ObjectActionSupplier {
        static int supplied;

        private ObjectActionSupplier() {
        }

        public static NoArgActionController supply() {
            supplied++;
            final NoArgActionController controller = new NoArgActionController();
            controller.cached = controller.action();
            return controller;
        }
    }

    public static final class EvidenceSupplierController {
        static final List<String> calls = new ArrayList<>();
        static int supplied;
        private String cached;

        public static EvidenceSupplierController supply() {
            supplied++;
            final EvidenceSupplierController created = new EvidenceSupplierController();
            created.cached = created.evidence();
            return created;
        }

        public String evidence() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "evidence-supplier";
        }
    }

    public static final class MergedDefinitionEvidenceController {
        static final List<String> calls = new ArrayList<>();
        private String cached;

        public void setCached(final String value) {
            cached = value;
        }

        public String evidence() {
            return "old";
        }

        public String served() {
            return cached != null ? cached : evidence();
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "merged-definition";
        }
    }

    public static final class MergedDefinitionEvidenceProcessor implements MergedBeanDefinitionPostProcessor {
        static int runs;

        @Override
        public void postProcessMergedBeanDefinition(
            final RootBeanDefinition beanDefinition, final Class<?> beanType, final String beanName
        ) {
            runs++;
            if (MergedDefinitionEvidenceController.class.equals(beanType)) {
                beanDefinition.getPropertyValues().add(
                    "cached", new MergedDefinitionEvidenceController().evidence());
            }
        }

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            return bean;
        }
    }

    public interface InheritedMergedEvidence extends MergedBeanDefinitionPostProcessor {
    }

    public static final class InheritedMergedEvidenceProcessor implements InheritedMergedEvidence {
        static int runs;

        @Override
        public void postProcessMergedBeanDefinition(
            final RootBeanDefinition beanDefinition, final Class<?> beanType, final String beanName
        ) {
            runs++;
            if (MergedDefinitionEvidenceController.class.equals(beanType)) {
                beanDefinition.getPropertyValues().add(
                    "cached", new MergedDefinitionEvidenceController().evidence());
            }
        }

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            return bean;
        }
    }

    public static final class MultiInitController {
        static final List<String> calls = new ArrayList<>();
        static boolean initializeRan;
        static boolean prepareRan;
        private String cached;

        public void prepare() {
            prepareRan = true;
        }

        public void initialize() {
            initializeRan = true;
            cached = index();
        }

        public String index() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "multi-init";
        }
    }

    public static final class PlainIndexedController {
        static final List<String> calls = new ArrayList<>();

        public String index() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "plain";
        }
    }

    public static final class UnrelatedConcreteProduct {
        public void initialize() {
        }
    }

    public static class TargetTypedController {
        static final List<String> calls = new ArrayList<>();
        static int supplied;

        public static TargetTypedController supplyChild() {
            supplied++;
            return new CachedChild();
        }

        public String index() {
            return "old";
        }

        public String served() {
            return null;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "target-typed";
        }

        public static final class CachedChild extends TargetTypedController {
            static boolean initializeRan;
            private String cached;

            public void initialize() {
                initializeRan = true;
                cached = index();
            }

            @Override
            public String served() {
                return cached;
            }
        }
    }

    public static final class FinalArrayListController {
        static final List<String> values = new ArrayList<>();
        static final List<String> calls = new ArrayList<>();

        public FinalArrayListController() {
            values.add("kept");
        }

        public String index() {
            return "kept";
        }

        public static String evidence() {
            return "old";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "final-array-list";
        }
    }

    public static final class HelperController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String helper() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "helper-controller";
        }
    }

    public static final class NoopHelperProcessor implements BeanPostProcessor {
        private static final org.apache.commons.logging.Log LOG =
            org.apache.commons.logging.LogFactory.getLog(NoopHelperProcessor.class);

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("noop");
            }
            return bean;
        }
    }

    public static final class CachingHelperProcessor implements BeanPostProcessor {
        static int runs;

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            runs++;
            if (bean instanceof HelperController controller) {
                controller.cached = controller.helper();
            }
            return bean;
        }
    }

    public interface HelperCapture {
        void capture(Object bean);
    }

    public static final class ActualHelperCapture implements HelperCapture {
        @Override
        public void capture(final Object bean) {
            if (bean instanceof HelperController controller) {
                controller.cached = controller.helper();
            }
        }
    }

    public static final class InterfaceAfterCaptureProcessor implements BeanPostProcessor {
        private final HelperCapture delegate = new ActualHelperCapture();

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            delegate.capture(bean);
            return bean;
        }
    }

    public static final class InterfaceBeforeCaptureProcessor implements BeanPostProcessor {
        private final HelperCapture delegate = new ActualHelperCapture();

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            delegate.capture(bean);
            return bean;
        }
    }

    public static final class InterfaceInstantiationCaptureProcessor implements InstantiationAwareBeanPostProcessor {
        private final HelperCapture delegate = new ActualHelperCapture();

        @Override
        public Object postProcessBeforeInstantiation(final Class<?> beanClass, final String beanName) {
            delegate.capture(beanClass);
            return null;
        }
    }

    public static final class AfterInstantiationCaptureProcessor implements InstantiationAwareBeanPostProcessor {
        @Override
        public boolean postProcessAfterInstantiation(final Object bean, final String beanName) {
            if (bean instanceof HelperController controller) {
                controller.cached = controller.helper();
            }
            return true;
        }
    }

    public static final class PropertiesCaptureProcessor implements InstantiationAwareBeanPostProcessor {
        @Override
        public PropertyValues postProcessProperties(
            final PropertyValues values, final Object bean, final String beanName
        ) {
            if (bean instanceof HelperController controller) {
                controller.cached = controller.helper();
            }
            return values;
        }
    }

    public static final class ConsumerCaptureProcessor implements BeanPostProcessor {
        private static final Consumer<Object> CONSUMER = bean -> {
            if (bean instanceof HelperController controller) {
                controller.cached = controller.helper();
            }
        };

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            CONSUMER.accept(bean);
            return bean;
        }
    }

    public static final class StaleEvidenceController {
        static final List<String> calls = new ArrayList<>();
        Object alias;
        public String cached;

        public String helper() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return helper();
        }
    }

    public static final class ValueOfEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = String.valueOf(bean);
            }
            return bean;
        }
    }

    public static final class FieldAliasEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.alias = bean;
                controller.cached = String.valueOf(controller.alias);
            }
            return bean;
        }
    }

    public static final class ArrayElementEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                final Object[] aliases = {bean};
                controller.cached = String.valueOf(aliases[0]);
            }
            return bean;
        }
    }

    public static final class RequireNonNullEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = Objects.requireNonNull(bean).toString();
            }
            return bean;
        }
    }

    public static final class SingletonListEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = java.util.Collections.singletonList(bean).get(0).toString();
            }
            return bean;
        }
    }

    public static class NoopCapture {
        public void capture(final Object bean) {
        }
    }

    public static class StoringCapture extends NoopCapture {
        @Override
        public void capture(final Object bean) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = controller.helper();
            }
        }
    }

    public static final class OverriddenHelperCaptureProcessor implements BeanPostProcessor {
        private final NoopCapture helper = new StoringCapture();

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            helper.capture(bean);
            return bean;
        }
    }

    public interface EvidenceMarker {
        String message();
    }

    public static class ProxyHostController {
        static final List<String> calls = new ArrayList<>();
        String cached;

        public String helper() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "proxy-host";
        }
    }

    public static final class ProxyEvidenceController extends ProxyHostController implements EvidenceMarker {
        @Override
        public String message() {
            return helper();
        }
    }

    public static final class ProxyInstanceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof EvidenceMarker marker && bean instanceof ProxyHostController controller) {
                controller.cached = marker.message();
            }
            return bean;
        }
    }

    public static final class CatchEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            try {
                Integer.parseInt("x");
            } catch (final RuntimeException ignored) {
                remember(bean);
            }
            return bean;
        }

        private void remember(final Object bean) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = controller.helper();
            }
        }
    }

    public static class BaseEvidenceProcessor implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            remember(bean);
            return bean;
        }

        void remember(final Object bean) {
        }
    }

    public static final class OverrideEvidenceProcessor extends BaseEvidenceProcessor {
        @Override
        void remember(final Object bean) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = controller.helper();
            }
        }
    }

    public static final class MulticasterController implements ApplicationListener<ApplicationEvent> {
        static final List<String> calls = new ArrayList<>();
        private String cached;

        public String helper() {
            return "old";
        }

        public String served() {
            return cached != null ? cached : helper();
        }

        @Override
        public void onApplicationEvent(final ApplicationEvent event) {
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "multicaster-controller";
        }
    }

    public static class CachingMulticaster extends SimpleApplicationEventMulticaster {
        @Override
        public void addApplicationListener(final ApplicationListener<?> listener) {
            if (listener instanceof MulticasterController controller) {
                controller.cached = controller.helper();
            }
            super.addApplicationListener(listener);
        }
    }

    private static void installNativeUnsafeAlias() throws Exception {
        final Class<?> type = UnsafeAliasProcessor.class;
        final byte[] current = nativeUnsafeAlias(ControllerRefreshEvidence.resourceBytes(type));
        final String pool = new String(current, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(pool.contains("sun/misc/Unsafe"), "native alias body missing");
        assertTrue(pool.contains("(Ljava/lang/Object;JLjava/lang/Object;)V"), "putObject descriptor missing");
        final Instrumentation instrumentation = InstrumentationHolder.get().orElseThrow();
        instrumentation.redefineClasses(new ClassDefinition(type, current));
        publishDefined(type, current);
    }

    private static byte[] nativeUnsafeAlias(final byte[] original) {
        final ClassReader reader = new ClassReader(original);
        final String owner = reader.getClassName();
        final String stale = StaleEvidenceController.class.getName().replace('.', '/');
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(final String left, final String right) {
                if (left.equals(right)) {
                    return left;
                }
                try {
                    return super.getCommonSuperClass(left, right);
                } catch (final RuntimeException | LinkageError exception) {
                    return "java/lang/Object";
                }
            }
        };
        final String descriptor = "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;";
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String methodDescriptor,
                final String signature,
                final String[] exceptions
            ) {
                final MethodVisitor method = super.visitMethod(access, name, methodDescriptor, signature, exceptions);
                if (!"postProcessAfterInitialization".equals(name) || !descriptor.equals(methodDescriptor)) {
                    return method;
                }
                final Label skip = new Label();
                method.visitCode();
                method.visitVarInsn(Opcodes.ALOAD, 1);
                method.visitTypeInsn(Opcodes.INSTANCEOF, stale);
                method.visitJumpInsn(Opcodes.IFEQ, skip);
                method.visitVarInsn(Opcodes.ALOAD, 1);
                method.visitTypeInsn(Opcodes.CHECKCAST, stale);
                method.visitVarInsn(Opcodes.ASTORE, 3);
                method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "unsafe", "()Ljava/lang/Object;", false);
                method.visitTypeInsn(Opcodes.CHECKCAST, "sun/misc/Unsafe");
                method.visitVarInsn(Opcodes.ALOAD, 0);
                method.visitFieldInsn(Opcodes.GETSTATIC, owner, "HELD", "J");
                method.visitVarInsn(Opcodes.ALOAD, 1);
                method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "sun/misc/Unsafe", "putObject",
                    "(Ljava/lang/Object;JLjava/lang/Object;)V", false);
                method.visitVarInsn(Opcodes.ALOAD, 3);
                method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "unsafe", "()Ljava/lang/Object;", false);
                method.visitTypeInsn(Opcodes.CHECKCAST, "sun/misc/Unsafe");
                method.visitVarInsn(Opcodes.ALOAD, 0);
                method.visitFieldInsn(Opcodes.GETSTATIC, owner, "HELD", "J");
                method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "sun/misc/Unsafe", "getObject",
                    "(Ljava/lang/Object;J)Ljava/lang/Object;", false);
                method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "toString",
                    "()Ljava/lang/String;", false);
                method.visitFieldInsn(Opcodes.PUTFIELD, stale, "cached", "Ljava/lang/String;");
                method.visitLabel(skip);
                method.visitVarInsn(Opcodes.ALOAD, 1);
                method.visitInsn(Opcodes.ARETURN);
                method.visitMaxs(0, 0);
                method.visitEnd();
                return null;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return writer.toByteArray();
    }

    private static Class<?> excludedConstructorHelperProcessor() throws Exception {
        final Class<?> source = ConstructorHelperCaptureProcessor.class;
        final byte[] original = ControllerRefreshEvidence.resourceBytes(source);
        final String from = source.getName().replace('.', '/');
        final String to = "org/springframework/reload/ConstructorHelperCaptureProcessor";
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(final String left, final String right) {
                if (left.equals(right)) {
                    return left;
                }
                try {
                    return super.getCommonSuperClass(left, right);
                } catch (final RuntimeException | LinkageError exception) {
                    return "java/lang/Object";
                }
            }
        };
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(
                final int version,
                final int access,
                final String name,
                final String signature,
                final String superName,
                final String[] interfaces
            ) {
                super.visit(version, access, to, signature, superName, interfaces);
            }

            @Override
            public void visitNestHost(final String nestHost) {
            }

            @Override
            public void visitNestMember(final String nestMember) {
            }

            @Override
            public void visitOuterClass(final String owner, final String name, final String descriptor) {
            }

            @Override
            public void visitInnerClass(
                final String name, final String outerName, final String innerName, final int access
            ) {
            }

            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                return new MethodVisitor(Opcodes.ASM9,
                    super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    @Override
                    public void visitTypeInsn(final int opcode, final String type) {
                        super.visitTypeInsn(opcode, from.equals(type) ? to : type);
                    }

                    @Override
                    public void visitFieldInsn(
                        final int opcode, final String owner, final String field, final String fieldDescriptor
                    ) {
                        super.visitFieldInsn(opcode, from.equals(owner) ? to : owner, field, fieldDescriptor);
                    }

                    @Override
                    public void visitMethodInsn(
                        final int opcode,
                        final String owner,
                        final String method,
                        final String methodDescriptor,
                        final boolean interfaceMethod
                    ) {
                        super.visitMethodInsn(opcode, from.equals(owner) ? to : owner, method, methodDescriptor,
                            interfaceMethod);
                    }

                    @Override
                    public void visitLdcInsn(final Object value) {
                        if (value instanceof org.objectweb.asm.Type type && from.equals(type.getInternalName())) {
                            super.visitLdcInsn(org.objectweb.asm.Type.getObjectType(to));
                            return;
                        }
                        super.visitLdcInsn(value);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        final byte[] relocated = writer.toByteArray();
        final ClassLoader loader = new ClassLoader(GrailsRefreshSequencerTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(final String name) throws ClassNotFoundException {
                if (!"org.springframework.reload.ConstructorHelperCaptureProcessor".equals(name)) {
                    throw new ClassNotFoundException(name);
                }
                return defineClass(name, relocated, 0, relocated.length);
            }

            @Override
            public InputStream getResourceAsStream(final String name) {
                if ("org/springframework/reload/ConstructorHelperCaptureProcessor.class".equals(name)) {
                    return new ByteArrayInputStream(relocated);
                }
                return super.getResourceAsStream(name);
            }
        };
        final Class<?> defined = Class.forName(
            "org.springframework.reload.ConstructorHelperCaptureProcessor", true, loader);
        DefinedClassBytes.committed(defined, relocated);
        return defined;
    }

    public static final class UnsafeAliasProcessor implements BeanPostProcessor {
        private static final Object UNSAFE = unsafe();
        private static final long HELD = objectFieldOffset(heldField());
        private Object held;

        private static Object unsafe() {
            try {
                final Class<?> type = Class.forName("sun.misc.Unsafe");
                final Field field = type.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                return field.get(null);
            } catch (final ReflectiveOperationException exception) {
                throw new IllegalStateException(exception);
            }
        }

        private static long objectFieldOffset(final Field field) {
            try {
                final Method offset = UNSAFE.getClass().getMethod("objectFieldOffset", Field.class);
                return (long) offset.invoke(UNSAFE, field);
            } catch (final ReflectiveOperationException exception) {
                throw new IllegalStateException(exception);
            }
        }

        private static Field heldField() {
            try {
                return UnsafeAliasProcessor.class.getDeclaredField("held");
            } catch (final NoSuchFieldException exception) {
                throw new IllegalStateException(exception);
            }
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller) {
                try {
                    final Method put = UNSAFE.getClass().getMethod(
                        "putObject", Object.class, long.class, Object.class);
                    final Method get = UNSAFE.getClass().getMethod("getObject", Object.class, long.class);
                    put.invoke(UNSAFE, this, HELD, bean);
                    final Object alias = get.invoke(UNSAFE, this, HELD);
                    controller.cached = alias.toString();
                } catch (final ReflectiveOperationException exception) {
                    throw new IllegalStateException(exception);
                }
            }
            return bean;
        }
    }

    public static class HierarchyCaptureBase implements BeanPostProcessor {
        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            return bean;
        }

        public void witness(final Object bean) {
        }
    }

    public static class HierarchyCaptureMid extends HierarchyCaptureBase {
        @Override
        public void witness(final Object bean) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = controller.helper();
            }
        }
    }

    public static final class HierarchyCaptureLeaf extends HierarchyCaptureMid {
        private final HierarchyCaptureBase other = new HierarchyCaptureMid();

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            other.witness(bean);
            return bean;
        }

        @Override
        public void witness(final Object bean) {
        }
    }

    public static class EarlyPeer {
        public EarlyPeer(final EarlyActionController controller) {
        }
    }

    public static final class EarlyActionController {
        static final List<String> calls = new ArrayList<>();
        private String cached;

        public void setPeer(final EarlyPeer peer) {
        }

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "early-action";
        }
    }

    public static final class EarlyCacheProcessor implements SmartInstantiationAwareBeanPostProcessor {
        @Override
        public Object getEarlyBeanReference(final Object bean, final String beanName) {
            if (bean instanceof EarlyActionController controller) {
                controller.cached = controller.action();
            }
            return bean;
        }
    }

    public static final class CandidateConstructorProcessor implements SmartInstantiationAwareBeanPostProcessor {
        private String held;

        @Override
        public Constructor<?>[] determineCandidateConstructors(final Class<?> beanClass, final String beanName) {
            if (beanClass == StaleEvidenceController.class) {
                held = new StaleEvidenceController().helper();
            }
            return null;
        }

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller && held != null) {
                controller.cached = held;
            }
            return bean;
        }
    }

    public static final class PredictBeanTypePeer {
        public PredictBeanTypePeer(final StaleEvidenceController controller) {
        }
    }

    public static final class PredictBeanTypeEvidenceProcessor implements SmartInstantiationAwareBeanPostProcessor {
        private String held;

        @Override
        public Class<?> predictBeanType(final Class<?> beanClass, final String beanName) {
            if (beanClass == StaleEvidenceController.class) {
                StaleEvidenceController.calls.add("predictBeanType");
                held = new StaleEvidenceController().helper();
            }
            return null;
        }

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
            if (bean instanceof StaleEvidenceController controller && held != null) {
                controller.cached = held;
            }
            return bean;
        }
    }

    public static final class ConstructorHelperCapture {
        public static String read() {
            StaleEvidenceController.calls.add("read");
            return new StaleEvidenceController().helper();
        }
    }

    public static final class ConstructorHelperCaptureProcessor implements SmartInstantiationAwareBeanPostProcessor {
        private String held;

        @Override
        public Constructor<?>[] determineCandidateConstructors(final Class<?> type, final String name) {
            if (type == StaleEvidenceController.class) {
                held = ConstructorHelperCapture.read();
            }
            return null;
        }

        @Override
        public Object postProcessBeforeInitialization(final Object bean, final String name) {
            if (bean instanceof StaleEvidenceController controller) {
                controller.cached = held;
            }
            return bean;
        }
    }

    public static final class SuppliedActionController {
        static final List<String> calls = new ArrayList<>();
        static int supplied;
        private String cached;

        public static SuppliedActionController supply() {
            supplied++;
            final SuppliedActionController created = new SuppliedActionController();
            created.cached = created.action();
            return created;
        }

        public String action() {
            return "old";
        }

        public String served() {
            return cached;
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "supplied-action";
        }
    }

    private static final class RegistryRuntime extends FakeRuntime {
        private final BeanDefinitionRegistry registry;

        private RegistryRuntime(final BeanDefinitionRegistry registry) {
            this.registry = registry;
        }

        @Override
        public Optional<BeanDefinitionRegistry> beanDefinitionRegistry() {
            return Optional.of(registry);
        }
    }

    public static final class LiteralCollisionController {
        static final List<String> calls = new ArrayList<>();
        private final String cached;

        @SuppressWarnings("this-escape")
        public LiteralCollisionController() {
            cached = helper();
        }

        public String index() {
            return cached;
        }

        public String helper() {
            return "x;87;ldc:s:y";
        }

        @Override
        public String toString() {
            calls.add("toString");
            return "literal-collision";
        }
    }

    private static final class GuardedBeanFactory extends DefaultListableBeanFactory {
        private static final long serialVersionUID = 1L;
        private boolean armed;
        private boolean failNames;
        private boolean failProcessors;

        private void arm() {
            armed = true;
        }

        private void armNameFailure() {
            failNames = true;
            armed = true;
        }

        private void armProcessorFailure() {
            failProcessors = true;
        }

        private void disarm() {
            armed = false;
            failNames = false;
            failProcessors = false;
        }

        @Override
        public List<BeanPostProcessor> getBeanPostProcessors() {
            if (failProcessors) {
                throw new IllegalStateException("getBeanPostProcessors");
            }
            return super.getBeanPostProcessors();
        }

        private void reject(final String call) {
            if (armed) {
                throw new IllegalStateException("classification called " + call);
            }
        }

        @Override
        public String[] getBeanDefinitionNames() {
            if (failNames) {
                throw new IllegalStateException("getBeanDefinitionNames");
            }
            return super.getBeanDefinitionNames();
        }

        @Override
        protected <T> T doGetBean(
            final String name,
            final Class<T> requiredType,
            final Object[] args,
            final boolean typeCheckOnly
        ) {
            reject("getBean");
            return super.doGetBean(name, requiredType, args, typeCheckOnly);
        }

        @Override
        public <T> T getBean(final Class<T> requiredType) {
            reject("getBean");
            return super.getBean(requiredType);
        }

        @Override
        public String[] getBeanNamesForType(final Class<?> type) {
            reject("getBeanNamesForType");
            return super.getBeanNamesForType(type);
        }

        @Override
        public String[] getBeanNamesForType(
            final Class<?> type,
            final boolean includeNonSingletons,
            final boolean allowEagerInit
        ) {
            reject("getBeanNamesForType");
            return super.getBeanNamesForType(type, includeNonSingletons, allowEagerInit);
        }

        @Override
        public String[] getBeanNamesForType(final ResolvableType type) {
            reject("getBeanNamesForType");
            return super.getBeanNamesForType(type);
        }

        @Override
        public String[] getBeanNamesForType(
            final ResolvableType type,
            final boolean includeNonSingletons,
            final boolean allowEagerInit
        ) {
            reject("getBeanNamesForType");
            return super.getBeanNamesForType(type, includeNonSingletons, allowEagerInit);
        }

        @Override
        public <T> Map<String, T> getBeansOfType(final Class<T> type) {
            reject("getBeansOfType");
            return super.getBeansOfType(type);
        }

        @Override
        public <T> Map<String, T> getBeansOfType(
            final Class<T> type,
            final boolean includeNonSingletons,
            final boolean allowEagerInit
        ) {
            reject("getBeansOfType");
            return super.getBeansOfType(type, includeNonSingletons, allowEagerInit);
        }
    }
}

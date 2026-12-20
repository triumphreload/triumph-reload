package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import groovy.lang.GroovyObjectSupport;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.core.annotation.AliasFor;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.MemberShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

class GrailsPlainJavaEnhancedPostRedefinitionTest {
    private static final MemberShape ADDED_FIELD =
        new MemberShape("enhancedMarker", "Ljava/lang/String;", Opcodes.ACC_PRIVATE, List.of());
    private static final MemberShape ADDED_METHOD =
        new MemberShape("added", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC, List.of());

    @AfterEach
    void clearSnapshots() {
        GrailsRefreshSequencer.clearPreviousClassBytes();
    }

    @Test
    void approvesPlainJavaServiceWithUnrelatedSingletonsFactoryBeansAndLazyFrameworkFactories() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition unrelatedFactoryBean = new RootBeanDefinition(UnrelatedFactoryBean.class);
            unrelatedFactoryBean.setDestroyMethodName(AbstractBeanDefinition.INFER_METHOD);
            context.registerBeanDefinition("unrelatedFactoryBean", unrelatedFactoryBean);
            context.registerBeanDefinition("unrelatedConfig", new RootBeanDefinition(UnrelatedConfig.class));
            final RootBeanDefinition lazyUnrelated = new RootBeanDefinition();
            lazyUnrelated.setFactoryBeanName("unrelatedConfig");
            lazyUnrelated.setFactoryMethodName("produceString");
            lazyUnrelated.setDestroyMethodName(AbstractBeanDefinition.INFER_METHOD);
            lazyUnrelated.setLazyInit(true);
            context.registerBeanDefinition("lazyUnrelated", lazyUnrelated);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(original, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);

            final RecordingRegistryRuntime runtime = new RecordingRegistryRuntime(context.getDefaultListableBeanFactory());
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                runtime,
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));

            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            final PostRedefinitionOutcome outcome = handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class));

            assertTrue(outcome.success(), outcome::detail);
            assertFalse(outcome.contextRebuildRequired(), outcome::detail);
            assertEquals(List.of("remove:" + PlainService.class.getSimpleName()), runtime.invocations);
        }
    }

    @Test
    void approvesPlainJavaControllerCallingApplicationContextGetBeanInNonEscapingConstructor() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(PlainController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("plainController", controllerDef);
            context.refresh();

            final Path source = controllerSource("PlainController.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainController.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainController.class, original);

            final RecordingRegistryRuntime runtime = new RecordingRegistryRuntime(context.getDefaultListableBeanFactory());
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                runtime,
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.CONTROLLER, PlainController.class, false, false)));

            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainController.class, original, List.of());
            final PostRedefinitionOutcome outcome = handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainController.class));

            assertTrue(outcome.success(), outcome::detail);
            assertFalse(outcome.contextRebuildRequired(), outcome::detail);
        }
    }

    @Test
    void approvesJointCompileBatchWithUnchangedCompanionClassChanges() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.refresh();

            final Path serviceSource = serviceSource("PlainService.java");
            final Path otherSource = serviceSource("OtherCompanion.java");
            final byte[] serviceBytes = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] otherBytes = ControllerRefreshEvidence.resourceBytes(OtherCompanion.class);
            final ClassShape otherShape = ClassShapeReader.read(otherBytes);
            final EnhancedRedefinitionRequest.ClassChange unchangedCompanion =
                new EnhancedRedefinitionRequest.ClassChange(
                    OtherCompanion.class.getName(), otherSource, true, Optional.of(OtherCompanion.class),
                    otherShape, otherShape, ShapeComparator.compare(otherShape, otherShape));
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, serviceBytes);

            final RecordingRegistryRuntime runtime = new RecordingRegistryRuntime(context.getDefaultListableBeanFactory());
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                runtime,
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    serviceSource, GrailsArtefactType.SERVICE, PlainService.class, false, false)));

            final EnhancedRedefinitionRequest request = enhancedRequest(
                serviceSource, PlainService.class, serviceBytes, List.of(unchangedCompanion));
            final PostRedefinitionOutcome outcome = handler.afterRedefinition(
                List.of(serviceSource), Optional.of(request), List.of(PlainService.class));

            assertTrue(outcome.success(), outcome::detail);
            assertFalse(outcome.contextRebuildRequired(), outcome::detail);
        }
    }

    @Test
    void rejectsWhenPreRedefinitionSnapshotOrRegistryIsMissing() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, original, List.of());

            // Missing pre-redefinition snapshot must fail closed.
            final GrailsPostRedefinitionHandler noSnapshotHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(noSnapshotHandler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class)).contextRebuildRequired());

            // Missing registry must fail closed even when snapshot is present.
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, original);
            final GrailsPostRedefinitionHandler noRegistryHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(null),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(noRegistryHandler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class)).contextRebuildRequired());
        }
    }

    @Test
    void rejectsWhenConstructorMutatesOrEscapesThisOrStaticMethodChanges() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(PlainController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("plainController", controllerDef);
            final RootBeanDefinition escapingDef = new RootBeanDefinition(EscapingController.class);
            escapingDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("escapingController", escapingDef);
            context.refresh();

            final Path controllerPath = controllerSource("PlainController.java");
            final byte[] originalController = ControllerRefreshEvidence.resourceBytes(PlainController.class);

            // Changed constructor bytecode (simulated by injecting a NOP into previous <init>).
            GrailsRefreshSequencer.rememberPreviousClassBytes(
                PlainController.class, withNopInMethod(originalController, "<init>"));
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    controllerPath, GrailsArtefactType.CONTROLLER, PlainController.class, false, false)));
            final EnhancedRedefinitionRequest controllerRequest = enhancedRequest(
                controllerPath, PlainController.class, originalController, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(controllerPath), Optional.of(controllerRequest), List.of(PlainController.class))
                .contextRebuildRequired());

            // Changed static method bytecode while constructor calls applicationContext.getBean().
            GrailsRefreshSequencer.rememberPreviousClassBytes(
                PlainController.class, withNopInMethod(originalController, "format"));
            assertTrue(handler.afterRedefinition(
                List.of(controllerPath), Optional.of(controllerRequest), List.of(PlainController.class))
                .contextRebuildRequired());

            // Constructor that escapes 'this' into an instance helper must rebuild.
            final Path escapingPath = controllerSource("EscapingController.java");
            final byte[] originalEscaping = ControllerRefreshEvidence.resourceBytes(EscapingController.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(EscapingController.class, originalEscaping);
            final GrailsPostRedefinitionHandler escapingHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    escapingPath, GrailsArtefactType.CONTROLLER, EscapingController.class, false, false)));
            final EnhancedRedefinitionRequest escapingRequest = enhancedRequest(
                escapingPath, EscapingController.class, originalEscaping, List.of());
            assertTrue(escapingHandler.afterRedefinition(
                List.of(escapingPath), Optional.of(escapingRequest), List.of(EscapingController.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsWhenOwnDefinitionHasFactoryMethodOrInheritedFactoryOverloadMayProduceTarget() {
        try (GenericApplicationContext factoryOwnContext = new GenericApplicationContext()) {
            factoryOwnContext.registerBeanDefinition("plainServiceFactory", new RootBeanDefinition(PlainServiceFactory.class));
            final RootBeanDefinition ownViaFactory = new RootBeanDefinition();
            ownViaFactory.setFactoryBeanName("plainServiceFactory");
            ownViaFactory.setFactoryMethodName("create");
            factoryOwnContext.registerBeanDefinition("plainService", ownViaFactory);
            factoryOwnContext.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, original);
            final EnhancedRedefinitionRequest request = enhancedRequest(source, PlainService.class, original, List.of());
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(factoryOwnContext.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class)).contextRebuildRequired());
        }

        try (GenericApplicationContext overloadContext = new GenericApplicationContext()) {
            overloadContext.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            overloadContext.registerBeanDefinition("overloadedFactory", new RootBeanDefinition(OverloadedSubFactory.class));
            final RootBeanDefinition lazyOverload = new RootBeanDefinition();
            lazyOverload.setFactoryBeanName("overloadedFactory");
            lazyOverload.setFactoryMethodName("create");
            lazyOverload.setInitMethodName("init");
            lazyOverload.setLazyInit(true);
            overloadContext.registerBeanDefinition("lazyOverload", lazyOverload);
            overloadContext.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, original);
            final EnhancedRedefinitionRequest request = enhancedRequest(source, PlainService.class, original, List.of());
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(overloadContext.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class)).contextRebuildRequired());
        }
    }

    @Test
    void rejectsGroovyObjectGrailsControllerMetadataOrExtraRedefinedClass() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(PlainController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("plainController", controllerDef);
            context.registerBeanDefinition("groovyService", new RootBeanDefinition(GroovyAnnotatedService.class));
            context.refresh();

            // Plain Java controller registered as a GrailsControllerClass must rebuild.
            final Path controllerPath = controllerSource("PlainController.java");
            final byte[] controllerBytes = ControllerRefreshEvidence.resourceBytes(PlainController.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainController.class, controllerBytes);
            final RecordingRegistryRuntime withMetadata = new RecordingRegistryRuntime(
                context.getDefaultListableBeanFactory(),
                new GrailsRuntime.ControllerMetadata("index", null));
            final GrailsPostRedefinitionHandler metadataHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                withMetadata,
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    controllerPath, GrailsArtefactType.CONTROLLER, PlainController.class, false, false)));
            final EnhancedRedefinitionRequest controllerRequest = enhancedRequest(
                controllerPath, PlainController.class, controllerBytes, List.of());
            assertTrue(metadataHandler.afterRedefinition(
                List.of(controllerPath), Optional.of(controllerRequest), List.of(PlainController.class))
                .contextRebuildRequired());

            // Extra redefined class must rebuild.
            final GrailsPostRedefinitionHandler cleanHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    controllerPath, GrailsArtefactType.CONTROLLER, PlainController.class, false, false)));
            assertTrue(cleanHandler.afterRedefinition(
                List.of(controllerPath), Optional.of(controllerRequest),
                List.of(PlainController.class, OtherCompanion.class)).contextRebuildRequired());

            // GroovyObject class annotated with @Service must be rejected by policy and handler.
            final Path groovyPath = serviceSource("GroovyAnnotatedService.java");
            final byte[] groovyBytes = ControllerRefreshEvidence.resourceBytes(GroovyAnnotatedService.class);
            GrailsRefreshSequencer.rememberPreviousClassBytes(GroovyAnnotatedService.class, groovyBytes);
            final EnhancedRedefinitionRequest groovyRequest = enhancedRequest(
                groovyPath, GroovyAnnotatedService.class, groovyBytes, List.of());
            assertFalse(GrailsPlainJavaServiceEnhancedRedefinitionPolicy.allowsRequest(groovyRequest));
            final GrailsPostRedefinitionHandler groovyHandler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    groovyPath, GrailsArtefactType.SERVICE, GroovyAnnotatedService.class, false, false)));
            assertTrue(groovyHandler.afterRedefinition(
                List.of(groovyPath), Optional.of(groovyRequest), List.of(GroovyAnnotatedService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsConstructorGenericSignatureChangeWithIdenticalInstructions() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            final RootBeanDefinition def = new RootBeanDefinition(GenericInjectedService.class);
            def.getConstructorArgumentValues().addGenericArgumentValue(List.of());
            context.registerBeanDefinition("genericInjectedService", def);
            context.refresh();

            final Path source = serviceSource("GenericInjectedService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(GenericInjectedService.class);
            final byte[] previous = withConstructorGenericSignature(current,
                "(Ljava/util/List<Ljava/lang/Integer;>;)V");
            GrailsRefreshSequencer.rememberPreviousClassBytes(GenericInjectedService.class, previous);

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, GenericInjectedService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, GenericInjectedService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(GenericInjectedService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsChangedInstanceSetterEvenWhenConstructorIsNonEscaping() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(SetterController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            controllerDef.getPropertyValues().add("prefix", "v1");
            context.registerBeanDefinition("setterController", controllerDef);
            context.refresh();

            final Path source = controllerSource("SetterController.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(SetterController.class);
            final byte[] previous = withNopInMethod(current, "setPrefix");
            GrailsRefreshSequencer.rememberPreviousClassBytes(SetterController.class, previous);

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.CONTROLLER, SetterController.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, SetterController.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(SetterController.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsWhenBeanPostProcessorOrApplicationFactoryCapturesChangedMethod() {
        // BeanPostProcessor capture case.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("capturingProcessor", new RootBeanDefinition(CapturingControllerProcessor.class));
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(PlainController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("plainController", controllerDef);
            context.refresh();

            final Path source = controllerSource("PlainController.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainController.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "helper", "old");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainController.class, previous);

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.CONTROLLER, PlainController.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainController.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainController.class))
                .contextRebuildRequired());
        }

        // Application @Bean factory-method capture case.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("capturingFactory", new RootBeanDefinition(CapturingServiceFactory.class));
            final RootBeanDefinition derived = new RootBeanDefinition();
            derived.setFactoryBeanName("capturingFactory");
            derived.setFactoryMethodName("captureMessage");
            derived.getConstructorArgumentValues().addGenericArgumentValue(
                new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("derivedMessage", derived);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsWhenFactoryBeanProducesOrMayProduceSecondInstanceOfPlainService() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("secondServiceViaFactory", new RootBeanDefinition(PlainServiceFactoryBean.class));
            context.refresh();
            // Force FactoryBean product into factoryBeanObjectCache.
            assertTrue(context.getBean("secondServiceViaFactory") instanceof PlainService);

            final Path source = serviceSource("PlainService.java");
            final byte[] original = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(original, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final EnhancedRedefinitionRequest request = enhancedRequest(source, PlainService.class, previous, List.of());

            // Both the pre-mutation service policy and the post-redefinition handler must reject.
            final GrailsPlainJavaServiceEnhancedRedefinitionPolicy policy =
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context);
            assertFalse(policy.allows(request));

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsConstructorConstantSeparatorCollisionInStructuredFingerprint() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition def = new RootBeanDefinition(SeparatorCollisionController.class);
            def.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("separatorCollisionController", def);
            context.refresh();

            final Path source = controllerSource("SeparatorCollisionController.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(SeparatorCollisionController.class);
            final byte[] previous = swapSeparatorCollisionConstants(current);
            GrailsRefreshSequencer.rememberPreviousClassBytes(SeparatorCollisionController.class, previous);

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.CONTROLLER, SeparatorCollisionController.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, SeparatorCollisionController.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(SeparatorCollisionController.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsConstructorParameterNameRename() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            final RootBeanDefinition def = new RootBeanDefinition(NamedParamService.class);
            def.getConstructorArgumentValues().addGenericArgumentValue("value");
            context.registerBeanDefinition("namedParamService", def);
            context.refresh();

            final Path source = serviceSource("NamedParamService.java");
            final byte[] current = withConstructorParameterName(
                ControllerRefreshEvidence.resourceBytes(NamedParamService.class), "red");
            final byte[] previous = withConstructorParameterName(current, "blue");
            assertTrue(ControllerRefreshEvidence.plainJavaInitializerChanged(
                NamedParamService.class, previous, java.util.Set.of()));
            assertFalse(ControllerRefreshEvidence.plainJavaInitializerChanged(
                NamedParamService.class, ControllerRefreshEvidence.resourceBytes(NamedParamService.class),
                java.util.Set.of()));
        }
    }

    @Test
    void rejectsLowercaseFourthCharSetterAndSpelValueAndSimpleEntrySpel() {
        // Lowercase 4th char setter (setxAxis) must be rejected by the non-escaping constructor fallback.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("messageSource", new RootBeanDefinition(StaticMessageSource.class));
            final RootBeanDefinition controllerDef = new RootBeanDefinition(XAxisController.class);
            controllerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            controllerDef.getPropertyValues().add("xAxis", "v1");
            context.registerBeanDefinition("xAxisController", controllerDef);
            context.refresh();

            final Path source = controllerSource("XAxisController.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(XAxisController.class);
            final byte[] previous = withNopInMethod(current, "setxAxis");
            GrailsRefreshSequencer.rememberPreviousClassBytes(XAxisController.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.CONTROLLER, XAxisController.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, XAxisController.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(XAxisController.class))
                .contextRebuildRequired());
        }

        // @Value("#{plainService.message()}") on another bean must rebuild.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("spelConsumer", new RootBeanDefinition(SpelValueConsumer.class));
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // SimpleEntry wrapper with #{wrapper.value.message} must rebuild.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition wrapperDef = new RootBeanDefinition(java.util.AbstractMap.SimpleEntry.class);
            wrapperDef.getConstructorArgumentValues().addGenericArgumentValue("k");
            wrapperDef.getConstructorArgumentValues().addGenericArgumentValue(
                new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("wrapper", wrapperDef);
            final RootBeanDefinition holderDef = new RootBeanDefinition(java.lang.String.class);
            holderDef.getConstructorArgumentValues().addGenericArgumentValue("#{wrapper.value.message}");
            context.registerBeanDefinition("captured", holderDef);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsInheritedFactoryInstanceSupplierSupplierFieldFactoryCapturingFactoryBeanAndPrototypeFactoryBean() {
        // Inherited capturing factory method on child BeanDefinition.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("capturingFactory", new RootBeanDefinition(CapturingServiceFactory.class));
            final RootBeanDefinition parent = new RootBeanDefinition();
            parent.setAbstract(true);
            parent.setFactoryBeanName("capturingFactory");
            parent.setFactoryMethodName("captureMessage");
            context.registerBeanDefinition("parentFactoryDef", parent);
            final org.springframework.beans.factory.support.ChildBeanDefinition child =
                new org.springframework.beans.factory.support.ChildBeanDefinition("parentFactoryDef");
            child.getConstructorArgumentValues().addGenericArgumentValue(
                new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("derivedChild", child);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Application instanceSupplier capturing service.message().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition supplied = new RootBeanDefinition(String.class);
            supplied.setInstanceSupplier(() -> context.getBean(PlainService.class).message());
            context.registerBeanDefinition("suppliedMessage", supplied);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Zero-arg factory returning supplier.get() where supplier captures service::message.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition supplierConfigDef = new RootBeanDefinition(SupplierCapturingConfig.class);
            supplierConfigDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("supplierConfig", supplierConfigDef);
            final RootBeanDefinition product = new RootBeanDefinition();
            product.setFactoryBeanName("supplierConfig");
            product.setFactoryMethodName("produce");
            context.registerBeanDefinition("supplierProduct", product);
            context.refresh();

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // FactoryBean<String> capturing service.message().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition capturingFb = new RootBeanDefinition(CapturingStringFactoryBean.class);
            capturingFb.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("capturingStringFb", capturingFb);
            context.refresh();
            assertEquals("v1", context.getBean("capturingStringFb"));

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Prototype-scoped FactoryBean<PlainService> must be rejected by both policy and handler.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition protoFb = new RootBeanDefinition(PlainServiceFactoryBean.class);
            protoFb.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            context.registerBeanDefinition("prototypeServiceFactory", protoFb);
            context.refresh();
            assertTrue(context.getBean("prototypeServiceFactory") instanceof PlainService);

            final Path source = serviceSource("PlainService.java");
            final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            final GrailsPlainJavaServiceEnhancedRedefinitionPolicy policy =
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context);
            assertFalse(policy.allows(request));

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void rejectsMethodInvokingFactoryBeanIndirectPlaceholderSpelAndSingletonConsumers() {
        final Path source = serviceSource("PlainService.java");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
        final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");

        // Spring MethodInvokingFactoryBean caching plainService.message() must be rejected by both policy and handler.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition invokingDef = new RootBeanDefinition(
                org.springframework.beans.factory.config.MethodInvokingFactoryBean.class);
            invokingDef.getPropertyValues().add(
                "targetObject", new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            invokingDef.getPropertyValues().add("targetMethod", "message");
            context.registerBeanDefinition("invokedMessage", invokingDef);
            context.refresh();
            assertEquals("v1", context.getBean("invokedMessage"));

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            final GrailsPlainJavaServiceEnhancedRedefinitionPolicy policy =
                new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context);
            assertFalse(policy.allows(request));

            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Indirect ${...} placeholder resolving to #{plainService.message()} via @Value.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.MapPropertySource(
                    "indirectSpel", java.util.Map.of("indirect.expr", "#{plainService.message()}")));
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("indirectValueBean", new RootBeanDefinition(IndirectPlaceholderValueBean.class));
            context.refresh();

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Indirect ${...} placeholder resolving to #{plainService.message()} via BeanDefinition property value.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.MapPropertySource(
                    "indirectPropSpel", java.util.Map.of("indirect.prop", "#{plainService.message()}")));
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition holderDef = new RootBeanDefinition(PlainPropertyHolder.class);
            holderDef.getPropertyValues().add("text", "${indirect.prop}");
            context.registerBeanDefinition("holder", holderDef);
            context.refresh();

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Ordinary singleton consumer capturing plainService.message() in its constructor.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition consumerDef = new RootBeanDefinition(ConstructorCachingConsumer.class);
            consumerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("consumer", consumerDef);
            context.refresh();
            assertEquals("v1", context.getBean(ConstructorCachingConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // Ordinary singleton consumer capturing plainService.message() in afterPropertiesSet().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition consumerDef = new RootBeanDefinition(InitializingCachingConsumer.class);
            consumerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("initConsumer", consumerDef);
            context.refresh();
            assertEquals("v1", context.getBean(InitializingCachingConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    static class IndirectPlaceholderValueBean {
        @org.springframework.beans.factory.annotation.Value("${indirect.expr}")
        private String value;
    }

    static class PlainPropertyHolder {
        private String text;

        public void setText(final String text) {
            this.text = text;
        }
    }

    static class ConstructorCachingConsumer {
        final String cached;

        ConstructorCachingConsumer(final PlainService service) {
            this.cached = service.message();
        }
    }

    static class InitializingCachingConsumer implements org.springframework.beans.factory.InitializingBean {
        private final PlainService service;
        String cached;

        InitializingCachingConsumer(final PlainService service) {
            this.service = service;
        }

        @Override
        public void afterPropertiesSet() {
            this.cached = service.message();
        }
    }

    @Test
    void rejectsSpelBeanReferenceFactoryInitMethodFactoryBeanInitInterfaceDefaultCallbackAndStaticMethodEdit() {
        final Path source = serviceSource("PlainService.java");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
        final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");

        // 1. RuntimeBeanReference with SpEL name #{plainService.message()}.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition consumerDef = new RootBeanDefinition(PlainPropertyHolder.class);
            consumerDef.getPropertyValues().add(
                "text", new org.springframework.beans.factory.config.RuntimeBeanReference("#{plainService.message()}"));
            final RootBeanDefinition targetDef = new RootBeanDefinition(String.class);
            targetDef.getConstructorArgumentValues().addIndexedArgumentValue(0, "resolved");
            context.registerBeanDefinition("v1", targetDef);
            context.registerBeanDefinition("spelRefHolder", consumerDef);
            context.refresh();

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 2. Factory-created singleton with configured initMethod="warm" caching plainService.message().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            context.registerBeanDefinition("warmConfig", new RootBeanDefinition(TrivialWarmConsumerConfig.class));
            final RootBeanDefinition warmDef = new RootBeanDefinition();
            warmDef.setFactoryBeanName("warmConfig");
            warmDef.setFactoryMethodName("createConsumer");
            warmDef.setInitMethodName("warm");
            warmDef.getPropertyValues().add(
                "service", new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("warmConsumer", warmDef);
            context.refresh();
            assertEquals("v1", context.getBean(WarmInitConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 3. FactoryBean<String> returning a constant from getObject() while caching plainService.message() in <init>.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition fbDef = new RootBeanDefinition(ConstantGetObjectCapturingInitFactoryBean.class);
            fbDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("constFb", fbDef);
            context.refresh();
            assertEquals("constant", context.getBean("constFb"));
            assertEquals("v1", context.getBean(ConstantGetObjectCapturingInitFactoryBean.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 4. Interface default afterPropertiesSet() caching plainService.message().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition consumerDef = new RootBeanDefinition(DefaultInterfaceInitConsumer.class);
            consumerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            context.registerBeanDefinition("defaultIfaceConsumer", consumerDef);
            context.refresh();
            assertEquals("v1", context.getBean(DefaultInterfaceInitConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 5. Static method edit on a plain service whose trivial constructor passes initializerChanged().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("staticService", new RootBeanDefinition(PlainServiceWithStaticHelper.class));
            context.refresh();

            final Path staticSource = serviceSource("PlainServiceWithStaticHelper.java");
            final byte[] staticCurrent = ControllerRefreshEvidence.resourceBytes(PlainServiceWithStaticHelper.class);
            final byte[] staticPrevious = ControllerRefreshEvidence.returningConstant(
                staticCurrent, "staticLabel", "old-label");
            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainServiceWithStaticHelper.class, staticPrevious);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    staticSource, GrailsArtefactType.SERVICE, PlainServiceWithStaticHelper.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                staticSource, PlainServiceWithStaticHelper.class, staticPrevious, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(staticSource), Optional.of(request), List.of(PlainServiceWithStaticHelper.class))
                .contextRebuildRequired());
        }
    }

    static class TrivialWarmConsumerConfig {
        public WarmInitConsumer createConsumer() {
            return new WarmInitConsumer();
        }
    }

    static class WarmInitConsumer {
        private PlainService service;
        String cached;

        public void setService(final PlainService service) {
            this.service = service;
        }

        public void warm() {
            this.cached = service.message();
        }
    }

    static class ConstantGetObjectCapturingInitFactoryBean implements FactoryBean<String> {
        final String cached;

        ConstantGetObjectCapturingInitFactoryBean(final PlainService service) {
            this.cached = service.message();
        }

        @Override
        public String getObject() {
            return "constant";
        }

        @Override
        public Class<?> getObjectType() {
            return String.class;
        }
    }

    interface DefaultCapturingInitializingBean extends org.springframework.beans.factory.InitializingBean {
        PlainService targetService();

        void recordCached(String value);

        @Override
        default void afterPropertiesSet() {
            recordCached(targetService().message());
        }
    }

    static class DefaultInterfaceInitConsumer implements DefaultCapturingInitializingBean {
        private final PlainService service;
        String cached;

        DefaultInterfaceInitConsumer(final PlainService service) {
            this.service = service;
        }

        @Override
        public PlainService targetService() {
            return service;
        }

        @Override
        public void recordCached(final String value) {
            this.cached = value;
        }
    }

    @Service
    static class PlainServiceWithStaticHelper {
        public static String staticLabel() {
            return "new-label";
        }

        public String message() {
            return "ok";
        }
    }

    @Test
    void rejectsMultipleInitMethodNamesStaticFactoryInitMethodAndNestedInnerBeanDefinitions() {
        final Path source = serviceSource("PlainService.java");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
        final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");

        // 1. Multiple configured init methods via setInitMethodNames("prepare", "warm").
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition consumerDef = new RootBeanDefinition(MultiInitConsumer.class);
            consumerDef.setInitMethodNames("prepare", "warm");
            consumerDef.getPropertyValues().add(
                "service", new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("multiInitConsumer", consumerDef);
            context.refresh();
            assertEquals("v1", context.getBean(MultiInitConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 2. Prototype static factory definition with initMethod="warm" (beanClassName is factory owner, not product).
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition protoFactoryDef = new RootBeanDefinition(StaticWarmConsumerFactory.class);
            protoFactoryDef.setFactoryMethodName("create");
            protoFactoryDef.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            protoFactoryDef.setInitMethodName("warm");
            protoFactoryDef.getPropertyValues().add(
                "service", new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("protoWarmConsumer", protoFactoryDef);
            context.refresh();
            assertEquals("v1", context.getBean("protoWarmConsumer", WarmInitConsumer.class).cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 3. Nested (inner) BeanDefinition injected into a singleton capturing plainService.message().
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition innerDef = new RootBeanDefinition(ConstructorCachingConsumer.class);
            innerDef.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            final RootBeanDefinition outerDef = new RootBeanDefinition(OuterHolder.class);
            outerDef.getPropertyValues().add("inner", innerDef);
            context.registerBeanDefinition("outerHolder", outerDef);
            context.refresh();
            assertEquals("v1", context.getBean(OuterHolder.class).inner.cached);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    static class MultiInitConsumer {
        private PlainService service;
        String cached;

        public void setService(final PlainService service) {
            this.service = service;
        }

        public void prepare() {
        }

        public void warm() {
            this.cached = service.message();
        }
    }

    static class StaticWarmConsumerFactory {
        public static WarmInitConsumer create() {
            return new WarmInitConsumer();
        }
    }

    static class OuterHolder {
        ConstructorCachingConsumer inner;

        public void setInner(final ConstructorCachingConsumer inner) {
            this.inner = inner;
        }
    }

    @Test
    void rejectsInterfaceReturningNestedFactoryAndFactoryProductSpelValueAnnotation() {
        final Path source = serviceSource("PlainService.java");
        final byte[] current = ControllerRefreshEvidence.resourceBytes(PlainService.class);
        final byte[] previous = ControllerRefreshEvidence.returningConstant(current, "message", "v0");

        // 1. Nested factory returning an interface whose concrete impl caches plainService.message() in setter.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition nestedFactoryDef = new RootBeanDefinition(InterfaceProductFactory.class);
            nestedFactoryDef.setFactoryMethodName("create");
            nestedFactoryDef.getPropertyValues().add(
                "service", new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            final RootBeanDefinition outerDef = new RootBeanDefinition(InterfaceOuterHolder.class);
            outerDef.getPropertyValues().add("product", nestedFactoryDef);
            context.registerBeanDefinition("interfaceOuter", outerDef);
            context.refresh();
            assertEquals("v1", context.getBean(InterfaceOuterHolder.class).product.cachedValue());

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }

        // 2. Prototype static factory product carrying @Value("#{plainService.message()}") with annotation processing.
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
            context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
            final RootBeanDefinition protoDef = new RootBeanDefinition(SpelProductFactory.class);
            protoDef.setFactoryMethodName("create");
            protoDef.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            context.registerBeanDefinition("spelProduct", protoDef);
            context.refresh();
            assertEquals("v1", context.getBean("spelProduct", SpelAnnotatedFactoryProduct.class).captured);

            GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
            final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
                new GrailsRefreshSequencer(),
                new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
                sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                    source, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
            final EnhancedRedefinitionRequest request = enhancedRequest(
                source, PlainService.class, previous, List.of());
            assertTrue(handler.afterRedefinition(
                List.of(source), Optional.of(request), List.of(PlainService.class))
                .contextRebuildRequired());
        }
    }

    @Test
    void approvesLiteralAliasOnPrototypeWithoutCreatingIt() {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition product = new RootBeanDefinition(LiteralProduct.class);
            product.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            context.registerBeanDefinition("literal", product);
            context.refresh();
            final PostRedefinitionOutcome outcome = serviceOutcome(context);
            assertTrue(outcome.success(), outcome::detail);
            assertFalse(outcome.contextRebuildRequired(), outcome::detail);
            assertFalse(context.getBeanFactory().containsSingleton("literal"));
        }
    }

    @Test
    void rejectsPrototypeWhoseBeanClassDiffersFromTheClassVisibleToTheService() throws Exception {
        final String name = LiteralProduct.class.getName();
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        final MethodVisitor ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();
        final var field = writer.visitField(Opcodes.ACC_PUBLIC, "text", "Ljava/lang/String;", null, null);
        final var value = field.visitAnnotation("Lorg/springframework/beans/factory/annotation/Value;", true);
        value.visit("value", "#{plainService.message()}");
        value.visitEnd();
        field.visitEnd();
        writer.visitEnd();
        final byte[] bytes = writer.toByteArray();
        final Class<?> shadow = new ClassLoader(PlainService.class.getClassLoader()) {
            Class<?> defineProduct() {
                return defineClass(name, bytes, 0, bytes.length);
            }
        }.defineProduct();
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition definition = new RootBeanDefinition(shadow);
            definition.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            context.registerBeanDefinition("shadow", definition);
            context.refresh();
            assertEquals("v1", shadow.getField("text").get(context.getBean("shadow")));
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsAliasedSpelOnPrototypeFactoryProduct() {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition product = new RootBeanDefinition(AliasedProductFactory.class);
            product.setFactoryMethodName("create");
            product.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            context.registerBeanDefinition("product", product);
            context.refresh();
            final AliasedProduct captured = context.getBean("product", AliasedProduct.class);
            assertEquals("v1", captured.cached);
            assertFalse(context.getBeanFactory().containsSingleton("product"));
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsValueInjectionMethodOnLiveBean() {
        assertValueInjectionRequiresRebuild(BeanDefinition.SCOPE_SINGLETON);
    }

    @Test
    void rejectsValueInjectionMethodOnPrototype() {
        assertValueInjectionRequiresRebuild(BeanDefinition.SCOPE_PROTOTYPE);
    }

    private static void assertValueInjectionRequiresRebuild(final String scope) {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition consumer = new RootBeanDefinition(ValueMethodConsumer.class);
            consumer.setScope(scope);
            context.registerBeanDefinition("consumer", consumer);
            context.refresh();
            assertEquals("enabled:v1", context.getBean(ValueMethodConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsSpelIntroducedByEmbeddedValueResolverWithoutPlaceholder() {
        try (GenericApplicationContext context = annotationContext()) {
            context.getBeanFactory().addEmbeddedValueResolver(
                text -> "service-token".equals(text) ? "#{plainService.message()}" : text);
            context.registerBeanDefinition("consumer", new RootBeanDefinition(TokenConsumer.class));
            context.refresh();
            assertEquals("v1", context.getBean(TokenConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsFullyQualifiedInitMethodOnOtherBean() {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition consumer = new RootBeanDefinition(WarmInitConsumer.class);
            consumer.setInitMethodName(WarmInitConsumer.class.getName() + ".warm");
            consumer.getPropertyValues().add("service",
                new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("consumer", consumer);
            context.refresh();
            assertEquals("v1", context.getBean(WarmInitConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsFluentSetterCapturingServiceDuringPropertyInjection() {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition consumer = new RootBeanDefinition(FluentConsumer.class);
            consumer.getPropertyValues().add("service",
                new org.springframework.beans.factory.config.RuntimeBeanReference("plainService"));
            context.registerBeanDefinition("consumer", consumer);
            context.refresh();
            assertEquals("v1", context.getBean(FluentConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsRefreshListenerDeclaredOnInterface() {
        try (GenericApplicationContext context = annotationContext()) {
            context.registerBeanDefinition("consumer", new RootBeanDefinition(RefreshConsumer.class));
            context.refresh();
            assertEquals("v1", context.getBean(RefreshConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsCaptureWhenSpringQueriesAutoStartup() {
        try (GenericApplicationContext context = annotationContext()) {
            context.registerBeanDefinition("consumer", new RootBeanDefinition(StartupConsumer.class));
            context.refresh();
            assertEquals("v1", context.getBean(StartupConsumer.class).cached);
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void rejectsSubclassAlongsideExactServiceSingleton() {
        try (GenericApplicationContext context = annotationContext()) {
            context.getBeanFactory().registerSingleton("derived", new DerivedService());
            context.refresh();
            final EnhancedRedefinitionRequest request = enhancedRequest(serviceSource("PlainService.java"),
                PlainService.class, ControllerRefreshEvidence.resourceBytes(PlainService.class), List.of());
            assertFalse(new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context).allows(request));
            assertTrue(serviceOutcome(context).contextRebuildRequired());
        }
    }

    @Test
    void bothPoliciesRejectGeneratedOutputsAndFinderCertificates() {
        for (final Class<?> type : List.of(PlainService.class, PlainController.class)) {
            final boolean service = type == PlainService.class;
            final Path source = service ? serviceSource("PlainService.java") : controllerSource("PlainController.java");
            final EnhancedRedefinitionRequest base = enhancedRequest(
                source, type, ControllerRefreshEvidence.resourceBytes(type), List.of());
            final EnhancedRedefinitionRequest.GeneratedOutputChange output =
                new EnhancedRedefinitionRequest.GeneratedOutputChange(OtherCompanion.class.getName(), source,
                    Optional.empty(), Optional.of(ClassShapeReader.read(
                        ControllerRefreshEvidence.resourceBytes(OtherCompanion.class))));
            final java.util.function.Predicate<EnhancedRedefinitionRequest> policy = service
                ? GrailsPlainJavaServiceEnhancedRedefinitionPolicy::allowsRequest
                : GrailsPlainJavaRestControllerEnhancedRedefinitionPolicy::allowsRequest;
            assertTrue(policy.test(base));
            assertFalse(policy.test(new EnhancedRedefinitionRequest(base.classifiedTier(), base.changedSourcePaths(),
                base.classChanges(), List.of(output))));
            assertFalse(policy.test(new EnhancedRedefinitionRequest(base.classifiedTier(), base.changedSourcePaths(),
                base.classChanges(), List.of(), true)));
        }
    }

    @Test
    void rejectsMismatchedStructuralClassAndArtefactPath() {
        try (GenericApplicationContext context = annotationContext()) {
            context.refresh();
            final Path source = serviceSource("PlainService.java");
            final Path other = serviceSource("NamedParamService.java");
            assertTrue(serviceOutcome(context, other, other, NamedParamService.class)
                .contextRebuildRequired());
            assertTrue(serviceOutcome(context, source, other, PlainService.class).contextRebuildRequired());
        }
    }

    @Test
    void rejectsSecondServiceDefinitionWithoutInstantiatingIt() {
        try (GenericApplicationContext context = annotationContext()) {
            final RootBeanDefinition extra = new RootBeanDefinition(PlainService.class);
            extra.setLazyInit(true);
            context.registerBeanDefinition("extra", extra);
            context.refresh();
            final byte[] bytes = ControllerRefreshEvidence.resourceBytes(PlainService.class);
            final EnhancedRedefinitionRequest request = enhancedRequest(
                serviceSource("PlainService.java"), PlainService.class, bytes, List.of());
            assertFalse(new GrailsPlainJavaServiceEnhancedRedefinitionPolicy(() -> context).allows(request));
            assertTrue(serviceOutcome(context).contextRebuildRequired());
            assertFalse(context.getBeanFactory().containsSingleton("extra"));
        }
    }

    private static GenericApplicationContext annotationContext() {
        final GenericApplicationContext context = new GenericApplicationContext();
        AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
        context.registerBeanDefinition("plainService", new RootBeanDefinition(PlainService.class));
        return context;
    }

    private static PostRedefinitionOutcome serviceOutcome(final GenericApplicationContext context) {
        final Path source = serviceSource("PlainService.java");
        return serviceOutcome(context, source, source, PlainService.class);
    }

    private static PostRedefinitionOutcome serviceOutcome(
        final GenericApplicationContext context, final Path source, final Path artefactPath, final Class<?> requested
    ) {
        final byte[] previous = ControllerRefreshEvidence.returningConstant(
            ControllerRefreshEvidence.resourceBytes(PlainService.class), "message", "v0");
        GrailsRefreshSequencer.rememberPreviousClassBytes(PlainService.class, previous);
        final GrailsPostRedefinitionHandler handler = new GrailsPostRedefinitionHandler(
            new GrailsRefreshSequencer(),
            new RecordingRegistryRuntime(context.getDefaultListableBeanFactory()),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                artefactPath, GrailsArtefactType.SERVICE, PlainService.class, false, false)));
        final EnhancedRedefinitionRequest request = enhancedRequest(source, requested,
            requested == PlainService.class ? previous : ControllerRefreshEvidence.resourceBytes(requested), List.of());
        return handler.afterRedefinition(List.of(source), Optional.of(request), List.of(PlainService.class));
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Value("default")
    @interface AliasedValue {
        @AliasFor(annotation = Value.class, attribute = "value")
        String expression() default "default";
    }

    static class AliasedProduct {
        @AliasedValue(expression = "#{plainService.message()}")
        String cached;
    }

    static class LiteralProduct {
        @AliasedValue(expression = "literal")
        String text;
    }

    static class DerivedService extends PlainService {
    }

    static class StartupConsumer implements org.springframework.context.SmartLifecycle {
        @Autowired
        PlainService service;
        String cached;

        @Override
        public boolean isAutoStartup() {
            cached = service.message();
            return false;
        }

        @Override
        public boolean isRunning() {
            return false;
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }
    }

    static class AliasedProductFactory {
        public static AliasedProduct create() {
            return new AliasedProduct();
        }
    }

    static class ValueMethodConsumer {
        @Autowired
        PlainService service;
        String cached;

        @Value("enabled")
        void initialize(final String flag) {
            cached = flag + ":" + service.message();
        }
    }

    static class TokenConsumer {
        @Value("service-token")
        String cached;
    }

    static class FluentConsumer {
        String cached;

        public FluentConsumer setService(final PlainService service) {
            cached = service.message();
            return this;
        }
    }

    interface RefreshListener {
        @EventListener
        void ready(ContextRefreshedEvent event);
    }

    static class RefreshConsumer implements RefreshListener {
        @Autowired
        PlainService service;
        String cached;

        @Override
        public void ready(final ContextRefreshedEvent event) {
            cached = service.message();
        }
    }

    interface ProductContract {
        String cachedValue();
    }

    static class SetterCapturingProductImpl implements ProductContract {
        private String cached;

        public void setService(final PlainService service) {
            this.cached = service.message();
        }

        @Override
        public String cachedValue() {
            return cached;
        }
    }

    static class InterfaceProductFactory {
        public static ProductContract create() {
            return new SetterCapturingProductImpl();
        }
    }

    static class InterfaceOuterHolder {
        ProductContract product;

        public void setProduct(final ProductContract product) {
            this.product = product;
        }
    }

    static class SpelAnnotatedFactoryProduct {
        @org.springframework.beans.factory.annotation.Value("#{plainService.message()}")
        String captured;
    }

    static class SpelProductFactory {
        public static SpelAnnotatedFactoryProduct create() {
            return new SpelAnnotatedFactoryProduct();
        }
    }

    private static EnhancedRedefinitionRequest enhancedRequest(
        final Path source,
        final Class<?> type,
        final byte[] originalBytes,
        final List<EnhancedRedefinitionRequest.ClassChange> extraChanges
    ) {
        final ClassShape previous = ClassShapeReader.read(originalBytes);
        final List<MemberShape> fields = new ArrayList<>(previous.fields());
        fields.add(ADDED_FIELD);
        final List<MemberShape> methods = new ArrayList<>(previous.methods());
        methods.add(ADDED_METHOD);
        final ClassShape current = new ClassShape(
            previous.internalName(), previous.superName(), previous.interfaces(), previous.accessFlags(),
            fields, methods, previous.classAnnotations(), previous.nestHost(), previous.nestMembers(),
            previous.permittedSubclasses(), previous.recordComponents(), previous.declarationMetadata());
        final EnhancedRedefinitionRequest.ClassChange primary = new EnhancedRedefinitionRequest.ClassChange(
            type.getName(), source, true, Optional.of(type),
            previous, current, ShapeComparator.compare(previous, current));
        final List<EnhancedRedefinitionRequest.ClassChange> allChanges = new ArrayList<>();
        allChanges.add(primary);
        allChanges.addAll(extraChanges);
        final List<Path> allSources = new ArrayList<>();
        allSources.add(source);
        for (final EnhancedRedefinitionRequest.ClassChange extra : extraChanges) {
            if (!allSources.contains(extra.owningSource())) {
                allSources.add(extra.owningSource());
            }
        }
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, allSources, allChanges);
    }

    private static byte[] withNopInMethod(final byte[] original, final String targetName) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!targetName.equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitInsn(Opcodes.NOP);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] withConstructorGenericSignature(final byte[] original, final String replacementSignature) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                return super.visitMethod(access, name, descriptor,
                    "<init>".equals(name) ? replacementSignature : signature, exceptions);
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] withConstructorParameterName(final byte[] original, final String parameterName) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    private boolean emitted;

                    @Override
                    public void visitParameter(final String existingName, final int paramAccess) {
                        emitted = true;
                        super.visitParameter(parameterName, paramAccess);
                    }

                    @Override
                    public void visitCode() {
                        if (!emitted) {
                            super.visitParameter(parameterName, 0);
                            emitted = true;
                        }
                        super.visitCode();
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] swapSeparatorCollisionConstants(final byte[] original) {
        final ClassWriter writer = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                final MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name)) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitLdcInsn(final Object value) {
                        if ("x;C:java.lang.String:y".equals(value)) {
                            super.visitLdcInsn("x");
                        } else if ("z".equals(value)) {
                            super.visitLdcInsn("y;C:java.lang.String:z");
                        } else {
                            super.visitLdcInsn(value);
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static Path serviceSource(final String name) {
        return Path.of("grails-app", "services", "example", name).toAbsolutePath().normalize();
    }

    private static Path controllerSource(final String name) {
        return Path.of("grails-app", "controllers", "example", name).toAbsolutePath().normalize();
    }

    @Service
    static class PlainService {
        public String message() {
            return "v1";
        }
    }

    @RestController
    static class PlainController {
        private final ApplicationContext applicationContext;
        private final MessageSource messageSource;

        PlainController(final ApplicationContext applicationContext) {
            this.applicationContext = Objects.requireNonNull(applicationContext, "applicationContext");
            this.messageSource = this.applicationContext.getBean("messageSource", MessageSource.class);
        }

        @GetMapping("/probe")
        public String probe() {
            return format(messageSource.toString() + helper());
        }

        String helper() {
            return "new";
        }

        static String format(final String value) {
            return value;
        }
    }

    @Service
    static class GenericInjectedService {
        private final List<String> providers;

        GenericInjectedService(final List<String> providers) {
            this.providers = providers;
        }

        public int count() {
            return providers.size();
        }
    }

    @RestController
    static class SetterController {
        private final MessageSource messageSource;
        private String prefix = "";

        SetterController(final ApplicationContext applicationContext) {
            this.messageSource = Objects.requireNonNull(applicationContext, "applicationContext")
                .getBean("messageSource", MessageSource.class);
        }

        public void setPrefix(final String prefix) {
            this.prefix = prefix;
        }

        @GetMapping("/setter")
        public String value() {
            return prefix + messageSource;
        }
    }

    @RestController
    static class SeparatorCollisionController {
        private final String combined;

        SeparatorCollisionController(final ApplicationContext applicationContext) {
            Objects.requireNonNull(applicationContext, "applicationContext")
                .getBean("messageSource", MessageSource.class);
            this.combined = java.util.Map.entry("x;C:java.lang.String:y", "z").toString();
        }

        @GetMapping("/collision")
        public String combined() {
            return combined;
        }
    }

    @Service
    static class NamedParamService {
        private final String color;

        NamedParamService(final String red) {
            this.color = red;
        }

        public String color() {
            return color;
        }
    }

    @RestController
    static class XAxisController {
        private final MessageSource messageSource;
        private String xAxis = "";

        XAxisController(final ApplicationContext applicationContext) {
            this.messageSource = Objects.requireNonNull(applicationContext, "applicationContext")
                .getBean("messageSource", MessageSource.class);
        }

        public void setxAxis(final String xAxis) {
            this.xAxis = xAxis;
        }

        @GetMapping("/xaxis")
        public String value() {
            return xAxis + messageSource;
        }
    }

    static class SpelValueConsumer {
        @org.springframework.beans.factory.annotation.Value("#{plainService.message()}")
        String captured;
    }

    static class SupplierCapturingConfig {
        private final java.util.function.Supplier<String> supplier;

        SupplierCapturingConfig(final PlainService service) {
            this.supplier = service::message;
        }

        public String produce() {
            return supplier.get();
        }
    }

    static class CapturingStringFactoryBean implements FactoryBean<String> {
        private final PlainService service;

        CapturingStringFactoryBean(final PlainService service) {
            this.service = service;
        }

        @Override
        public String getObject() {
            return service.message();
        }

        @Override
        public Class<?> getObjectType() {
            return String.class;
        }
    }

    static class CapturingControllerProcessor implements BeanPostProcessor {
        String captured;

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof PlainController controller) {
                captured = controller.helper();
            }
            return bean;
        }
    }

    static class CapturingServiceFactory {
        public String captureMessage(final PlainService service) {
            return service.message();
        }
    }

    static class PlainServiceFactoryBean implements FactoryBean<PlainService> {
        @Override
        public PlainService getObject() {
            return new PlainService();
        }

        @Override
        public Class<?> getObjectType() {
            return PlainService.class;
        }
    }

    @RestController
    static class EscapingController {
        private final String cached;

        EscapingController(final ApplicationContext applicationContext) {
            Objects.requireNonNull(applicationContext, "applicationContext");
            this.cached = this.helper();
        }

        String helper() {
            return "initial";
        }

        @GetMapping("/escaping")
        public String value() {
            return cached;
        }
    }

    @Service
    static class GroovyAnnotatedService extends GroovyObjectSupport {
        public String message() {
            return "groovy";
        }
    }

    static class OtherCompanion {
        String value() {
            return "other";
        }
    }

    static class UnrelatedFactoryBean implements FactoryBean<String> {
        @Override
        public String getObject() {
            return "product";
        }

        @Override
        public Class<?> getObjectType() {
            return String.class;
        }
    }

    static class UnrelatedConfig {
        public String produceString() {
            return "unrelated";
        }
    }

    static class PlainServiceFactory {
        public PlainService create() {
            return new PlainService();
        }
    }

    static class OverloadedSubFactory extends PlainServiceFactory {
        public String create(final int ignored) {
            return "unrelated";
        }
    }

    private static final class RecordingRegistryRuntime implements GrailsRuntime {
        private final BeanDefinitionRegistry registry;
        private final ControllerMetadata metadata;
        private final List<String> invocations = new ArrayList<>();

        private RecordingRegistryRuntime(final BeanDefinitionRegistry registry) {
            this(registry, null);
        }

        private RecordingRegistryRuntime(final BeanDefinitionRegistry registry, final ControllerMetadata metadata) {
            this.registry = registry;
            this.metadata = metadata;
        }

        @Override
        public GrailsOperationResult informOfClassChange(final Class<?> changed) {
            invocations.add("inform:" + changed.getSimpleName());
            return GrailsOperationResult.completed(1);
        }

        @Override
        public GrailsOperationResult refreshApplication() {
            invocations.add("refresh");
            return GrailsOperationResult.completed(1);
        }

        @Override
        public GrailsOperationResult republishUrlMappings() {
            invocations.add("urlMappings");
            return GrailsOperationResult.completed(1);
        }

        @Override
        public GrailsOperationResult evictTemplateCaches() {
            invocations.add("templates");
            return GrailsOperationResult.completed(1);
        }

        @Override
        public GrailsOperationResult evictMessageSourceCache() {
            invocations.add("messages");
            return GrailsOperationResult.completed(1);
        }

        @Override
        public GrailsOperationResult removeMetaClass(final Class<?> type) {
            invocations.add("remove:" + type.getSimpleName());
            return GrailsOperationResult.completed(1);
        }

        @Override
        public Optional<ControllerMetadata> controllerMetadata(final Class<?> controllerClass) {
            return Optional.ofNullable(metadata);
        }

        @Override
        public Optional<BeanDefinitionRegistry> beanDefinitionRegistry() {
            return Optional.ofNullable(registry);
        }
    }
}

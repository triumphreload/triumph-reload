package com.triumphinteractive.reload.spring;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import com.triumphinteractive.reload.spring.scanfixture.ScannedCacheProbe;

class ContextRebuilderTest {
    private static final String SERVICE_DESCRIPTOR = "Lorg/springframework/stereotype/Service;";

    @TempDir
    Path temporaryDirectory;

    @Test
    void legacyConstructorReportsSnapshotMeasurement() {
        final RebuildResult result = new RebuildResult(true, Duration.ZERO, 3, false, "");

        assertTrue(result.success());
        assertTrue(result.cachedDefinitionSnapshotMeasured());
        assertFalse(result.cachedDefinitionSnapshotHit());
        assertEquals(3, result.beanDefinitionCount());
        assertEquals("", result.failureReason());
    }

    @Test
    void rebuildClosesOldContextAndRefreshesNewContext() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<AnnotationConfigApplicationContext> replacement = new AtomicReference<>();
        final ContextRebuilder rebuilder = new ContextRebuilder();

        final RebuildResult result = rebuilder.rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> {
                    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
                    context.register(TestConfiguration.class);
                    replacement.set(context);
                    return context;
                },
                List.<Path>of(),
                false,
                ignored -> { }));

        assertTrue(result.success());
        assertFalse(result.cachedDefinitionSnapshotMeasured());
        assertTrue(result.duration().isPositive(), () -> "duration=" + result.duration());
        assertFalse(oldContext.isActive());
        assertTrue(replacement.get().isActive());
        replacement.get().close();
    }

    @Test
    void fastModeSkipsUnreadableDependencyAndReportsNoMeasurement() throws IOException {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(oldContext);
        final Path dependencyDirectory = Files.createDirectory(temporaryDirectory.resolve("not-a-jar"));
        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
            oldContext, ContextRebuilderTest::unrefreshedContext, null,
            List.of(), List.of(), List.of(dependencyDirectory), false, active::set));

        assertTrue(result.success(), result::failureReason);
        assertFalse(result.cachedDefinitionSnapshotMeasured());
        active.get().close();
    }

    @Test
    void failingContextFactoryDoesNotCloseOrReplaceCurrentContext() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(oldContext);
        final ContextRebuilder rebuilder = new ContextRebuilder();

        final RebuildResult result = rebuilder.rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> {
                    throw new IllegalStateException("factory failed");
                },
                List.<Path>of(),
                false,
                published::set));

        assertFalse(result.success());
        assertTrue(result.failureReason().contains("factory failed"));
        assertTrue(oldContext.isActive());
        assertTrue(published.get() == oldContext);
        oldContext.close();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"factory", "publisher", "wrapped", "close", "recovery"})
    void fatalErrorPropagatesAfterTheFailedContextCloses(final String phase) {
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + phase);
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext() {
            @Override
            public void close() {
                super.close();
                if (phase.equals("close")) {
                    throw fatal;
                }
            }
        };
        final ContextRebuilder.RebuildRequest request = new ContextRebuilder.RebuildRequest(
            oldContext,
            () -> {
                if (phase.equals("factory")) {
                    throw fatal;
                }
                return replacement;
            },
            () -> { throw phase.equals("recovery") ? fatal : new AssertionError("must not recover"); },
            List.of(), List.of(), List.of(), false,
            context -> {
                switch (phase) {
                    case "publisher" -> throw fatal;
                    case "wrapped" -> throw new IllegalStateException(fatal);
                    default -> throw new IllegalStateException("ordinary failure");
                }
            });

        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> new ContextRebuilder().rebuild(request)));
        assertFalse(replacement.isActive());
        if (phase.equals("close")) {
            assertEquals("ordinary failure", fatal.getSuppressed()[0].getMessage());
        }
        oldContext.close();
    }

    @Test
    void endlessRecursionInANewBeanRecoversThePreviousApplication() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(oldContext);
        final AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext();
        final AtomicReference<StackOverflowError> overflow = new AtomicReference<>();
        replacement.registerBean("recursive", Object.class, () -> {
            try {
                return recurse();
            } catch (final StackOverflowError error) {
                overflow.set(error);
                throw error;
            }
        });
        final AnnotationConfigApplicationContext recovery = unrefreshedContext();

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
            oldContext, () -> replacement, () -> recovery, List.of(), false, published::set));

        assertFalse(result.success());
        assertTrue(overflow.get() != null, "the bean must really exhaust the stack");
        assertTrue(result.failureReason().contains("'recursive'"), result::failureReason);
        assertTrue(result.failureReason().contains("rollback context recovered"), result::failureReason);
        assertFalse(replacement.isActive());
        assertSame(recovery, published.get());
        assertTrue(recovery.isActive());
        recovery.close();
    }

    private static Object recurse() {
        return List.of(recurse());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"failure", "overflow", "out of memory", "unavailable"})
    void stackOverflowPropagatesWhenThePreviousApplicationCannotBeRecovered(final String recoveryFailure) {
        final StackOverflowError overflow = new StackOverflowError("simulated in the application");
        final OutOfMemoryError stronger = new OutOfMemoryError("simulated in recovery");
        final AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                throw new IllegalStateException(overflow);
            }
        };
        final AnnotationConfigApplicationContext recovery = new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                switch (recoveryFailure) {
                    case "overflow" -> throw new StackOverflowError("simulated in recovery");
                    case "out of memory" -> throw stronger;
                    default -> throw new IllegalStateException("simulated in recovery");
                }
            }
        };
        final ContextRebuilder.RebuildRequest request = new ContextRebuilder.RebuildRequest(refreshedContext(),
            () -> replacement, recoveryFailure.equals("unavailable") ? null : () -> recovery,
            List.of(), false, ignored -> { });

        final Error primary = assertThrows(Error.class, () -> new ContextRebuilder().rebuild(request));

        if (recoveryFailure.equals("out of memory")) {
            assertSame(stronger, primary);
            assertSame(overflow, stronger.getSuppressed()[0]);
        } else {
            assertSame(overflow, primary);
            assertTrue(overflow.getSuppressed()[0].getMessage().contains(
                recoveryFailure.equals("unavailable") ? "recovery unavailable" : "simulated in recovery"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "factory", "start", "wrapped start", "close previous", "publisher", "recovery",
        "start, failed cleanup", "start, fatal cleanup", "start, out of memory"})
    void stackOverflowIsRecoverableOnlyWhileTheReplacementStarts(final String phase) {
        final StackOverflowError overflow = new StackOverflowError("simulated in " + phase);
        final AnnotationConfigApplicationContext oldContext = new AnnotationConfigApplicationContext() {
            @Override
            public void close() {
                super.close();
                if (phase.equals("close previous")) {
                    throw overflow;
                }
            }
        };
        oldContext.refresh();
        final AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                switch (phase) {
                    case "start", "start, failed cleanup", "start, fatal cleanup" -> throw overflow;
                    case "wrapped start" -> throw new IllegalStateException(overflow);
                    case "start, out of memory" -> {
                        overflow.addSuppressed(new OutOfMemoryError("simulated"));
                        throw overflow;
                    }
                    case "recovery" -> throw new IllegalStateException("ordinary failure");
                    default -> super.refresh();
                }
            }

            @Override
            public void close() {
                super.close();
                if (phase.equals("start, failed cleanup")) {
                    throw new IllegalStateException("cleanup failed");
                }
                if (phase.equals("start, fatal cleanup")) {
                    throw new StackOverflowError("cleanup");
                }
            }
        };
        final AnnotationConfigApplicationContext recovery = new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                if (phase.equals("recovery")) {
                    throw overflow;
                }
                super.refresh();
            }
        };
        final ContextRebuilder.RebuildRequest request = new ContextRebuilder.RebuildRequest(
            oldContext,
            () -> {
                if (phase.equals("factory")) {
                    throw overflow;
                }
                return replacement;
            },
            () -> recovery, List.of(), false,
            context -> {
                if (phase.equals("publisher")) {
                    throw overflow;
                }
            });
        if (List.of("factory", "start", "wrapped start").contains(phase)) {
            final RebuildResult result = new ContextRebuilder().rebuild(request);
            assertFalse(result.success());
            assertTrue(result.failureReason().contains("StackOverflowError"), result::failureReason);
            assertTrue(phase.equals("factory") ? oldContext.isActive() : recovery.isActive());
        } else {
            assertSame(overflow, assertThrows(StackOverflowError.class, () -> new ContextRebuilder().rebuild(request)));
            assertFalse(recovery.isActive(), "a failing JVM must not start another context");
        }
        assertFalse(replacement.isActive());
        assertEquals(phase.equals("factory"), oldContext.isActive());
        recovery.close();
        if (oldContext.isActive()) {
            oldContext.close();
        }
    }

    @Test
    void failedReplacementRefreshClosesUnusedReloadClassLoader() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final ReloadClassLoader unusedLoader = new ReloadClassLoader(
            List.of(), getClass().getClassLoader(), Set.of());
        final FailingRefreshContext replacement = new FailingRefreshContext();
        replacement.setClassLoader(unusedLoader);
        final AnnotationConfigApplicationContext recovery = unrefreshedContext();

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> replacement,
                () -> recovery,
                List.of(),
                false,
                ignored -> { }));

        assertFalse(result.success());
        final IllegalStateException closed = assertThrows(IllegalStateException.class,
            () -> unusedLoader.loadClass("java.lang.String"));
        assertTrue(closed.getMessage().contains("cannot be used after close"), closed.getMessage());
        recovery.close();
    }

    @Test
    void failedReplacementIsClosedAndRecoveryContextIsPublished() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(oldContext);
        final FailingRefreshContext replacement = new FailingRefreshContext();
        final AnnotationConfigApplicationContext recovery = unrefreshedContext();

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> replacement,
                () -> recovery,
                List.of(),
                false,
                published::set));

        assertFalse(result.success());
        assertFalse(oldContext.isActive());
        assertTrue(replacement.closed);
        assertTrue(recovery.isActive());
        assertTrue(published.get() == recovery);
        assertTrue(result.failureReason().contains("rollback context recovered"));
        recovery.close();
    }

    @Test
    void replacementRefreshUsesItsClassLoaderForBeanInitializationAndChildThreads() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final ClassLoader previousClassLoader = Thread.currentThread().getContextClassLoader();
        final ClassLoader reloadClassLoader = new ClassLoader(previousClassLoader) { };
        final AtomicReference<AnnotationConfigApplicationContext> replacement = new AtomicReference<>();

        TccLObservation.reset();
        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> {
                    final AnnotationConfigApplicationContext context = unrefreshedContext();
                    context.setClassLoader(reloadClassLoader);
                    replacement.set(context);
                    return context;
                },
                List.of(),
                false));

        assertTrue(result.success());
        assertSame(reloadClassLoader, TccLObservation.beanInitializationClassLoader.get());
        assertSame(reloadClassLoader, TccLObservation.childThreadClassLoader.get());
        assertSame(previousClassLoader, Thread.currentThread().getContextClassLoader());
        replacement.get().close();
    }

    @Test
    void recoveryRefreshUsesItsClassLoaderAndRestoresCallerClassLoaderAfterFailure() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final ClassLoader previousClassLoader = Thread.currentThread().getContextClassLoader();
        final ClassLoader replacementClassLoader = new ClassLoader(previousClassLoader) { };
        final ClassLoader recoveryClassLoader = new ClassLoader(previousClassLoader) { };
        final FailingRefreshContext replacement = new FailingRefreshContext();
        replacement.setClassLoader(replacementClassLoader);
        final AnnotationConfigApplicationContext recovery = unrefreshedContext();
        recovery.setClassLoader(recoveryClassLoader);

        TccLObservation.reset();
        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                oldContext, () -> replacement, () -> recovery, List.of(), false, ignored -> { }));

        assertFalse(result.success());
        assertSame(recoveryClassLoader, TccLObservation.beanInitializationClassLoader.get());
        assertSame(recoveryClassLoader, TccLObservation.childThreadClassLoader.get());
        assertSame(previousClassLoader, Thread.currentThread().getContextClassLoader());
        recovery.close();
    }

    @Test
    void failedRecoveryIsClosedAndRequiresJvmRestart() {
        final AnnotationConfigApplicationContext oldContext = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(oldContext);
        final FailingRefreshContext replacement = new FailingRefreshContext();
        final FailingRefreshContext recovery = new FailingRefreshContext();

        final RebuildResult result = new ContextRebuilder().rebuild(new ContextRebuilder.RebuildRequest(
                oldContext,
                () -> replacement,
                () -> recovery,
                List.of(),
                false,
                published::set));

        assertFalse(result.success());
        assertTrue(replacement.closed);
        assertTrue(recovery.closed);
        assertTrue(published.get() == oldContext);
        assertTrue(result.failureReason().contains("JVM restart required"));
    }

    @Test
    void twoSuccessfulRebuildsPublishOnlyActiveContextAndClosePredecessors() {
        final AnnotationConfigApplicationContext initial = refreshedContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(initial);
        final AnnotationConfigApplicationContext first = unrefreshedContext();
        final AnnotationConfigApplicationContext second = unrefreshedContext();
        final ContextRebuilder rebuilder = new ContextRebuilder();

        final RebuildResult firstResult = rebuilder.rebuild(new ContextRebuilder.RebuildRequest(
                published.get(), () -> first, List.of(), false, published::set));
        final RebuildResult secondResult = rebuilder.rebuild(new ContextRebuilder.RebuildRequest(
                published.get(), () -> second, List.of(), false, published::set));

        assertTrue(firstResult.success());
        assertTrue(secondResult.success());
        assertFalse(initial.isActive());
        assertFalse(first.isActive());
        assertTrue(second.isActive());
        assertTrue(published.get() == second);
        second.close();
    }

    @Test
    void reportsCacheHitForMethodBodyEditAndMissForAddedComponent() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("classes"));
        writeServiceClass(outputDirectory, "example/ExistingService", "first");
        final ContextRebuilder rebuilder = new ContextRebuilder(new BeanDefinitionCache(), true);
        final AtomicReference<AnnotationConfigApplicationContext> firstReplacement = new AtomicReference<>();
        final AtomicReference<AnnotationConfigApplicationContext> secondReplacement = new AtomicReference<>();
        final AtomicReference<AnnotationConfigApplicationContext> thirdReplacement = new AtomicReference<>();

        final AnnotationConfigApplicationContext firstContext = refreshedContext();
        final RebuildResult first = rebuilder.rebuild(request(firstContext, outputDirectory, firstReplacement));
        writeServiceClass(outputDirectory, "example/ExistingService", "second");
        final RebuildResult bodyOnlyChange = rebuilder.rebuild(
                request(firstReplacement.get(), outputDirectory, secondReplacement));
        writeServiceClass(outputDirectory, "example/NewService", "first");
        final RebuildResult addedComponent = rebuilder.rebuild(
                request(secondReplacement.get(), outputDirectory, thirdReplacement));

        assertTrue(first.success());
        assertFalse(first.cachedDefinitionSnapshotHit());
        assertTrue(bodyOnlyChange.success());
        assertTrue(bodyOnlyChange.cachedDefinitionSnapshotHit());
        assertTrue(addedComponent.success());
        assertFalse(addedComponent.cachedDefinitionSnapshotHit());
        thirdReplacement.get().close();
    }

    @Test
    void cacheHitStillRunsComponentScanConfiguredByContextFactory() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("scan-classes"));
        writeServiceClass(outputDirectory, "example/ExistingService", "first");
        final ContextRebuilder rebuilder = new ContextRebuilder(new BeanDefinitionCache(), true);
        final AtomicInteger componentScans = new AtomicInteger();
        final AtomicReference<AnnotationConfigApplicationContext> firstReplacement = new AtomicReference<>();
        final AtomicReference<AnnotationConfigApplicationContext> secondReplacement = new AtomicReference<>();

        final RebuildResult first = rebuilder.rebuild(scanningRequest(
                refreshedContext(), outputDirectory, firstReplacement, componentScans));
        final RebuildResult second = rebuilder.rebuild(scanningRequest(
                firstReplacement.get(), outputDirectory, secondReplacement, componentScans));

        assertTrue(first.success());
        assertFalse(first.cachedDefinitionSnapshotHit());
        assertTrue(second.success());
        assertTrue(second.cachedDefinitionSnapshotHit());
        assertEquals(2, componentScans.get());
        assertTrue(secondReplacement.get().containsBeanDefinition("scannedCacheProbe"));
        secondReplacement.get().close();
    }

    @Test
    void actualResourceAndDependencyInputsInvalidateTheCallerCacheKey() throws IOException {
        final Path outputDirectory = Files.createDirectory(temporaryDirectory.resolve("input-classes"));
        final Path resourceDirectory = Files.createDirectory(temporaryDirectory.resolve("input-resources"));
        final Path discoveryResource = resourceDirectory.resolve("META-INF/spring/example");
        Files.createDirectories(discoveryResource.getParent());
        Files.writeString(discoveryResource, "resource=first");
        final Path dependency = Files.writeString(temporaryDirectory.resolve("dependency.jar"), "dependency=first");
        final AtomicReference<ConfigurableApplicationContext> active = new AtomicReference<>(refreshedContext());
        final ContextRebuilder rebuilder = new ContextRebuilder(new BeanDefinitionCache(), true);

        final RebuildResult initial = rebuilder.rebuild(inputAwareRequest(
                active, outputDirectory, resourceDirectory, dependency));
        final RebuildResult unchanged = rebuilder.rebuild(inputAwareRequest(
                active, outputDirectory, resourceDirectory, dependency));
        Files.writeString(discoveryResource, "resource=second");
        final RebuildResult resourceChanged = rebuilder.rebuild(inputAwareRequest(
                active, outputDirectory, resourceDirectory, dependency));
        final RebuildResult unchangedAgain = rebuilder.rebuild(inputAwareRequest(
                active, outputDirectory, resourceDirectory, dependency));
        Files.writeString(dependency, "dependency=second");
        final RebuildResult dependencyChanged = rebuilder.rebuild(inputAwareRequest(
                active, outputDirectory, resourceDirectory, dependency));

        assertTrue(initial.success());
        assertFalse(initial.cachedDefinitionSnapshotHit());
        assertTrue(unchanged.cachedDefinitionSnapshotHit());
        assertFalse(resourceChanged.cachedDefinitionSnapshotHit());
        assertTrue(unchangedAgain.cachedDefinitionSnapshotHit());
        assertFalse(dependencyChanged.cachedDefinitionSnapshotHit());
        active.get().close();
    }

    private static ContextRebuilder.RebuildRequest request(
            final AnnotationConfigApplicationContext currentContext,
            final Path outputDirectory,
            final AtomicReference<AnnotationConfigApplicationContext> replacement) {
        return new ContextRebuilder.RebuildRequest(
                currentContext,
                () -> {
                    final AnnotationConfigApplicationContext context = unrefreshedContext();
                    replacement.set(context);
                    return context;
                },
                List.of(outputDirectory),
                false,
                context -> replacement.set((AnnotationConfigApplicationContext) context));
    }

    private static ContextRebuilder.RebuildRequest scanningRequest(
            final AnnotationConfigApplicationContext currentContext,
            final Path outputDirectory,
            final AtomicReference<AnnotationConfigApplicationContext> replacement,
            final AtomicInteger componentScans) {
        return new ContextRebuilder.RebuildRequest(
                currentContext,
                () -> {
                    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
                    componentScans.incrementAndGet();
                    context.scan(ScannedCacheProbe.class.getPackageName());
                    replacement.set(context);
                    return context;
                },
                List.of(outputDirectory),
                false,
                context -> replacement.set((AnnotationConfigApplicationContext) context));
    }

    private static ContextRebuilder.RebuildRequest inputAwareRequest(
            final AtomicReference<ConfigurableApplicationContext> active,
            final Path outputDirectory,
            final Path resourceDirectory,
            final Path dependency) {
        return new ContextRebuilder.RebuildRequest(
                active.get(),
                ContextRebuilderTest::unrefreshedContext,
                null,
                List.of(outputDirectory),
                List.of(resourceDirectory),
                List.of(dependency),
                false,
                active::set);
    }

    private static AnnotationConfigApplicationContext refreshedContext() {
        final AnnotationConfigApplicationContext context = unrefreshedContext();
        context.refresh();
        return context;
    }

    private static AnnotationConfigApplicationContext unrefreshedContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(TestConfiguration.class);
        return context;
    }

    private static void writeServiceClass(final Path outputDirectory, final String internalName, final String body) throws IOException {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        writer.visitAnnotation(SERVICE_DESCRIPTOR, true).visitEnd();
        final MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "message", "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitLdcInsn(body);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();
        final Path classFile = outputDirectory.resolve(internalName + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, writer.toByteArray());
    }

    static class TestConfiguration {
        @Bean
        TccLObservation tccLObservation() throws InterruptedException {
            final ClassLoader beanInitializationClassLoader = Thread.currentThread().getContextClassLoader();
            final AtomicReference<ClassLoader> childThreadClassLoader = new AtomicReference<>();
            final Thread child = new Thread(() -> childThreadClassLoader.set(
                    Thread.currentThread().getContextClassLoader()));
            child.start();
            child.join();
            TccLObservation.beanInitializationClassLoader.set(beanInitializationClassLoader);
            TccLObservation.childThreadClassLoader.set(childThreadClassLoader.get());
            return new TccLObservation();
        }
    }

    static final class TccLObservation {
        private static final AtomicReference<ClassLoader> beanInitializationClassLoader = new AtomicReference<>();
        private static final AtomicReference<ClassLoader> childThreadClassLoader = new AtomicReference<>();

        private static void reset() {
            beanInitializationClassLoader.set(null);
            childThreadClassLoader.set(null);
        }
    }

    private static final class FailingRefreshContext extends AnnotationConfigApplicationContext {
        private boolean closed;

        @Override
        public void refresh() {
            throw new IllegalStateException("refresh failed");
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }
}

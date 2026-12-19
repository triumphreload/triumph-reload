package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

final class IncrementalCompilerGrailsStateTest {
    private static final String CUSTOMER_CLASS = "demo.Customer";
    private static final String ORDER_CLASS = "demo.Order";
    private static final String CONVERTERS_FIELD = "instanceConvertersApi";
    private static final String BINDING_FIELD = "instanceControllersDomainBindingApi";

    @TempDir
    Path temporaryDirectory;

    @Test
    void repeatedDomainCompilesPreserveInjectedFieldsAndConversionAcrossIndependentCompilers() throws Exception {
        final Path customerV1 = writeDomainSource("v1", "Customer.groovy", customerSource(false));
        final Path customerV2 = writeDomainSource("v2", "Customer.groovy", customerSource(true));
        final Path order = writeDomainSource("v1", "Order.groovy", orderSource());

        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-global"), true)) {
            // Control: raw Groovy compilation without state reset loses both injected fields on run 2.
            final byte[] rawFirst = rawGroovyCompile(customerV1, temporaryDirectory.resolve("raw-1"), fixture.loader);
            final byte[] rawSecond = rawGroovyCompile(customerV1, temporaryDirectory.resolve("raw-2"), fixture.loader);
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(rawFirst));
            assertEquals(Set.of(), injectedFields(rawSecond));
            assertFalse(fixture.cachedTransformerEntries().isEmpty(),
                "Raw compilation must leave cached transformer entries behind");

            // Even after that external compile dirtied the cache, IncrementalCompiler starts clean.
            final byte[] cleanV1;
            try (IncrementalCompiler firstCompiler = new IncrementalCompiler()) {
                final CompilationResult first = firstCompiler.compile(
                    List.of(customerV1), temporaryDirectory.resolve("run-1"), fixture.loader);
                assertTrue(first.success(), () -> first.diagnostics().toString());
                cleanV1 = first.classBytes().get(CUSTOMER_CLASS);
                assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(cleanV1));
                assertEquals("converted:Customer->String", invokeAsType(cleanV1, CUSTOMER_CLASS, fixture.loader));
                assertTrue(fixture.cachedTransformerEntries().isEmpty());
                assertEquals(0, fixture.defaultDomainToStringCacheSize());
                assertNull(fixture.controllerActionCompilationUnit());
                assertTrue(fixture.globalOnlyClearCount() >= 2);
                assertTrue(fixture.runtimeKnownTransformedClasses().contains(CUSTOMER_CLASS),
                    "Serving-application runtime registry must not be cleared");

                final CompilationResult second = firstCompiler.compile(
                    List.of(customerV1), temporaryDirectory.resolve("run-2"), fixture.loader);
                assertTrue(second.success(), () -> second.diagnostics().toString());
                assertArrayEquals(cleanV1, second.classBytes().get(CUSTOMER_CLASS));
                assertEquals("converted:Customer->String",
                    invokeAsType(second.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));
            }

            // Independent compiler instances, scalar addition, unrelated domain, revert, and re-add.
            final byte[] cleanV2;
            try (IncrementalCompiler secondCompiler = new IncrementalCompiler()) {
                final CompilationResult v2First = secondCompiler.compile(
                    List.of(customerV2), temporaryDirectory.resolve("run-3"), fixture.loader);
                assertTrue(v2First.success(), () -> v2First.diagnostics().toString());
                cleanV2 = v2First.classBytes().get(CUSTOMER_CLASS);
                assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD, "reloadMarker"), injectedFields(cleanV2));
                assertEquals("converted:Customer->String", invokeAsType(cleanV2, CUSTOMER_CLASS, fixture.loader));

                final CompilationResult orderResult = secondCompiler.compile(
                    List.of(order), temporaryDirectory.resolve("run-4"), fixture.loader);
                assertTrue(orderResult.success(), () -> orderResult.diagnostics().toString());
                final byte[] orderBytes = orderResult.classBytes().get(ORDER_CLASS);
                assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(orderBytes));
                assertEquals("converted:Order->String", invokeAsType(orderBytes, ORDER_CLASS, fixture.loader));
            }

            try (IncrementalCompiler thirdCompiler = new IncrementalCompiler()) {
                final CompilationResult reverted = thirdCompiler.compile(
                    List.of(customerV1), temporaryDirectory.resolve("run-5"), fixture.loader);
                assertTrue(reverted.success(), () -> reverted.diagnostics().toString());
                assertArrayEquals(cleanV1, reverted.classBytes().get(CUSTOMER_CLASS));

                final CompilationResult reAdded = thirdCompiler.compile(
                    List.of(customerV2), temporaryDirectory.resolve("run-6"), fixture.loader);
                assertTrue(reAdded.success(), () -> reAdded.diagnostics().toString());
                assertArrayEquals(cleanV2, reAdded.classBytes().get(CUSTOMER_CLASS));
                assertTrue(fixture.runtimeKnownTransformedClasses().containsAll(Set.of(CUSTOMER_CLASS, ORDER_CLASS)));
            }
        }
    }

    @Test
    void priorFailedCompilesAfterCanonicalizationDoNotPoisonNextDomainCompile() throws Exception {
        final Path validCustomer = writeDomainSource("valid", "Customer.groovy", customerSource(false));
        final Path failingGroovyCustomer = writeDomainSource("broken-groovy", "Customer.groovy", """
            package demo
            import groovy.transform.CompileStatic
            class Customer {
                String name
                @CompileStatic
                String broken() {
                    return missingMethodCall()
                }
            }
            """);
        final Path brokenJavaPeer = temporaryDirectory.resolve("broken-java/demo/BrokenPeer.java");
        Files.createDirectories(brokenJavaPeer.getParent());
        Files.writeString(brokenJavaPeer, """
            package demo;
            public class BrokenPeer {
                public String fail() { return doesNotExist; }
            }
            """, StandardCharsets.UTF_8);

        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-failed"), true);
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(
                List.of(validCustomer), temporaryDirectory.resolve("baseline"), fixture.loader);
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final byte[] expected = baseline.classBytes().get(CUSTOMER_CLASS);
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(expected));

            // Fails in static type checking AFTER Grails canonicalization injected and recorded demo.Customer.
            final CompilationResult failedGroovy = compiler.compile(
                List.of(failingGroovyCustomer), temporaryDirectory.resolve("failed-groovy"), fixture.loader);
            assertFalse(failedGroovy.success());
            assertTrue(fixture.cachedTransformerEntries().isEmpty(),
                "Failed Groovy compile must clear cached injector state in finally");
            assertEquals(0, fixture.defaultDomainToStringCacheSize());
            assertNull(fixture.controllerActionCompilationUnit());

            final CompilationResult recoveredAfterGroovy = compiler.compile(
                List.of(validCustomer), temporaryDirectory.resolve("recovered-groovy"), fixture.loader);
            assertTrue(recoveredAfterGroovy.success(), () -> recoveredAfterGroovy.diagnostics().toString());
            assertArrayEquals(expected, recoveredAfterGroovy.classBytes().get(CUSTOMER_CLASS));
            assertEquals("converted:Customer->String",
                invokeAsType(recoveredAfterGroovy.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));

            // Mixed compilation where Groovy domain succeeds in canonicalization and Java peer fails.
            final CompilationResult failedMixed = compiler.compile(
                List.of(validCustomer, brokenJavaPeer), temporaryDirectory.resolve("failed-mixed"), fixture.loader);
            assertFalse(failedMixed.success());
            assertTrue(fixture.cachedTransformerEntries().isEmpty(),
                "Failed mixed compile must leave cached injector state clean");

            final CompilationResult recoveredAfterMixed = compiler.compile(
                List.of(validCustomer), temporaryDirectory.resolve("recovered-mixed"), fixture.loader);
            assertTrue(recoveredAfterMixed.success(), () -> recoveredAfterMixed.diagnostics().toString());
            assertArrayEquals(expected, recoveredAfterMixed.classBytes().get(CUSTOMER_CLASS));
            assertEquals("converted:Customer->String",
                invokeAsType(recoveredAfterMixed.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));
        }
    }

    @Test
    void repeatedJointMixedCompilesPreserveInjectedFieldsAndConversion() throws Exception {
        final Path customer = writeDomainSource("mixed", "Customer.groovy", customerSource(false));
        final Path peer = temporaryDirectory.resolve("mixed/demo/CustomerPeer.java");
        Files.createDirectories(peer.getParent());
        Files.writeString(peer, """
            package demo;
            public class CustomerPeer {
                public String label() { return "peer"; }
            }
            """, StandardCharsets.UTF_8);

        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-mixed"), true);
             IncrementalCompiler first = new IncrementalCompiler();
             IncrementalCompiler second = new IncrementalCompiler()) {
            final CompilationResult run1 = first.compile(
                List.of(customer, peer), temporaryDirectory.resolve("mixed-out-1"), fixture.loader);
            assertTrue(run1.success(), () -> run1.diagnostics().toString());
            final byte[] bytes1 = run1.classBytes().get(CUSTOMER_CLASS);
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(bytes1));
            assertEquals("converted:Customer->String", invokeAsType(bytes1, CUSTOMER_CLASS, fixture.loader));

            final CompilationResult run2 = second.compile(
                List.of(customer, peer), temporaryDirectory.resolve("mixed-out-2"), fixture.loader);
            assertTrue(run2.success(), () -> run2.diagnostics().toString());
            assertArrayEquals(bytes1, run2.classBytes().get(CUSTOMER_CLASS));
            assertEquals("converted:Customer->String",
                invokeAsType(run2.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));
        }
    }

    @Test
    void independentCompilersSerializeOnSameLoaderAndSharedParentDefiningLoader() throws Exception {
        final Path customer = writeDomainSource("concurrent", "Customer.groovy", customerSource(false));
        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-concurrent"), true);
             URLClassLoader childA = new URLClassLoader(new URL[0], fixture.loader);
             URLClassLoader childB = new URLClassLoader(new URL[0], fixture.loader);
             IncrementalCompiler compilerA = new IncrementalCompiler();
             IncrementalCompiler compilerB = new IncrementalCompiler()) {
            // 1. Same targetClassLoader across two independent IncrementalCompiler instances.
            assertSerializedConcurrentCompile(fixture, compilerA, fixture.loader, compilerB, fixture.loader, customer,
                "same-loader");

            // 2. Two distinct child loaders sharing the same defining loader for GrailsAwareInjectionOperation.
            assertSerializedConcurrentCompile(fixture, compilerA, childA, compilerB, childB, customer,
                "shared-parent");
        }
    }

    @Test
    void concurrentIndependentCompilesWithInterleavedFailuresNeverDropInjectedFields() throws Exception {
        final Path validCustomer = writeDomainSource("stress-ok", "Customer.groovy", customerSource(false));
        final Path failingCustomer = writeDomainSource("stress-fail", "Customer.groovy", """
            package demo
            import groovy.transform.CompileStatic
            class Customer {
                String name
                @CompileStatic
                String broken() { return missingCall() }
            }
            """);

        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-stress"), true)) {
            final byte[] baseline;
            try (IncrementalCompiler warmup = new IncrementalCompiler()) {
                final CompilationResult initial = warmup.compile(
                    List.of(validCustomer), temporaryDirectory.resolve("stress-baseline"), fixture.loader);
                assertTrue(initial.success(), () -> initial.diagnostics().toString());
                baseline = initial.classBytes().get(CUSTOMER_CLASS);
            }

            final int workers = 8;
            final CountDownLatch ready = new CountDownLatch(workers);
            final CountDownLatch start = new CountDownLatch(1);
            final ExecutorService executor = Executors.newFixedThreadPool(workers);
            try {
                final List<Future<CompilationResult>> validResults = new ArrayList<>();
                final List<Future<CompilationResult>> failedResults = new ArrayList<>();
                for (int worker = 0; worker < workers; worker++) {
                    final int id = worker;
                    final boolean shouldFail = (id % 3 == 0);
                    final Future<CompilationResult> future = executor.submit(() -> {
                        try (IncrementalCompiler independent = new IncrementalCompiler()) {
                            ready.countDown();
                            assertTrue(start.await(10, TimeUnit.SECONDS));
                            return independent.compile(
                                List.of(shouldFail ? failingCustomer : validCustomer),
                                temporaryDirectory.resolve("stress-out-" + id),
                                fixture.loader);
                        }
                    });
                    if (shouldFail) {
                        failedResults.add(future);
                    } else {
                        validResults.add(future);
                    }
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();

                for (final Future<CompilationResult> failed : failedResults) {
                    assertFalse(failed.get(30, TimeUnit.SECONDS).success());
                }
                for (final Future<CompilationResult> valid : validResults) {
                    final CompilationResult result = valid.get(30, TimeUnit.SECONDS);
                    assertTrue(result.success(), () -> result.diagnostics().toString());
                    assertArrayEquals(baseline, result.classBytes().get(CUSTOMER_CLASS));
                    assertEquals("converted:Customer->String",
                        invokeAsType(result.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));
                }
                assertFalse(fixture.overlapDetected(),
                    "Independent compiles against the same Grails loader must never overlap AST injection");
                assertTrue(fixture.cachedTransformerEntries().isEmpty());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void distinctDefiningLoadersDoNotBlockEachOther() throws Exception {
        final Path customer = writeDomainSource("isolated", "Customer.groovy", customerSource(false));
        try (GrailsFixture fixtureA = GrailsFixture.create(temporaryDirectory.resolve("fixture-iso-a"), true);
             GrailsFixture fixtureB = GrailsFixture.create(temporaryDirectory.resolve("fixture-iso-b"), true);
             IncrementalCompiler compilerA = new IncrementalCompiler();
             IncrementalCompiler compilerB = new IncrementalCompiler()) {
            final CountDownLatch enteredA = new CountDownLatch(1);
            final CountDownLatch releaseA = new CountDownLatch(1);
            fixtureA.armPause(enteredA, releaseA);

            final ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                final Future<CompilationResult> first = executor.submit(() -> compilerA.compile(
                    List.of(customer), temporaryDirectory.resolve("iso-out-a"), fixtureA.loader));
                assertTrue(enteredA.await(10, TimeUnit.SECONDS));

                final Future<CompilationResult> second = executor.submit(() -> compilerB.compile(
                    List.of(customer), temporaryDirectory.resolve("iso-out-b"), fixtureB.loader));
                final CompilationResult secondResult = second.get(10, TimeUnit.SECONDS);
                assertTrue(secondResult.success(), () -> secondResult.diagnostics().toString());
                assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD),
                    injectedFields(secondResult.classBytes().get(CUSTOMER_CLASS)));

                releaseA.countDown();
                final CompilationResult firstResult = first.get(10, TimeUnit.SECONDS);
                assertTrue(firstResult.success(), () -> firstResult.diagnostics().toString());
                assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD),
                    injectedFields(firstResult.classBytes().get(CUSTOMER_CLASS)));
            } finally {
                releaseA.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void explicitGrailsAwareInjectionOperationFallbackResetsAndSerializesCleanly() throws Exception {
        final Path customer = writeDomainSource("fallback", "Customer.groovy", customerSource(false));
        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-fallback"), false);
             IncrementalCompiler first = new IncrementalCompiler();
             IncrementalCompiler second = new IncrementalCompiler()) {
            final CompilationResult run1 = first.compile(
                List.of(customer), temporaryDirectory.resolve("fb-1"), fixture.loader);
            assertTrue(run1.success(), () -> run1.diagnostics().toString());
            final byte[] bytes1 = run1.classBytes().get(CUSTOMER_CLASS);
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD), injectedFields(bytes1));
            assertEquals("converted:Customer->String", invokeAsType(bytes1, CUSTOMER_CLASS, fixture.loader));

            final CompilationResult run2 = second.compile(
                List.of(customer), temporaryDirectory.resolve("fb-2"), fixture.loader);
            assertTrue(run2.success(), () -> run2.diagnostics().toString());
            assertArrayEquals(bytes1, run2.classBytes().get(CUSTOMER_CLASS));

            assertSerializedConcurrentCompile(
                fixture, first, fixture.loader, second, fixture.loader, customer, "fallback");
        }
    }

    @Test
    void failsClosedWhenResetThrowsAndPreservesPrimaryCompilationFailureWhenCleanupAlsoThrows() throws Exception {
        final Path validCustomer = writeDomainSource("failclosed-ok", "Customer.groovy", customerSource(false));
        final Path brokenCustomer = writeDomainSource("failclosed-broken", "Customer.groovy", """
            package demo
            import groovy.transform.CompileStatic
            class Customer {
                String name
                @CompileStatic
                String broken() { return missingCall() }
            }
            """);

        try (GrailsFixture fixture = GrailsFixture.create(temporaryDirectory.resolve("fixture-failclosed"), true);
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            // 1. Pre-compile reset failure must fail closed rather than emitting stale/incomplete bytecode.
            fixture.failClearOnInvocation(1, "pre-reset-boom");
            final CompilationResult blocked = compiler.compile(
                List.of(validCustomer), temporaryDirectory.resolve("fc-1"), fixture.loader);
            assertFalse(blocked.success());
            assertTrue(blocked.diagnostics().stream().anyMatch(d -> d.contains("pre-reset-boom")),
                () -> blocked.diagnostics().toString());

            // 2. When compilation fails AND post-compile cleanup throws, preserve the primary compilation failure
            //    while still resetting every other healthy injector. Pre-compile reset invokes clearCachedState()
            //    twice (once per AbstractGrailsArtefactTransformer), so invocation 3 is post-compile cleanup.
            fixture.failClearOnInvocation(3, "post-cleanup-boom");
            final CompilationResult failedCompile = compiler.compile(
                List.of(brokenCustomer), temporaryDirectory.resolve("fc-2"), fixture.loader);
            assertFalse(failedCompile.success());
            assertTrue(failedCompile.diagnostics().stream().anyMatch(d -> d.contains("missingCall")),
                () -> "Primary compile error must not be masked: " + failedCompile.diagnostics());
            assertFalse(failedCompile.diagnostics().stream().anyMatch(d -> d.contains("post-cleanup-boom")),
                () -> "Cleanup failure must be attached as suppressed, not replace primary error: "
                    + failedCompile.diagnostics());
            assertEquals(0, fixture.defaultDomainToStringCacheSize(),
                "Other healthy injectors must still be cleaned even if one injector's clearCachedState throws");

            // 3. Once healthy again, subsequent compile recovers completely.
            fixture.clearResetFailure();
            final CompilationResult recovered = compiler.compile(
                List.of(validCustomer), temporaryDirectory.resolve("fc-3"), fixture.loader);
            assertTrue(recovered.success(), () -> recovered.diagnostics().toString());
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD),
                injectedFields(recovered.classBytes().get(CUSTOMER_CLASS)));
        }
    }

    private void assertSerializedConcurrentCompile(
        final GrailsFixture fixture,
        final IncrementalCompiler compilerA,
        final ClassLoader loaderA,
        final IncrementalCompiler compilerB,
        final ClassLoader loaderB,
        final Path customer,
        final String label
    ) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        fixture.armPause(entered, release);
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            final Future<CompilationResult> first = executor.submit(() -> compilerA.compile(
                List.of(customer), temporaryDirectory.resolve("conc-" + label + "-a"), loaderA));
            assertTrue(entered.await(10, TimeUnit.SECONDS));

            final CountDownLatch secondStarted = new CountDownLatch(1);
            final Future<CompilationResult> second = executor.submit(() -> {
                secondStarted.countDown();
                return compilerB.compile(
                    List.of(customer), temporaryDirectory.resolve("conc-" + label + "-b"), loaderB);
            });
            assertTrue(secondStarted.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(1, TimeUnit.SECONDS),
                "Independent compiler on the same Grails defining loader must wait");

            release.countDown();
            final CompilationResult firstResult = first.get(15, TimeUnit.SECONDS);
            final CompilationResult secondResult = second.get(15, TimeUnit.SECONDS);
            assertTrue(firstResult.success(), () -> firstResult.diagnostics().toString());
            assertTrue(secondResult.success(), () -> secondResult.diagnostics().toString());
            assertArrayEquals(
                firstResult.classBytes().get(CUSTOMER_CLASS),
                secondResult.classBytes().get(CUSTOMER_CLASS));
            assertEquals(Set.of(CONVERTERS_FIELD, BINDING_FIELD),
                injectedFields(secondResult.classBytes().get(CUSTOMER_CLASS)));
            assertEquals("converted:Customer->String",
                invokeAsType(secondResult.classBytes().get(CUSTOMER_CLASS), CUSTOMER_CLASS, fixture.loader));
            assertFalse(fixture.overlapDetected());
        } finally {
            release.countDown();
            fixture.clearPause();
            executor.shutdownNow();
        }
    }

    private Path writeDomainSource(final String variant, final String fileName, final String content)
        throws Exception {
        final Path source = temporaryDirectory.resolve(variant)
            .resolve("grails-app/domain/demo").resolve(fileName);
        Files.createDirectories(source.getParent());
        Files.writeString(source, content, StandardCharsets.UTF_8);
        return source;
    }

    private static String customerSource(final boolean withReloadMarker) {
        return """
            package demo
            class Customer {
                String name
                %s
            }
            """.formatted(withReloadMarker ? "String reloadMarker" : "");
    }

    private static String orderSource() {
        return """
            package demo
            class Order {
                String code
            }
            """;
    }

    private static byte[] rawGroovyCompile(
        final Path source,
        final Path output,
        final ClassLoader loader
    ) throws Exception {
        Files.createDirectories(output);
        final var configuration = new org.codehaus.groovy.control.CompilerConfiguration();
        configuration.setTargetDirectory(output.toFile());
        configuration.setTargetBytecode("21");
        try (var groovyLoader = new groovy.lang.GroovyClassLoader(loader, configuration)) {
            final var unit = new org.codehaus.groovy.control.CompilationUnit(configuration, null, groovyLoader);
            unit.addSource(source.toFile());
            unit.compile();
            for (final Object generated : unit.getClasses()) {
                final String name = (String) generated.getClass().getMethod("getName").invoke(generated);
                if (CUSTOMER_CLASS.equals(name)) {
                    return (byte[]) generated.getClass().getMethod("getBytes").invoke(generated);
                }
            }
        }
        throw new AssertionError("Missing generated class " + CUSTOMER_CLASS);
    }

    private static Set<String> injectedFields(final byte[] bytecode) {
        final Set<String> names = new TreeSet<>();
        new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final Object value
            ) {
                if (name.startsWith("instance") || name.equals("reloadMarker")) {
                    names.add(name);
                }
                return null;
            }
        }, ClassReader.SKIP_CODE);
        return names;
    }

    private static Object invokeAsType(
        final byte[] bytecode,
        final String className,
        final ClassLoader parent
    ) throws Exception {
        final ClassLoader child = new ClassLoader(parent) {
            @Override
            protected Class<?> findClass(final String name) throws ClassNotFoundException {
                if (className.equals(name)) {
                    return defineClass(name, bytecode, 0, bytecode.length);
                }
                throw new ClassNotFoundException(name);
            }
        };
        final Class<?> domainType = child.loadClass(className);
        final Object instance = domainType.getConstructor().newInstance();
        final Method asType = domainType.getMethod("asType", Class.class);
        return asType.invoke(instance, String.class);
    }

    private static final class GrailsFixture implements AutoCloseable {
        final URLClassLoader loader;

        private GrailsFixture(final URLClassLoader loader) {
            this.loader = loader;
        }

        static GrailsFixture create(final Path root, final boolean includeGlobalTransform) throws Exception {
            final Path sources = root.resolve("src");
            final Path classes = root.resolve("classes");
            Files.createDirectories(classes);
            final List<Path> javaFiles = new ArrayList<>();
            javaFiles.add(write(sources, "org/grails/plugins/converters/api/ConvertersApi.java", """
                package org.grails.plugins.converters.api;
                public class ConvertersApi {
                    public Object asType(Object instance, Class<?> target) {
                        return "converted:" + instance.getClass().getSimpleName() + "->" + target.getSimpleName();
                    }
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/injection/AbstractGrailsArtefactTransformer.java", """
                package org.grails.compiler.injection;
                import java.util.Collections;
                import java.util.LinkedHashSet;
                import java.util.Set;
                import java.util.concurrent.CountDownLatch;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.atomic.AtomicBoolean;
                import java.util.concurrent.atomic.AtomicInteger;
                import org.codehaus.groovy.ast.ClassNode;
                import org.codehaus.groovy.control.SourceUnit;
                public abstract class AbstractGrailsArtefactTransformer {
                    private static final Set<String> KNOWN_TRANSFORMED_CLASSES = new LinkedHashSet<>();
                    private static final AtomicInteger ACTIVE_TRANSFORMS = new AtomicInteger();
                    private static final AtomicBoolean OVERLAP_DETECTED = new AtomicBoolean();
                    private static volatile CountDownLatch pauseEntered;
                    private static volatile CountDownLatch pauseRelease;
                    private static final AtomicInteger CLEAR_INVOCATIONS = new AtomicInteger();
                    private static volatile int failClearOnCall = -1;
                    private static volatile String failClearMessage;
                    private final Set<String> classesTransformedByThis = new LinkedHashSet<>();

                    public static void armPause(CountDownLatch entered, CountDownLatch release) {
                        pauseEntered = entered;
                        pauseRelease = release;
                    }

                    public static void clearPause() {
                        pauseEntered = null;
                        pauseRelease = null;
                    }

                    public static boolean overlapDetected() {
                        return OVERLAP_DETECTED.get();
                    }

                    public static void failClearOnInvocation(int callNumber, String message) {
                        CLEAR_INVOCATIONS.set(0);
                        failClearMessage = message;
                        failClearOnCall = callNumber;
                    }

                    public static void clearResetFailure() {
                        failClearOnCall = -1;
                        failClearMessage = null;
                        CLEAR_INVOCATIONS.set(0);
                    }

                    public static Set<String> getTransformedClassNames() {
                        return Collections.unmodifiableSet(new LinkedHashSet<>(KNOWN_TRANSFORMED_CLASSES));
                    }

                    public Set<String> cachedTransformedClasses() {
                        return Collections.unmodifiableSet(new LinkedHashSet<>(classesTransformedByThis));
                    }

                    public void clearCachedState() {
                        int invocation = CLEAR_INVOCATIONS.incrementAndGet();
                        if (failClearOnCall > 0 && invocation == failClearOnCall) {
                            throw new IllegalStateException(failClearMessage);
                        }
                        classesTransformedByThis.clear();
                    }

                    public void performInjection(SourceUnit source, ClassNode classNode) {
                        if (source == null || !source.getName().replace('\\\\', '/').contains("/grails-app/domain/")) {
                            return;
                        }
                        if (ACTIVE_TRANSFORMS.incrementAndGet() > 1) {
                            OVERLAP_DETECTED.set(true);
                        }
                        try {
                            CountDownLatch entered = pauseEntered;
                            CountDownLatch release = pauseRelease;
                            if (entered != null && release != null) {
                                pauseEntered = null;
                                entered.countDown();
                                if (!release.await(10, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting for pause release");
                                }
                            }
                            if (classesTransformedByThis.contains(classNode.getName())) {
                                return;
                            }
                            KNOWN_TRANSFORMED_CLASSES.add(classNode.getName());
                            classesTransformedByThis.add(classNode.getName());
                            inject(source, classNode);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(interrupted);
                        } finally {
                            ACTIVE_TRANSFORMS.decrementAndGet();
                        }
                    }

                    protected abstract void inject(SourceUnit source, ClassNode classNode);
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/injection/ConvertersDomainTransformer.java", """
                package org.grails.compiler.injection;
                import java.lang.reflect.Modifier;
                import org.codehaus.groovy.ast.ClassHelper;
                import org.codehaus.groovy.ast.ClassNode;
                import org.codehaus.groovy.ast.FieldNode;
                import org.codehaus.groovy.ast.MethodNode;
                import org.codehaus.groovy.ast.Parameter;
                import org.codehaus.groovy.ast.expr.ArgumentListExpression;
                import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
                import org.codehaus.groovy.ast.expr.FieldExpression;
                import org.codehaus.groovy.ast.expr.MethodCallExpression;
                import org.codehaus.groovy.ast.expr.VariableExpression;
                import org.codehaus.groovy.ast.stmt.ReturnStatement;
                import org.codehaus.groovy.classgen.VariableScopeVisitor;
                import org.codehaus.groovy.control.SourceUnit;
                import org.grails.plugins.converters.api.ConvertersApi;
                public class ConvertersDomainTransformer extends AbstractGrailsArtefactTransformer {
                    @Override
                    protected void inject(SourceUnit source, ClassNode classNode) {
                        ClassNode apiType = ClassHelper.make(ConvertersApi.class);
                        FieldNode field = new FieldNode(
                            "instanceConvertersApi",
                            Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL,
                            apiType,
                            classNode,
                            new ConstructorCallExpression(apiType, new ArgumentListExpression()));
                        classNode.addField(field);
                        Parameter target = new Parameter(ClassHelper.CLASS_Type.getPlainNodeReference(), "target");
                        MethodCallExpression call = new MethodCallExpression(
                            new FieldExpression(field),
                            "asType",
                            new ArgumentListExpression(VariableExpression.THIS_EXPRESSION, new VariableExpression(target)));
                        MethodNode asType = new MethodNode(
                            "asType",
                            Modifier.PUBLIC,
                            ClassHelper.OBJECT_TYPE,
                            new Parameter[] { target },
                            ClassNode.EMPTY_ARRAY,
                            new ReturnStatement(call));
                        classNode.addMethod(asType);
                        VariableScopeVisitor scopeVisitor = new VariableScopeVisitor(source);
                        scopeVisitor.prepareVisit(classNode);
                        scopeVisitor.visitMethod(asType);
                    }
                }
                """));
            // Intentionally package-private to verify public superclass clearCachedState() dispatch.
            javaFiles.add(write(sources, "org/grails/compiler/injection/ControllerDomainTransformer.java", """
                package org.grails.compiler.injection;
                import java.lang.reflect.Modifier;
                import org.codehaus.groovy.ast.ClassHelper;
                import org.codehaus.groovy.ast.ClassNode;
                import org.codehaus.groovy.ast.FieldNode;
                import org.codehaus.groovy.ast.expr.ConstantExpression;
                import org.codehaus.groovy.control.SourceUnit;
                class ControllerDomainTransformer extends AbstractGrailsArtefactTransformer {
                    @Override
                    protected void inject(SourceUnit source, ClassNode classNode) {
                        classNode.addField(new FieldNode(
                            "instanceControllersDomainBindingApi",
                            Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL,
                            ClassHelper.STRING_TYPE,
                            classNode,
                            new ConstantExpression("binding-api")));
                    }
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/injection/DefaultGrailsDomainClassInjector.java", """
                package org.grails.compiler.injection;
                import java.util.ArrayList;
                import java.util.List;
                import org.codehaus.groovy.ast.ClassNode;
                import org.codehaus.groovy.control.SourceUnit;
                public class DefaultGrailsDomainClassInjector {
                    private List<ClassNode> classesWithInjectedToString = new ArrayList<>();

                    public void performInjection(SourceUnit source, ClassNode classNode) {
                        if (source != null && source.getName().replace('\\\\', '/').contains("/grails-app/domain/")) {
                            classesWithInjectedToString.add(classNode);
                        }
                    }

                    public int cachedToStringCount() {
                        return classesWithInjectedToString.size();
                    }
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/web/ControllerActionTransformer.java", """
                package org.grails.compiler.web;
                import groovy.transform.CompilationUnitAware;
                import org.codehaus.groovy.control.CompilationUnit;
                public class ControllerActionTransformer implements CompilationUnitAware {
                    private CompilationUnit compilationUnit;

                    @Override
                    public void setCompilationUnit(CompilationUnit unit) {
                        this.compilationUnit = unit;
                    }

                    public CompilationUnit currentCompilationUnit() {
                        return compilationUnit;
                    }
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/injection/GlobalOnlyResettableInjector.java", """
                package org.grails.compiler.injection;
                import java.util.concurrent.atomic.AtomicInteger;
                public class GlobalOnlyResettableInjector {
                    private final AtomicInteger clearCount = new AtomicInteger();

                    public void clearCachedState() {
                        clearCount.incrementAndGet();
                    }

                    public int clearCount() {
                        return clearCount.get();
                    }
                }
                """));
            javaFiles.add(write(sources, "org/grails/compiler/injection/GrailsAwareInjectionOperation.java", """
                package org.grails.compiler.injection;
                import org.codehaus.groovy.ast.ClassNode;
                import org.codehaus.groovy.classgen.GeneratorContext;
                import org.codehaus.groovy.control.CompilationUnit;
                import org.codehaus.groovy.control.SourceUnit;
                import org.grails.compiler.web.ControllerActionTransformer;
                public class GrailsAwareInjectionOperation implements CompilationUnit.IPrimaryClassNodeOperation {
                    private static Object[] classInjectors;
                    private static Object[] globalClassInjectors;

                    public GrailsAwareInjectionOperation() {
                        initializeState();
                    }

                    private static void initializeState() {
                        if (classInjectors != null) {
                            return;
                        }
                        classInjectors = new Object[] {
                            new ConvertersDomainTransformer(),
                            new ControllerDomainTransformer(),
                            new DefaultGrailsDomainClassInjector(),
                            new ControllerActionTransformer()
                        };
                        globalClassInjectors = new Object[] {
                            new GlobalOnlyResettableInjector()
                        };
                    }

                    public static Object[] getClassInjectors() {
                        initializeState();
                        return classInjectors;
                    }

                    public static Object[] getGlobalClassInjectors() {
                        initializeState();
                        return globalClassInjectors;
                    }

                    @Override
                    public void call(SourceUnit source, GeneratorContext context, ClassNode classNode) {
                        for (Object injector : getClassInjectors()) {
                            if (injector instanceof AbstractGrailsArtefactTransformer transformer) {
                                transformer.performInjection(source, classNode);
                            } else if (injector instanceof DefaultGrailsDomainClassInjector domainInjector) {
                                domainInjector.performInjection(source, classNode);
                            }
                        }
                    }
                }
                """));
            if (includeGlobalTransform) {
                javaFiles.add(write(sources, "org/grails/compiler/injection/GlobalGrailsClassInjectorTransformation.java", """
                    package org.grails.compiler.injection;
                    import groovy.transform.CompilationUnitAware;
                    import org.codehaus.groovy.ast.ASTNode;
                    import org.codehaus.groovy.ast.ClassNode;
                    import org.codehaus.groovy.control.CompilationUnit;
                    import org.codehaus.groovy.control.CompilePhase;
                    import org.codehaus.groovy.control.SourceUnit;
                    import org.codehaus.groovy.transform.ASTTransformation;
                    import org.codehaus.groovy.transform.GroovyASTTransformation;
                    @GroovyASTTransformation(phase = CompilePhase.CANONICALIZATION)
                    public class GlobalGrailsClassInjectorTransformation
                        implements ASTTransformation, CompilationUnitAware {
                        private CompilationUnit compilationUnit;

                        @Override
                        public void setCompilationUnit(CompilationUnit unit) {
                            this.compilationUnit = unit;
                        }

                        @Override
                        public void visit(ASTNode[] nodes, SourceUnit source) {
                            Object[] injectors = GrailsAwareInjectionOperation.getClassInjectors();
                            for (Object injector : injectors) {
                                if (injector instanceof CompilationUnitAware aware) {
                                    aware.setCompilationUnit(compilationUnit);
                                }
                            }
                            if (source == null || source.getAST() == null) {
                                return;
                            }
                            for (ClassNode classNode : source.getAST().getClasses()) {
                                for (Object injector : injectors) {
                                    if (injector instanceof AbstractGrailsArtefactTransformer transformer) {
                                        transformer.performInjection(source, classNode);
                                    } else if (injector instanceof DefaultGrailsDomainClassInjector domainInjector) {
                                        domainInjector.performInjection(source, classNode);
                                    }
                                }
                            }
                        }
                    }
                    """));
                final Path serviceFile = classes.resolve(
                    "META-INF/services/org.codehaus.groovy.transform.ASTTransformation");
                Files.createDirectories(serviceFile.getParent());
                Files.writeString(serviceFile,
                    "org.grails.compiler.injection.GlobalGrailsClassInjectorTransformation\n",
                    StandardCharsets.UTF_8);
            }

            final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
            final String classpath = System.getProperty(
                "triumph.testClasspath", System.getProperty("java.class.path", ""));
            final List<String> args = new ArrayList<>();
            args.add("-classpath");
            args.add(classpath);
            args.add("-d");
            args.add(classes.toString());
            for (final Path file : javaFiles) {
                args.add(file.toString());
            }
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final int status = javac.run(null, null, new PrintStream(err, true, StandardCharsets.UTF_8),
                args.toArray(String[]::new));
            assertEquals(0, status, () -> "Failed to compile Grails test fixture: " + err.toString(StandardCharsets.UTF_8));
            return new GrailsFixture(new URLClassLoader(
                new URL[] { classes.toUri().toURL() },
                IncrementalCompilerGrailsStateTest.class.getClassLoader()));
        }

        private static Path write(final Path root, final String relative, final String content) throws Exception {
            final Path path = root.resolve(relative);
            Files.createDirectories(path.getParent());
            Files.writeString(path, content, StandardCharsets.UTF_8);
            return path;
        }

        Set<String> cachedTransformerEntries() throws Exception {
            final Set<String> cached = new TreeSet<>();
            final Class<?> operation = loader.loadClass(GrailsCompilerState.OPERATION_CLASS_NAME);
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            final Method getter = abstractTransformer.getMethod("cachedTransformedClasses");
            final Object[] injectors = (Object[]) operation.getMethod("getClassInjectors").invoke(null);
            for (final Object injector : injectors) {
                if (abstractTransformer.isInstance(injector)) {
                    @SuppressWarnings("unchecked")
                    final Set<String> names = (Set<String>) getter.invoke(injector);
                    cached.addAll(names);
                }
            }
            return cached;
        }

        @SuppressWarnings("unchecked")
        Set<String> runtimeKnownTransformedClasses() throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            return (Set<String>) abstractTransformer.getMethod("getTransformedClassNames").invoke(null);
        }

        int defaultDomainToStringCacheSize() throws Exception {
            final Class<?> operation = loader.loadClass(GrailsCompilerState.OPERATION_CLASS_NAME);
            final Object[] injectors = (Object[]) operation.getMethod("getClassInjectors").invoke(null);
            for (final Object injector : injectors) {
                if (injector.getClass().getName().equals(
                    "org.grails.compiler.injection.DefaultGrailsDomainClassInjector")) {
                    return (int) injector.getClass().getMethod("cachedToStringCount").invoke(injector);
                }
            }
            throw new AssertionError("Missing DefaultGrailsDomainClassInjector");
        }

        Object controllerActionCompilationUnit() throws Exception {
            final Class<?> operation = loader.loadClass(GrailsCompilerState.OPERATION_CLASS_NAME);
            final Object[] injectors = (Object[]) operation.getMethod("getClassInjectors").invoke(null);
            for (final Object injector : injectors) {
                if (injector.getClass().getName().equals(
                    "org.grails.compiler.web.ControllerActionTransformer")) {
                    return injector.getClass().getMethod("currentCompilationUnit").invoke(injector);
                }
            }
            throw new AssertionError("Missing ControllerActionTransformer");
        }

        int globalOnlyClearCount() throws Exception {
            final Class<?> operation = loader.loadClass(GrailsCompilerState.OPERATION_CLASS_NAME);
            final Object[] injectors = (Object[]) operation.getMethod("getGlobalClassInjectors").invoke(null);
            return (int) injectors[0].getClass().getMethod("clearCount").invoke(injectors[0]);
        }

        void armPause(final CountDownLatch entered, final CountDownLatch release) throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            abstractTransformer.getMethod("armPause", CountDownLatch.class, CountDownLatch.class)
                .invoke(null, entered, release);
        }

        void clearPause() throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            abstractTransformer.getMethod("clearPause").invoke(null);
        }

        boolean overlapDetected() throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            return (boolean) abstractTransformer.getMethod("overlapDetected").invoke(null);
        }

        void failClearOnInvocation(final int callNumber, final String message) throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            abstractTransformer.getMethod("failClearOnInvocation", int.class, String.class)
                .invoke(null, callNumber, message);
        }

        void clearResetFailure() throws Exception {
            final Class<?> abstractTransformer = loader.loadClass(
                "org.grails.compiler.injection.AbstractGrailsArtefactTransformer");
            abstractTransformer.getMethod("clearResetFailure").invoke(null);
        }

        @Override
        public void close() throws IOException {
            loader.close();
        }
    }
}

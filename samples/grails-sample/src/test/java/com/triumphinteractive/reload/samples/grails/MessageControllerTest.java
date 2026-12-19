package com.triumphinteractive.reload.samples.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.grails.datastore.gorm.GormEntity;
import org.grails.orm.hibernate.HibernateDatastore;
import org.springframework.context.ApplicationContext;
import org.springframework.context.MessageSource;
import org.springframework.core.env.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.CompilationResult;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.IncrementalCompiler;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.TransactionalContextRebuildHandler;
import com.triumphinteractive.reload.engine.TransactionalResourcePublisher;
import com.triumphinteractive.reload.grails.GrailsReloadClassLoader;
import com.triumphinteractive.reload.grails.GrailsTransactionalResourcePublisher;
import com.triumphinteractive.reload.grails.ResourceOutputPublisher;

/** Verifies the stable, machine-parseable Tier 1.5 observation surface. */
final class MessageControllerTest {
    @Test
    void pluginOwnedAttachIsTrueOnlyForAuto() {
        final String previous = System.getProperty("triumph.reload.attach");
        try {
            System.clearProperty("triumph.reload.attach");
            assertFalse(Application.pluginOwnedAttach());
            System.setProperty("triumph.reload.attach", "auto");
            assertTrue(Application.pluginOwnedAttach());
            System.setProperty("triumph.reload.attach", "launcher");
            assertFalse(Application.pluginOwnedAttach());
        } finally {
            if (previous == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", previous);
            }
        }
    }

    @Test
    void tier15ResponseIncludesProcessBeanIdentityAndMessage() {
        final MessageService service = new MessageService();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(service)
                + "|message=grails-v1",
            MessageController.tier15Response(service));
    }

    @Test
    void tier15ResponsePreservesExactProcessAndServiceIdentityAcrossRepeatedObservations() {
        final MessageService service = new MessageService();

        assertEquals(MessageController.tier15Response(service), MessageController.tier15Response(service));
    }

    @Test
    void tier15ControllerFormatsProcessControllerIdentityAndMessage() {
        final MessageController controller = new MessageController(
            new MessageService(), new LateService(), messageSourceContext(), emptyEnvironment());

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|message=grails-v1",
            controller.tier15Controller());
    }

    @Test
    void interceptorResponseIncludesControllerAndInterceptorIdentities() {
        final Object controller = new Object();
        final Object interceptor = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|interceptorIdentity=" + System.identityHashCode(interceptor)
                + "|ran=true|evidence=interceptor-v1",
            MessageController.interceptorResponse(controller, interceptor, true, "interceptor-v1"));
    }

    @Test
    void interceptorResponseReportsAbsentInterceptorEvidence() {
        final Object controller = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|interceptorIdentity=0|ran=false|evidence=absent",
            MessageController.interceptorResponse(controller, null, false, "absent"));
    }

    @Test
    void commandResponseIncludesControllerAndCommandIdentities() {
        final Object controller = new Object();
        final Object command = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|commandIdentity=" + System.identityHashCode(command)
                + "|registered=true|evidence=command-v1",
            MessageController.commandResponse(controller, command, true, "command-v1"));
    }

    @Test
    void commandResponseReportsAbsentCommandEvidence() {
        final Object controller = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|commandIdentity=0|registered=false|evidence=absent",
            MessageController.commandResponse(controller, null, false, "absent"));
    }

    @Test
    void evidenceCommandExposesBaselineEvidence() {
        assertEquals("command-v1", new EvidenceCommand().evidence());
    }

    @Test
    void evidenceCommandCompilesIntoTheEngineClassOutputDirectory() {
        final java.net.URL location = EvidenceCommand.class.getProtectionDomain().getCodeSource().getLocation();
        assertTrue(
            location != null && location.toString().replace('\\', '/').contains("classes/groovy/main"),
            () -> "EvidenceCommand must compile into groovy/main so ReloadEngine can baseline it: " + location);
    }

    @Test
    void groovyResponseIncludesControllerAndServiceIdentities() {
        final Object controller = new Object();
        final Object probe = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|groovyServiceIdentity=" + System.identityHashCode(probe)
                + "|registered=true|message=groovy-v1",
            MessageController.groovyResponse(controller, probe, true, "groovy-v1"));
    }

    @Test
    void groovyResponseReportsAbsentGroovyService() {
        final Object controller = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|identity=" + System.identityHashCode(controller)
                + "|groovyServiceIdentity=0|registered=false|message=absent",
            MessageController.groovyResponse(controller, null, false, "absent"));
    }

    @Test
    void groovyProbeServiceExposesBaselineMessage() {
        assertEquals("groovy-v1", new GroovyProbeService().message());
    }

    @Test
    void groovyProbeServiceCompilesIntoTheEngineClassOutputDirectory() {
        final java.net.URL location = GroovyProbeService.class.getProtectionDomain().getCodeSource().getLocation();
        assertTrue(
            location != null && location.toString().replace('\\', '/').contains("classes/groovy/main"),
            () -> "GroovyProbeService must compile into groovy/main so ReloadEngine can baseline it: " + location);
    }

    @Test
    void incrementalCompilerAppliesGormAstForAddedDomainProperty(@TempDir final Path directory) throws Exception {
        final Path source = directory.resolve(
            "grails-app/domain/com/triumphinteractive/reload/samples/grails/MappingProbe.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package com.triumphinteractive.reload.samples.grails
            class MappingProbe {
                String reloadMarker
            }
            """);
        final Path output = directory.resolve("classes");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source), output);

            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));
            try (URLClassLoader loader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
                final Class<?> domainClass = loader.loadClass(
                    "com.triumphinteractive.reload.samples.grails.MappingProbe");
                final List<String> declaredFields = Arrays.stream(domainClass.getDeclaredFields())
                    .map(java.lang.reflect.Field::getName)
                    .toList();

                assertTrue(GormEntity.class.isAssignableFrom(domainClass));
                assertTrue(declaredFields.containsAll(List.of("id", "version", "reloadMarker")));
                assertEquals(String.class, domainClass.getMethod("getReloadMarker").getReturnType());
            }
        }
    }

    @Test
    void incrementalCompilerAppliesGormAstWhenRecompilingALoadedDomain(@TempDir final Path directory)
        throws Exception {
        final Path source = directory.resolve(
            "grails-app/domain/com/triumphinteractive/reload/samples/grails/MappingProbe.groovy");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package com.triumphinteractive.reload.samples.grails
            class MappingProbe {
                String name
            }
            """);
        final Path classPathDirectory = directory.resolve("classes");
        final Path stagingDirectory = directory.resolve("staging");
        final String binaryName = "com.triumphinteractive.reload.samples.grails.MappingProbe";

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult first = compiler.compile(List.of(source), classPathDirectory);
            assertTrue(first.success(), () -> String.join(System.lineSeparator(), first.diagnostics()));

            try (URLClassLoader parent = new URLClassLoader(
                new URL[] {classPathDirectory.toUri().toURL()}, getClass().getClassLoader())) {
                final Class<?> loaded = parent.loadClass(binaryName);
                assertFalse(Arrays.stream(loaded.getDeclaredFields())
                    .map(java.lang.reflect.Field::getName)
                    .anyMatch("reloadMarker"::equals));

                Files.writeString(source, """
                    package com.triumphinteractive.reload.samples.grails
                    class MappingProbe {
                        String name
                        String reloadMarker
                    }
                    """);
                final CompilationResult second = compiler.compile(
                    List.of(source), stagingDirectory, classPathDirectory, parent);
                assertTrue(second.success(), () -> String.join(System.lineSeparator(), second.diagnostics()));

                final byte[] bytes = second.classBytes().get(binaryName);
                final Class<?> redefined = new ClassLoader(getClass().getClassLoader()) {
                    Class<?> defineDomain() {
                        return defineClass(binaryName, bytes, 0, bytes.length);
                    }
                }.defineDomain();
                final List<String> declaredFields = Arrays.stream(redefined.getDeclaredFields())
                    .map(java.lang.reflect.Field::getName)
                    .toList();

                assertTrue(GormEntity.class.isAssignableFrom(redefined));
                assertTrue(declaredFields.containsAll(List.of("id", "version", "name", "reloadMarker")));
                assertEquals(String.class, redefined.getMethod("getReloadMarker").getReturnType());
            }
        }
    }

    @Test
    void replacementGormMappingUsesTheRecompiledReloadProbeInsteadOfTheWarmParent(
        @TempDir final Path directory
    ) throws Exception {
        final String binaryName = ReloadProbe.class.getName();
        final Path source = directory.resolve("grails-app/domain/com/triumphinteractive/reload/samples/grails/ReloadProbe.groovy");
        final Path output = directory.resolve("classes");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
            package com.triumphinteractive.reload.samples.grails
            class ReloadProbe {
                String name
                String reloadMarker
            }
            """);

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult result = compiler.compile(List.of(source), output);
            assertTrue(result.success(), () -> String.join(System.lineSeparator(), result.diagnostics()));

            final Class<?> warmProbe = ReloadProbe.class;
            assertFalse(Arrays.stream(warmProbe.getDeclaredFields())
                .map(java.lang.reflect.Field::getName)
                .anyMatch("reloadMarker"::equals));
            try (GrailsReloadClassLoader replacementLoader = GrailsReloadClassLoader.forReplacement(
                List.of(output.toUri().toURL(), Application.class.getProtectionDomain().getCodeSource().getLocation()),
                warmProbe.getClassLoader(), Set.of(warmProbe.getPackageName()))) {
                final Class<?> replacementProbe = replacementLoader.loadClass(binaryName);
                assertNotSame(warmProbe, replacementProbe);
                assertEquals(String.class, replacementProbe.getDeclaredField("reloadMarker").getType());

                final ClassLoader previous = Thread.currentThread().getContextClassLoader();
                Thread.currentThread().setContextClassLoader(replacementLoader);
                try {
                    @SuppressWarnings("rawtypes")
                    final List<Class> applicationClasses = new ArrayList<>(new Application().classes());
                    @SuppressWarnings("rawtypes")
                    final List<Class> reloadProbes = applicationClasses.stream()
                        .filter(candidate -> candidate.getName().equals(binaryName))
                        .toList();
                    assertEquals(1, reloadProbes.size());
                    assertSame(replacementProbe, reloadProbes.getFirst());

                    final HibernateDatastore datastore = new HibernateDatastore(replacementProbe);
                    try {
                        assertSame(replacementProbe,
                            datastore.getMappingContext().getPersistentEntity(binaryName).getJavaClass());
                        assertEquals(String.class, datastore.getMappingContext()
                            .getPersistentEntity(binaryName).getPropertyByName("reloadMarker").getType());
                    } finally {
                        datastore.close();
                    }
                } finally {
                    Thread.currentThread().setContextClassLoader(previous);
                }
            }
        }
    }

    @Test
    void domainResponseFormatsArtefactMappedAndProperties() {
        assertEquals(
            "gorm-v1|artefact=true|mapped=true|properties=name,version",
            MessageController.domainResponse("gorm-v1", true, true, "name,version"));
    }

    @Test
    void probeTagLibDeclaresEvidenceAsAReturnObjectTag() {
        assertEquals(List.of("evidence"), ProbeTagLib.returnObjectForTags);
        assertEquals("taglib-v1", new ProbeTagLib().message());
    }

    @Test
    void taglibResponseIncludesLookupAndTaglibIdentities() {
        final Object lookup = new Object();
        final Object taglib = new Object();

        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|lookupIdentity=" + System.identityHashCode(lookup)
                + "|tagLibIdentity=" + System.identityHashCode(taglib)
                + "|registered=true|invocation=taglib-v1|gsp=unresolved",
            MessageController.taglibResponse(lookup, taglib, "taglib-v1", "unresolved"));
    }

    @Test
    void taglibReportsUnregisteredWhenLookupReturnsNull() {
        final MessageSource messageSource = (MessageSource) Proxy.newProxyInstance(
            MessageSource.class.getClassLoader(), new Class<?>[] {MessageSource.class}, (proxy, method, arguments) -> null);
        final Object lookup = new Object() {
            public Object lookupTagLibrary(final String namespace, final String name) {
                return null;
            }
        };
        final ApplicationContext context = (ApplicationContext) Proxy.newProxyInstance(
            ApplicationContext.class.getClassLoader(),
            new Class<?>[] {ApplicationContext.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("containsBean")) {
                    return "gspTagLibraryLookup".equals(arguments[0]);
                }
                if (method.getName().equals("getBean")) {
                    return "messageSource".equals(arguments[0]) ? messageSource : lookup;
                }
                return null;
            });
        final MessageController controller = new MessageController(
            new MessageService(), new LateService(), context, emptyEnvironment());
        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|lookupIdentity=" + System.identityHashCode(lookup)
                + "|tagLibIdentity=0|registered=false|invocation=unavailable|gsp=absent",
            controller.taglib());
    }

    @Test
    void taglibReportsUnregisteredWhenLookupReturnsANonGroovyObject() {
        final MessageSource messageSource = (MessageSource) Proxy.newProxyInstance(
            MessageSource.class.getClassLoader(), new Class<?>[] {MessageSource.class}, (proxy, method, arguments) -> null);
        final Object lookup = new Object() {
            public Object lookupTagLibrary(final String namespace, final String name) {
                return new Object();
            }
        };
        final ApplicationContext context = (ApplicationContext) Proxy.newProxyInstance(
            ApplicationContext.class.getClassLoader(),
            new Class<?>[] {ApplicationContext.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("containsBean")) {
                    return "gspTagLibraryLookup".equals(arguments[0]);
                }
                if (method.getName().equals("getBean")) {
                    return "messageSource".equals(arguments[0]) ? messageSource : lookup;
                }
                return null;
            });
        final MessageController controller = new MessageController(
            new MessageService(), new LateService(), context, emptyEnvironment());
        assertEquals(
            "pid=" + ProcessHandle.current().pid()
                + "|lookupIdentity=" + System.identityHashCode(lookup)
                + "|tagLibIdentity=0|registered=false|invocation=unavailable|gsp=absent",
            controller.taglib());
    }

    @Test
    void classesLoadsSampleArtefactsFromTheThreadContextClassLoader() {
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        final AtomicInteger reloadProbeLoads = new AtomicInteger();
        final ClassLoader contextLoader = new ClassLoader(original) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.equals("com.triumphinteractive.reload.samples.grails.ReloadProbe")) {
                    reloadProbeLoads.incrementAndGet();
                }
                return super.loadClass(name, resolve);
            }
        };
        Thread.currentThread().setContextClassLoader(contextLoader);
        try {
            new Application().classes();
            assertEquals(1, reloadProbeLoads.get());
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void sampleWatchRootsIncludeJavaTaglibs() {
        assertTrue(Application.sourceDirectories().stream()
            .anyMatch(path -> path.endsWith(Path.of("grails-app", "taglib"))));
    }

    @Test
    void sampleWatchRootsIncludeCommands() {
        assertTrue(Application.sourceDirectories().stream()
            .anyMatch(path -> path.endsWith(Path.of("grails-app", "commands"))));
    }


    @Test
    void activeLoaderSupplierFollowsTheCurrentContextLoader() throws ClassNotFoundException {
        final AtomicInteger firstCalls = new AtomicInteger();
        final AtomicInteger secondCalls = new AtomicInteger();
        final ClassLoader first = countingLoader(firstCalls);
        final ClassLoader second = countingLoader(secondCalls);
        final AtomicReference<ClassLoader> active = new AtomicReference<>(first);
        final EngineConfig config = Application.engineConfig(List.of(Path.of("source")), Path.of("output"), active::get);

        config.targetClassLoader().loadClass("sample.First");
        active.set(second);
        config.targetClassLoader().loadClass("sample.Second");

        assertEquals(1, firstCalls.get());
        assertEquals(1, secondCalls.get());
    }

    @Test
    void transactionalPublisherMapsConfigurationResourcesIntoRuntimeOutput(@TempDir final Path directory) throws Exception {
        final Path configuration = Files.createDirectories(directory.resolve("grails-app/conf"));
        final Path runtimeOutput = Files.createDirectories(directory.resolve("runtime"));
        final Path source = configuration.resolve("application.yml");
        Files.writeString(source, "feature: enabled");
        final GrailsTransactionalResourcePublisher publisher = new GrailsTransactionalResourcePublisher(
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(configuration, runtimeOutput))));

        final var publication = publisher.prepare(List.of(source));
        publication.publish();

        assertEquals("feature: enabled", Files.readString(runtimeOutput.resolve("application.yml")));
        publication.commit();
    }

    @Test
    void outcomeAwareListenerPrintsTheEngineOutcomeFields() {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final Application.ConsoleReloadListener listener = new Application.ConsoleReloadListener(new PrintStream(output));

        listener.onReloadCompleted(ReloadTier.CONTEXT_REBUILD, false, "previous context recovered", Duration.ofMillis(7));

        assertEquals(
            "[triumph] tier=CONTEXT_REBUILD applied=false in 7ms - previous context recovered" + System.lineSeparator(),
            output.toString());
    }

    @Test
    void failedReplacementRollsBackOutputBeforeRecoveringAndLeavesEngineUsable(@TempDir final Path directory)
        throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("grails-app/conf"));
        final Path output = Files.createDirectories(directory.resolve("runtime"));
        final Path source = sourceRoot.resolve("application.yml");
        final Path target = output.resolve("application.yml");
        Files.writeString(source, "feature: new");
        Files.writeString(target, "feature: old");
        final List<String> events = new ArrayList<>();
        final AtomicInteger replacements = new AtomicInteger();
        final GrailsTransactionalResourcePublisher delegate = new GrailsTransactionalResourcePublisher(
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, output))));
        final TransactionalResourcePublisher publisher = resources -> trackingPublication(
            delegate.prepare(resources), events, target);
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changed) {
                if (replacements.getAndIncrement() == 0) {
                    assertEquals("feature: new", readString(target));
                    events.add("replace failed");
                    return ContextReplacementOutcome.recoveryRequired(
                        RebuildOutcome.failure(Duration.ZERO, "candidate failed"));
                }
                events.add("replace succeeded");
                return ContextReplacementOutcome.completed(RebuildOutcome.success(Duration.ZERO, "rebuilt"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changed) {
                assertEquals("feature: old", readString(target));
                events.add("recover old");
                return RebuildOutcome.success(Duration.ZERO, "recovered");
            }
        };
        try (ReloadEngine engine = new ReloadEngine(
            EngineConfig.of(List.of(sourceRoot), directory.resolve("classes")),
            new com.triumphinteractive.reload.core.ReloadListener() { },
            handler,
            changed -> com.triumphinteractive.reload.engine.EvictionOutcome.success(0, Duration.ZERO, "unused"),
            changed -> com.triumphinteractive.reload.engine.PostRedefinitionOutcome.success(Duration.ZERO, "unused"),
            publisher)) {
            assertEquals(false, engine.reloadNow(List.of(source)).applied());
            assertEquals(List.of("publish new", "replace failed", "rollback old", "recover old"), events);
            assertEquals("feature: old", Files.readString(target));

            Files.writeString(source, "feature: usable");
            assertEquals(true, engine.reloadNow(List.of(source)).applied());
            assertEquals("feature: usable", Files.readString(target));
        }
    }

    @Test
    void failedInternalResourceRestoreTerminalizesTheSampleEngine(@TempDir final Path directory) throws Exception {
        final Path sourceRoot = Files.createDirectories(directory.resolve("grails-app/conf"));
        final Path output = Files.createDirectories(directory.resolve("runtime"));
        final Path classes = Files.createDirectories(directory.resolve("classes"));
        final Path changed = sourceRoot.resolve("application.yml");
        final Path unmapped = directory.resolve("unmapped.yml");
        Files.writeString(changed, "feature: changed");
        Files.writeString(output.resolve("application.yml"), "feature: original");
        Files.writeString(unmapped, "feature: unmapped");
        final ResourceOutputPublisher publisher = resourcePublisherWithFailingRestore(
            List.of(new ResourceOutputPublisher.Mapping(sourceRoot, output)));
        final AtomicInteger frameworkCalls = new AtomicInteger();

        try (ReloadEngine engine = new ReloadEngine(
            EngineConfig.of(List.of(sourceRoot), classes),
            new com.triumphinteractive.reload.core.ReloadListener() { },
            sources -> {
                frameworkCalls.incrementAndGet();
                return RebuildOutcome.success(Duration.ZERO, "must not run");
            },
            resources -> com.triumphinteractive.reload.engine.EvictionOutcome.success(0, Duration.ZERO, "unused"),
            sources -> com.triumphinteractive.reload.engine.PostRedefinitionOutcome.success(Duration.ZERO, "unused"),
            new GrailsTransactionalResourcePublisher(publisher))) {
            engine.start();

            final var outcome = engine.reloadNow(List.of(changed, unmapped));

            assertEquals(ReloadTier.JVM_RESTART, outcome.tier());
            assertFalse(outcome.applied());
            assertTrue(outcome.detail().contains("restore failed"), outcome::detail);
            assertFalse(engine.isRunning());
            assertEquals(0, frameworkCalls.get());
            final IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> engine.reloadNow(List.of(changed)));
            assertTrue(rejected.getMessage().contains("unrecoverable"), rejected::getMessage);
        }
    }

    private static ResourceOutputPublisher resourcePublisherWithFailingRestore(
        final List<ResourceOutputPublisher.Mapping> mappings
    ) throws ReflectiveOperationException {
        final Class<?> restorerType = Class.forName(
            "com.triumphinteractive.reload.grails.ResourceOutputPublisher$SnapshotRestorer");
        final Object restorer = Proxy.newProxyInstance(
            restorerType.getClassLoader(),
            new Class<?>[] {restorerType},
            (proxy, method, arguments) -> { throw new java.io.IOException("restore failed"); });
        final var constructor = ResourceOutputPublisher.class.getDeclaredConstructor(List.class, restorerType);
        constructor.setAccessible(true);
        return constructor.newInstance(mappings, restorer);
    }

    private static TransactionalResourcePublisher.Publication trackingPublication(
        final TransactionalResourcePublisher.Publication delegate,
        final List<String> events,
        final Path target
    ) {
        return new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() throws java.io.IOException {
                delegate.publish();
                events.add("publish " + Files.readString(target).substring("feature: ".length()));
            }

            @Override
            public void commit() throws java.io.IOException {
                delegate.commit();
            }

            @Override
            public void rollback() throws java.io.IOException {
                delegate.rollback();
                events.add("rollback old");
            }
        };
    }

    private static String readString(final Path path) {
        try {
            return Files.readString(path);
        } catch (final java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static ClassLoader countingLoader(final AtomicInteger calls) {
        return new ClassLoader(null) {
            @Override
            public Class<?> loadClass(final String name) {
                calls.incrementAndGet();
                return Object.class;
            }

            @Override
            public URL getResource(final String name) {
                return null;
            }
        };
    }

    private static ApplicationContext messageSourceContext() {
        final MessageSource messageSource = (MessageSource) Proxy.newProxyInstance(
            MessageSource.class.getClassLoader(), new Class<?>[] {MessageSource.class}, (proxy, method, arguments) -> null);
        return (ApplicationContext) Proxy.newProxyInstance(
            ApplicationContext.class.getClassLoader(),
            new Class<?>[] {ApplicationContext.class},
            (proxy, method, arguments) -> method.getName().equals("getBean") ? messageSource : null);
    }

    private static Environment emptyEnvironment() {
        return (Environment) Proxy.newProxyInstance(
            Environment.class.getClassLoader(), new Class<?>[] {Environment.class}, (proxy, method, arguments) -> null);
    }
}

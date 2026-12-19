package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.engine.ContextReplacementOutcome;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;
import com.triumphinteractive.reload.engine.RebuildOutcome;

class GrailsContextRebuildHandlerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void executesSuccessfulContextReplacementForNewArtefact() {
        final GrailsContextRebuildHandler handler = handler(RebuildOutcome.success(
            Duration.ofMillis(12), "fresh Grails context"));

        final RebuildOutcome outcome = handler.rebuild(List.of(Path.of(
            "grails-app/services/example/LateService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertTrue(outcome.detail().contains("fresh Grails context"));
    }

    @Test
    void requiresRebuildForDomainAndUrlMappingsSourcesBeforeInPlaceRedefinition() {
        final GrailsContextRebuildHandler handler = handler(RebuildOutcome.success(
            Duration.ZERO, "must not run"));

        assertTrue(handler.requiresRebuild(List.of(Path.of("grails-app/domain/example/Book.groovy"))));
        assertTrue(handler.requiresRebuild(List.of(
            Path.of("grails-app/controllers/example/UrlMappings.groovy"))));
        assertTrue(handler.requiresRebuild(List.of(
            Path.of("grails-app/init/example/BootStrap.groovy"))));
        assertFalse(handler.requiresRebuild(List.of(Path.of("grails-app/services/example/BookService.java"))));
        assertFalse(handler.requiresRebuild(List.of(
            Path.of("grails-app/controllers/example/BookController.groovy"))));
    }

    @Test
    void propagatesContextReplacementFailure() {
        final GrailsContextRebuildHandler handler = handler(RebuildOutcome.failure(
            Duration.ofMillis(9), "embedded container did not restart"));

        final RebuildOutcome outcome = handler.rebuild(List.of(Path.of(
            "grails-app/services/example/LateService.java")));

        assertFalse(outcome.success());
        assertTrue(outcome.detail().contains("embedded container did not restart"));
    }

    @Test
    void successfulContextReplacementReappliesLiveMessageReread() throws Exception {
        DefaultGrailsRuntime.resetLiveMessageRereadForTests();
        final Path messages = temporaryDirectory.resolve("messages.properties");
        writeAt(messages, "message=old", 1_000L);
        final ReloadableResourceBundleMessageSource replacementSource =
            new ReloadableResourceBundleMessageSource();
        replacementSource.setBasename(temporaryDirectory.resolve("messages").toUri().toString());
        replacementSource.setCacheMillis(-1);
        assertEquals("old", replacementSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=new", 3_000L);

        final ReloadableResourceBundleMessageSource initialSource = new ReloadableResourceBundleMessageSource();
        writeAt(temporaryDirectory.resolve("initial-messages.properties"), "message=initial", 1_000L);
        initialSource.setBasename(temporaryDirectory.resolve("initial-messages").toUri().toString());
        final MutableMessageApplication application = new MutableMessageApplication(
            new DefaultGrailsRuntimeTest.MessageContext(initialSource));
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            application, new Object(), Set.of(temporaryDirectory));
        assertTrue(runtime.enableLiveMessageReread().successful());
        final GrailsContextReplacement replacement = new GrailsContextReplacement() {
            @Override
            public RebuildOutcome replace(final List<Path> changedSources) {
                application.mainContext.set(new DefaultGrailsRuntimeTest.MessageContext(replacementSource));
                return RebuildOutcome.success(Duration.ZERO, "replacement active");
            }
        };
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, null, true, true)),
            replacement);

        final RebuildOutcome outcome = handler.rebuild(
            List.of(Path.of("grails-app/services/example/LateService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals("new", replacementSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=newer", 5_000L);
        assertEquals("newer", replacementSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void successfulContextRecoveryReappliesLiveMessageReread() throws Exception {
        DefaultGrailsRuntime.resetLiveMessageRereadForTests();
        final Path messages = temporaryDirectory.resolve("recovered-messages.properties");
        writeAt(messages, "message=old", 1_000L);
        final ReloadableResourceBundleMessageSource recoveredSource =
            new ReloadableResourceBundleMessageSource();
        recoveredSource.setBasename(temporaryDirectory.resolve("recovered-messages").toUri().toString());
        recoveredSource.setCacheMillis(-1);
        assertEquals("old", recoveredSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=new", 3_000L);

        final ReloadableResourceBundleMessageSource initialSource = new ReloadableResourceBundleMessageSource();
        writeAt(temporaryDirectory.resolve("initial-recovery-messages.properties"), "message=initial", 1_000L);
        initialSource.setBasename(
            temporaryDirectory.resolve("initial-recovery-messages").toUri().toString());
        final MutableMessageApplication application = new MutableMessageApplication(
            new DefaultGrailsRuntimeTest.MessageContext(initialSource));
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            application, new Object(), Set.of(temporaryDirectory));
        assertTrue(runtime.enableLiveMessageReread().successful());
        final GrailsContextReplacement replacement = new GrailsContextReplacement() {
            @Override
            public RebuildOutcome replace(final List<Path> changedSources) {
                return RebuildOutcome.failure(Duration.ZERO, "candidate failed");
            }

            @Override
            public ContextReplacementOutcome replacePhase(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(replace(changedSources));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                application.mainContext.set(new DefaultGrailsRuntimeTest.MessageContext(recoveredSource));
                return RebuildOutcome.success(Duration.ZERO, "previous context recovered");
            }
        };
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, null, true, true)),
            replacement);
        final List<Path> sources = List.of(Path.of("grails-app/services/example/LateService.java"));

        final ContextReplacementOutcome replacementOutcome = handler.replace(sources);
        final RebuildOutcome recovery = handler.recover(sources);

        assertTrue(replacementOutcome.recoveryRequired());
        assertTrue(recovery.success(), recovery::detail);
        assertEquals("new", recoveredSource.getMessage("message", null, Locale.ROOT));
        writeAt(messages, "message=newer", 5_000L);
        assertEquals("newer", recoveredSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void contextReplacementDoesNotDisableProductionCachingWithoutAnAttachRequest() throws Exception {
        DefaultGrailsRuntime.resetLiveMessageRereadForTests();
        final Path messages = temporaryDirectory.resolve("production-messages.properties");
        Files.writeString(messages, "message=old");
        final ReloadableResourceBundleMessageSource replacementSource =
            new ReloadableResourceBundleMessageSource();
        replacementSource.setBasename(
            temporaryDirectory.resolve("production-messages").toUri().toString());
        replacementSource.setCacheMillis(-1);
        assertEquals("old", replacementSource.getMessage("message", null, Locale.ROOT));
        Files.writeString(messages, "message=new");

        final MutableMessageApplication application = new MutableMessageApplication(new Object());
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(application, new Object());
        final GrailsContextReplacement replacement = changedSources -> {
            application.mainContext.set(new DefaultGrailsRuntimeTest.MessageContext(replacementSource));
            return RebuildOutcome.success(Duration.ZERO, "replacement active");
        };
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            runtime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, null, true, true)),
            replacement);

        final RebuildOutcome outcome = handler.rebuild(
            List.of(Path.of("grails-app/services/example/LateService.java")));

        assertTrue(outcome.success(), outcome::detail);
        assertFalse(DefaultGrailsRuntime.liveMessageRereadRequested());
        assertEquals("old", replacementSource.getMessage("message", null, Locale.ROOT));
    }

    @Test
    void downgradesAppliedWhenInPlaceRuntimeOperationDegrades() {
        final GrailsRuntime degradedRuntime = new SuccessfulRuntime() {
            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                return GrailsOperationResult.failed("metaclass unavailable");
            }
        };
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            degradedRuntime,
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, String.class, false, false)),
            replacement(RebuildOutcome.success(Duration.ZERO, "must not run")));

        final ContextReplacementOutcome replacement = handler.replace(List.of(Path.of(
            "grails-app/services/example/ExistingService.java")));
        final RebuildOutcome outcome = replacement.outcome();

        assertFalse(outcome.success());
        assertTrue(outcome.detail().contains("remove MetaClass"));
        assertTrue(replacement.recoveryRequired());
    }

    @Test
    void recoveredReplacementFailureLeavesEngineUsable() throws Exception {
        final Path sourceRoot = temporaryDirectory.resolve("src");
        final Path source = sourceRoot.resolve("example/Reloadable.java");
        final Path output = temporaryDirectory.resolve("classes");
        Files.createDirectories(source.getParent());
        writeSource(source, false);
        compile(source, output);
        final GrailsContextReplacement replacement = new GrailsContextReplacement() {
            @Override
            public RebuildOutcome replace(final List<Path> changedSources) {
                return RebuildOutcome.failure(Duration.ZERO, "candidate failed");
            }

            @Override
            public ContextReplacementOutcome replacePhase(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(replace(changedSources));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return RebuildOutcome.success(Duration.ZERO,
                    "candidate failed; rollback context recovered");
            }
        };
        final GrailsContextRebuildHandler handler = new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(), new SuccessfulRuntime(),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, null, true, true)), replacement);
        final EngineConfig config = new EngineConfig(
            List.of(sourceRoot), output, Duration.ofMillis(10), Duration.ofMillis(10), getClass().getClassLoader());

        try (ReloadEngine engine = new ReloadEngine(config, new ReloadListener() { }, handler)) {
            writeSource(source, true);

            final ReloadOutcome first = engine.reloadNow(List.of(source));
            final ReloadOutcome second = engine.reloadNow(List.of(source));

            assertEquals(ReloadTier.CONTEXT_REBUILD, first.tier());
            assertFalse(first.applied());
            assertTrue(first.detail().contains("rollback context recovered"), first::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, second.tier());
            assertFalse(second.applied());
        }
    }

    private static void writeSource(final Path source, final boolean structuralChange) throws Exception {
        Files.writeString(source, structuralChange
            ? "package example; public class Reloadable { public String message() { return \"two\"; }"
                + " public int added() { return 2; } }"
            : "package example; public class Reloadable { public String message() { return \"one\"; } }",
            StandardCharsets.UTF_8);
    }

    private static void writeAt(final Path path, final String contents, final long timestampMillis)
        throws Exception {
        Files.writeString(path, contents);
        Files.setLastModifiedTime(path, FileTime.fromMillis(timestampMillis));
    }

    private static void compile(final Path source, final Path output) throws Exception {
        Files.createDirectories(output);
        try (var fileManager = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(javax.tools.StandardLocation.CLASS_OUTPUT, List.of(output));
            final boolean compiled = ToolProvider.getSystemJavaCompiler().getTask(
                null, fileManager, null, List.of("--release", "21"), null,
                fileManager.getJavaFileObjectsFromPaths(List.of(source))).call();
            assertTrue(compiled, "fixture compilation failed");
        }
    }

    private static GrailsContextRebuildHandler handler(final RebuildOutcome outcome) {
        return new GrailsContextRebuildHandler(
            new GrailsRefreshSequencer(),
            new SuccessfulRuntime(),
            sources -> List.of(new GrailsRefreshSequencer.ChangedArtefact(
                sources.getFirst(), GrailsArtefactType.SERVICE, null, true, true)),
            replacement(outcome));
    }

    private static GrailsContextReplacement replacement(final RebuildOutcome outcome) {
        return new GrailsContextReplacement() {
            @Override
            public RebuildOutcome replace(final List<Path> changedSources) {
                return outcome;
            }
        };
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

    public static final class MutableMessageApplication {
        private final AtomicReference<Object> mainContext;

        private MutableMessageApplication(final Object mainContext) {
            this.mainContext = new AtomicReference<>(mainContext);
        }

        public Object getMainContext() {
            return mainContext.get();
        }
    }
}

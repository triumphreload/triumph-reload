package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import com.triumphinteractive.reload.engine.EvictionOutcome;
import com.triumphinteractive.reload.engine.PublishedContent;

class GrailsResourceEvictionHandlerTest {
    @Test
    void routesI18nOnlyToMessageSourceCache() {
        final AtomicInteger messageCalls = new AtomicInteger();
        final AtomicInteger templateCalls = new AtomicInteger();
        final GrailsRuntime runtime = new GrailsRuntime() {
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
            public GrailsOperationResult evictMessageSourceCache() {
                messageCalls.incrementAndGet();
                return GrailsOperationResult.completed();
            }

            @Override
            public GrailsOperationResult evictTemplateCaches() {
                templateCalls.incrementAndGet();
                return GrailsOperationResult.completed(3);
            }

            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                return GrailsOperationResult.completed();
            }
        };
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime, paths -> ResourcePublisher.PublishedResources.none());

        final EvictionOutcome outcome = handler.evict(
            java.util.List.of(Path.of("grails-app/i18n/messages.properties")));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(1, outcome.clearedCacheCount());
        assertEquals(1, messageCalls.get());
        assertEquals(0, templateCalls.get());
    }

    @Test
    void routesTierZeroToTemplateCacheEviction() {
        final AtomicInteger calls = new AtomicInteger();
        final GrailsRuntime runtime = runtime(() -> {
            calls.incrementAndGet();
            return GrailsOperationResult.completed();
        });

        final GrailsResourceEvictionHandler handler = handler(runtime);
        final EvictionOutcome outcome = handler.evict(
            java.util.List.of(Path.of("grails-app/views/book/show.gsp")));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals(1, outcome.clearedCacheCount());
        assertEquals(1, calls.get());
        assertEquals(outcome, handler.lastOutcome().orElseThrow());
    }

    @Test
    void reportsFailedTemplateCacheEviction() {
        final GrailsRuntime runtime = runtime(() -> GrailsOperationResult.failed("page cache unavailable"));

        final EvictionOutcome outcome = handler(runtime).evict(
            java.util.List.of(Path.of("grails-app/views/book/show.gsp")));

        assertFalse(outcome.success());
        assertTrue(outcome.detail().contains("page cache unavailable"));
    }

    @Test
    void reportsNoEvictionWhenTheActiveContextHasNoTemplateCaches() {
        final GrailsRuntime runtime = runtime(() -> GrailsOperationResult.completed(0));

        final EvictionOutcome outcome = handler(runtime).evict(
            java.util.List.of(Path.of("grails-app/i18n/messages.properties")));

        assertFalse(outcome.success());
        assertEquals(0, outcome.clearedCacheCount());
        assertTrue(outcome.detail().contains("no owning cache"));
    }

    @Test
    void reportsTerminalOutcomeWhenResourceRollbackFails() {
        final ResourcePublisher publisher = paths -> new ResourcePublisher.PublishedResources() {
            @Override
            public void commit() {
            }

            @Override
            public void rollback() throws IOException {
                throw new IOException("rollback unavailable");
            }
        };
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime(() -> GrailsOperationResult.failed("cache unavailable")), publisher);

        final EvictionOutcome outcome = handler.evict(
            java.util.List.of(Path.of("grails-app/views/book/show.gsp")));

        assertTrue(outcome.terminal());
        assertTrue(outcome.detail().contains("rollback unavailable"));
    }

    @Test
    void reconcilesEveryOwningCacheAfterMixedBatchRollback() {
        final AtomicInteger messageCalls = new AtomicInteger();
        final AtomicInteger templateCalls = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final GrailsRuntime runtime = mixedRuntime(
            messageCalls,
            templateCalls,
            call -> GrailsOperationResult.completed(),
            call -> call == 1 ? GrailsOperationResult.failed("initial template failure")
                : GrailsOperationResult.completed(3));
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime, paths -> publication(rollbacks));

        final EvictionOutcome outcome = handler.evict(List.of(
            Path.of("grails-app/i18n/messages.properties"),
            Path.of("grails-app/views/book/show.gsp")));

        assertFalse(outcome.success());
        assertFalse(outcome.terminal(), outcome::detail);
        assertEquals(1, rollbacks.get());
        assertEquals(2, messageCalls.get());
        assertEquals(2, templateCalls.get());
    }

    @Test
    void reportsTerminalWhenMixedBatchCacheReconciliationFails() {
        final AtomicInteger messageCalls = new AtomicInteger();
        final AtomicInteger templateCalls = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final GrailsRuntime runtime = mixedRuntime(
            messageCalls,
            templateCalls,
            call -> call == 1 ? GrailsOperationResult.completed()
                : GrailsOperationResult.failed("message reconciliation failed"),
            call -> GrailsOperationResult.failed("template cache failed"));
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime, paths -> publication(rollbacks));

        final EvictionOutcome outcome = handler.evict(List.of(
            Path.of("grails-app/i18n/messages.properties"),
            Path.of("grails-app/views/book/show.gsp")));

        assertFalse(outcome.success());
        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("message reconciliation failed"), outcome::detail);
        assertTrue(outcome.detail().contains("template cache failed"), outcome::detail);
        assertEquals(1, rollbacks.get());
        assertEquals(2, messageCalls.get());
        assertEquals(2, templateCalls.get());
    }

    @Test
    void linkageErrorInEvictionAndReconciliationIsTerminal() {
        final AtomicInteger messageCalls = new AtomicInteger();
        final AtomicInteger templateCalls = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final GrailsRuntime runtime = mixedRuntime(messageCalls, templateCalls,
            call -> { throw new NoClassDefFoundError("example/Messages" + call); },
            call -> { throw new NoClassDefFoundError("example/Templates" + call); });

        final EvictionOutcome outcome = new GrailsResourceEvictionHandler(runtime, paths -> publication(rollbacks))
            .evict(List.of(Path.of("grails-app/i18n/messages.properties"), Path.of("grails-app/views/book/show.gsp")));

        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("example/Messages1"), outcome::detail);
        assertTrue(outcome.detail().contains("message-source cache reconciliation failed: NoClassDefFoundError: "
            + "example/Messages2"), outcome::detail);
        assertTrue(outcome.detail().contains("template cache reconciliation failed: NoClassDefFoundError: "
            + "example/Templates1"), outcome::detail);
        assertEquals(1, rollbacks.get());
    }

    @Test
    void linkageErrorInResourceRollbackIsTerminalAfterReconciliation() {
        final AtomicInteger templateCalls = new AtomicInteger();
        final GrailsRuntime runtime = mixedRuntime(new AtomicInteger(), templateCalls,
            call -> GrailsOperationResult.completed(),
            call -> call == 1 ? GrailsOperationResult.failed("template cache failed") : GrailsOperationResult.completed());

        final EvictionOutcome outcome = new GrailsResourceEvictionHandler(runtime,
            paths -> failingRollback(new NoClassDefFoundError("example/Rollback")))
            .evict(List.of(Path.of("grails-app/views/book/show.gsp")));

        assertTrue(outcome.terminal(), outcome::detail);
        assertTrue(outcome.detail().contains("resource rollback failed: NoClassDefFoundError"), outcome::detail);
        assertEquals(2, templateCalls.get(), "the caches must still be reconciled");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"eviction", "rollback", "reconciliation"})
    void fatalErrorPropagatesFromEveryEvictionPhase(final String phase) {
        final OutOfMemoryError fatal = new OutOfMemoryError("simulated in " + phase);
        final AtomicInteger rollbacks = new AtomicInteger();
        final GrailsRuntime runtime = mixedRuntime(new AtomicInteger(), new AtomicInteger(),
            call -> GrailsOperationResult.completed(),
            call -> {
                if (phase.equals("eviction") || phase.equals("reconciliation") && call == 2) {
                    throw fatal;
                }
                throw new NoClassDefFoundError("example/Templates");
            });
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(runtime,
            paths -> phase.equals("rollback") ? failingRollback(fatal) : publication(rollbacks));

        assertSame(fatal, assertThrows(OutOfMemoryError.class,
            () -> handler.evict(List.of(Path.of("grails-app/views/book/show.gsp")))));
        assertEquals(phase.equals("rollback") ? 0 : 1, rollbacks.get(), "the rejected files must not stay published");
        assertTrue(handler.lastOutcome().isEmpty());
    }

    private static ResourcePublisher.PublishedResources failingRollback(final Error failure) {
        return new ResourcePublisher.PublishedResources() {
            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
                throw failure;
            }
        };
    }

    @Test
    void internalPublicationRestoreFailureIsTerminalWithoutFrameworkCall(
        @org.junit.jupiter.api.io.TempDir final Path temporaryDirectory
    ) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path outputRoot = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path changed = sourceRoot.resolve("views/changed.gsp");
        final Path unmapped = temporaryDirectory.resolve("views/unmapped.gsp");
        Files.createDirectories(changed.getParent());
        Files.createDirectories(unmapped.getParent());
        Files.writeString(changed, "changed");
        Files.writeString(outputRoot.resolve("changed.gsp"), "original");
        Files.writeString(unmapped, "unmapped");
        final AtomicInteger frameworkCalls = new AtomicInteger();
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(List.of(
            new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot)),
            (output, target, existed, bytes) -> { throw new IOException("restore failed"); });
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime(() -> { frameworkCalls.incrementAndGet(); return GrailsOperationResult.completed(); }), publisher);

        final EvictionOutcome outcome = handler.evict(java.util.List.of(changed, unmapped));

        assertTrue(outcome.terminal());
        assertTrue(outcome.detail().contains("No runtime resource output mapping"));
        assertTrue(outcome.detail().contains("restore failed"));
        assertEquals(0, frameworkCalls.get());
    }

    @Test
    void i18nSuccessIsReportedOnlyAfterTheNewMessageIsServed(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("i18n"));
        final Path outputRoot = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputRoot.resolve("messages.properties");
        Files.writeString(source, "sample.greeting=old");
        Files.writeString(output, "sample.greeting=old");
        final ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasename(outputRoot.resolve("messages").toUri().toString());
        messageSource.setCacheMillis(-1);
        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
        Files.writeString(source, "sample.greeting=new");
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new DefaultGrailsRuntimeTest.MessageApplication(
                new DefaultGrailsRuntimeTest.MessageContext(messageSource)),
            new Object(),
            Set.of(outputRoot));
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime,
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot))));

        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertTrue(outcome.success(), outcome::detail);
        assertEquals("new", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
        assertEquals("sample.greeting=new", Files.readString(output).trim());
    }

    @Test
    void failedI18nPublicationRollsBackOutputAndDoesNotReportSuccess(@TempDir final Path directory)
        throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("i18n"));
        final Path outputRoot = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("messages.properties");
        final Path output = outputRoot.resolve("messages.properties");
        Files.writeString(source, "sample.greeting=new");
        Files.writeString(output, "sample.greeting=old");
        final FailingOnceMessageSource messageSource = new FailingOnceMessageSource();
        messageSource.setBasename(outputRoot.resolve("messages").toUri().toString());
        messageSource.setCacheMillis(-1);
        final DefaultGrailsRuntime runtime = DefaultGrailsRuntime.forTesting(
            new DefaultGrailsRuntimeTest.MessageApplication(
                new DefaultGrailsRuntimeTest.MessageContext(messageSource)),
            new Object(),
            Set.of(outputRoot));
        assertTrue(runtime.enableLiveMessageReread().successful());
        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
        messageSource.failNextClear();
        final GrailsResourceEvictionHandler handler = new GrailsResourceEvictionHandler(
            runtime,
            new ResourceOutputPublisher(List.of(new ResourceOutputPublisher.Mapping(sourceRoot, outputRoot))));

        final EvictionOutcome outcome = handler.evict(List.of(source));

        assertFalse(outcome.success(), outcome::detail);
        assertFalse(outcome.terminal());
        assertEquals("sample.greeting=old", Files.readString(output).trim());
        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
    }

    private static GrailsRuntime runtime(final java.util.function.Supplier<GrailsOperationResult> eviction) {
        return new GrailsRuntime() {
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
                return eviction.get();
            }

            @Override
            public GrailsOperationResult evictMessageSourceCache() {
                return eviction.get();
            }

            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                return GrailsOperationResult.completed();
            }
        };
    }

    private static GrailsRuntime mixedRuntime(
        final AtomicInteger messageCalls,
        final AtomicInteger templateCalls,
        final java.util.function.IntFunction<GrailsOperationResult> messageResult,
        final java.util.function.IntFunction<GrailsOperationResult> templateResult
    ) {
        return new GrailsRuntime() {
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
                return templateResult.apply(templateCalls.incrementAndGet());
            }

            @Override
            public GrailsOperationResult evictMessageSourceCache() {
                return messageResult.apply(messageCalls.incrementAndGet());
            }

            @Override
            public GrailsOperationResult removeMetaClass(final Class<?> type) {
                return GrailsOperationResult.completed();
            }
        };
    }

    private static ResourcePublisher.PublishedResources publication(final AtomicInteger rollbacks) {
        return new ResourcePublisher.PublishedResources() {
            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
                rollbacks.incrementAndGet();
            }
        };
    }

    @Test
    void reportsTheBytesThatWerePublishedWhenTheSourceDisappearsMeanwhile(
        @TempDir final Path directory
    ) throws IOException {
        final Path root = Files.createDirectories(directory.resolve("grails-app/conf"));
        final Path output = directory.resolve("output");
        final Path source = Files.writeString(root.resolve("page.txt"), "short-lived");
        final ResourceOutputPublisher publisher = new ResourceOutputPublisher(
            List.of(new ResourceOutputPublisher.Mapping(root, output)));
        final AtomicReference<PublishedContent> published = new AtomicReference<>();
        final EvictionOutcome outcome = new GrailsResourceEvictionHandler(runtime(() -> GrailsOperationResult.completed(0)), paths -> {
            final ResourcePublisher.PublishedResources publication = publisher.publish(paths);
            Files.delete(source);
            return publication;
        }).evict(List.of(source), published::set);

        assertTrue(outcome.success(), outcome::detail);
        assertEquals("short-lived", Files.readString(output.resolve("page.txt")));
        assertEquals(PublishedContent.builder().written(source,
            "short-lived".getBytes(java.nio.charset.StandardCharsets.UTF_8)).build(), published.get());
    }

    private static GrailsResourceEvictionHandler handler(final GrailsRuntime runtime) {
        return new GrailsResourceEvictionHandler(runtime, paths -> ResourcePublisher.PublishedResources.none());
    }

    public static final class FailingOnceMessageSource extends ReloadableResourceBundleMessageSource {
        private boolean failNextClear;

        void failNextClear() {
            failNextClear = true;
        }

        @Override
        public void clearCache() {
            if (failNextClear) {
                failNextClear = false;
                throw new IllegalStateException("message cache unavailable");
            }
            super.clearCache();
        }
    }
}

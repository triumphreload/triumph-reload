package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.watch.WatchBatch;
import com.triumphinteractive.reload.watch.WatchEventKind;
import com.triumphinteractive.reload.watch.WatchedFile;

final class ReloadEngineWatcherLifecycleTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    Path temporaryDirectory;

    @Test
    void daemonWatcherKeepsOneNonDaemonOwnerThroughReplacementRollbackAndRecovery() throws Exception {
        final List<TransactionEvent> events = new ArrayList<>();
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                events.add(TransactionEvent.capture("replace"));
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                events.add(TransactionEvent.capture("recover"));
                return RebuildOutcome.success(Duration.ZERO, "previous context active");
            }
        };
        final TransactionalResourcePublisher publisher = ignored -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() {
                events.add(TransactionEvent.capture("publish"));
            }

            @Override
            public void commit() {
                events.add(TransactionEvent.capture("commit"));
            }

            @Override
            public void rollback() {
                events.add(TransactionEvent.capture("rollback"));
            }
        };
        final Path configuration = configurationFile("transaction");
        try (ReloadEngine engine = engine(configuration, handler, publisher)) {
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread watcher = daemonWatcher(() -> {
                try {
                    engine.handleWatchBatch(batch(configuration));
                } catch (final Throwable thrown) {
                    failure.set(thrown);
                }
            });

            watcher.start();
            watcher.join(TIMEOUT.toMillis());

            assertFalse(watcher.isAlive(), "watcher entry did not return after recovery");
            assertNull(failure.get());
            assertEquals(List.of("publish", "replace", "rollback", "recover"),
                events.stream().map(TransactionEvent::phase).toList());
            assertTrue(events.stream().noneMatch(TransactionEvent::daemon),
                "the complete watcher transaction must retain a non-daemon owner");
            assertEquals(1L, events.stream().map(TransactionEvent::thread).distinct().count(),
                "publication, replacement, rollback, and recovery must share one transaction owner");
        }
    }

    @Test
    void daemonWatcherPreservesTerminalTransactionErrors() throws Exception {
        final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
            @Override
            public ContextReplacementOutcome replace(final List<Path> changedSources) {
                return ContextReplacementOutcome.recoveryRequired(
                    RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
            }

            @Override
            public RebuildOutcome recover(final List<Path> changedSources) {
                return RebuildOutcome.success(Duration.ZERO, "unexpected recovery");
            }
        };
        final TransactionalResourcePublisher publisher = ignored -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() {
            }

            @Override
            public void commit() {
            }

            @Override
            public void rollback() throws IOException {
                throw new IOException("injected rollback failure");
            }
        };
        final Path configuration = configurationFile("terminal-error");
        try (ReloadEngine engine = engine(configuration, handler, publisher)) {
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread watcher = daemonWatcher(() -> {
                try {
                    engine.handleWatchBatch(batch(configuration));
                } catch (final Throwable thrown) {
                    failure.set(thrown);
                }
            });

            watcher.start();
            watcher.join(TIMEOUT.toMillis());

            assertFalse(watcher.isAlive());
            assertTrue(failure.get() instanceof ReloadEngine.UnrecoverableOutputException,
                () -> "terminal action error was replaced by " + failure.get());
            assertTrue(failure.get().getMessage().contains("Resource-output rollback failed"));
        }
    }

    @Test
    void interruptedDaemonWatcherWaitsForSuccessfulMutationAndRestoresInterruptStatus() throws Exception {
        final CountDownLatch replacementStarted = new CountDownLatch(1);
        final CountDownLatch allowReplacement = new CountDownLatch(1);
        final AtomicBoolean mutationInterrupted = new AtomicBoolean();
        final AtomicBoolean callerInterruptedAtReturn = new AtomicBoolean();
        final ContextRebuildHandler handler = changedSources -> {
            replacementStarted.countDown();
            try {
                allowReplacement.await();
            } catch (final InterruptedException exception) {
                mutationInterrupted.set(true);
                awaitUninterruptibly(allowReplacement);
            }
            return RebuildOutcome.success(Duration.ZERO, "replacement active");
        };
        final Path configuration = configurationFile("interrupt");
        try (ReloadEngine engine = engine(configuration, handler, noOpPublisher())) {
            final Thread watcher = daemonWatcher(() -> {
                engine.handleWatchBatch(batch(configuration));
                callerInterruptedAtReturn.set(Thread.currentThread().isInterrupted());
            });

            watcher.start();
            assertTrue(replacementStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            watcher.interrupt();
            Thread.sleep(100);
            assertTrue(watcher.isAlive(), "interruption must not return while the reload mutation is active");
            allowReplacement.countDown();
            watcher.join(TIMEOUT.toMillis());

            assertFalse(watcher.isAlive(), "watcher entry did not return after the mutation completed");
            assertFalse(mutationInterrupted.get(), "waiter interruption must not interrupt the transaction owner");
            assertTrue(callerInterruptedAtReturn.get(), "waiter interrupt status must be restored after completion");
        } finally {
            allowReplacement.countDown();
        }
    }

    @Test
    void watcherHandoffBeforeReloadLockAllowsSynchronousReentrantReload() throws Exception {
        final AtomicReference<ReloadEngine> engineReference = new AtomicReference<>();
        final Path configuration = configurationFile("reentrant");
        final Path buildInput = temporaryDirectory.resolve("build.gradle");
        Files.writeString(buildInput, "plugins {}", StandardCharsets.UTF_8);
        final ContextRebuildHandler handler = changedSources -> {
            assertEquals(ReloadTier.JVM_RESTART, engineReference.get().reloadNow(List.of(buildInput)).tier());
            return RebuildOutcome.success(Duration.ZERO, "replacement active");
        };
        try (ReloadEngine engine = engine(configuration, handler, noOpPublisher())) {
            engineReference.set(engine);
            final Thread watcher = daemonWatcher(() -> engine.handleWatchBatch(batch(configuration)));

            watcher.start();
            watcher.join(TIMEOUT.toMillis());

            assertFalse(watcher.isAlive(), "reentrant reload deadlocked against the watcher transaction lock");
        }
    }

    @Test
    void nonDaemonWatcherEntryKeepsTheCallingThread() throws Exception {
        final AtomicReference<Thread> actionThread = new AtomicReference<>();
        final ContextRebuildHandler handler = changedSources -> {
            actionThread.set(Thread.currentThread());
            return RebuildOutcome.success(Duration.ZERO, "replacement active");
        };
        final Path configuration = configurationFile("inline");
        try (ReloadEngine engine = engine(configuration, handler, noOpPublisher())) {
            final Thread caller = Thread.currentThread();

            engine.handleWatchBatch(batch(configuration));

            assertFalse(caller.isDaemon());
            assertSame(caller, actionThread.get(), "non-daemon callers must retain synchronous inline execution");
        }
    }

    @Test
    void forkedJvmSurvivesDaemonTriggeredRollbackUntilRecoveryCompletes() throws Exception {
        final Path marker = temporaryDirectory.resolve("forked-recovery.log");
        final Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        final Process process = new ProcessBuilder(
            java.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            ForkedJvmRecoveryProbe.class.getName(),
            marker.toString(),
            temporaryDirectory.resolve("forked").toString())
            .redirectErrorStream(true)
            .start();

        final boolean exited = process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        }
        final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertTrue(exited, () -> "forked JVM did not terminate: " + output);
        assertEquals(0, process.exitValue(), () -> "forked JVM failed: " + output);
        assertEquals(List.of("replace daemon=false", "rollback daemon=false", "recover daemon=false"),
            Files.readAllLines(marker, StandardCharsets.UTF_8));
    }

    @Test
    void reloadsFilesWithAdditionalWatchedExtensions() throws Exception {
        final Path root = Files.createDirectories(temporaryDirectory.resolve("additional"));
        final Path ignored = Files.writeString(root.resolve("data.csv"), "before");
        final Path json = Files.writeString(root.resolve("data.json"), "{}");
        final Path text = Files.writeString(root.resolve("notes.txt"), "before");
        final Path sql = root.resolve("schema.sql");
        final java.util.concurrent.BlockingQueue<List<Path>> rebuilds = new java.util.concurrent.LinkedBlockingQueue<>();
        final ContextRebuildHandler handler = changedSources -> {
            rebuilds.add(changedSources);
            return RebuildOutcome.success(Duration.ZERO, "rebuilt");
        };
        final String property = com.triumphinteractive.reload.watch.WatcherConfig.ADDITIONAL_EXTENSIONS;
        final String previous = System.getProperty(property);
        System.setProperty(property, "json,.SQL,txt");
        try (ReloadEngine engine = engine(root.resolve("application.yml"), handler, noOpPublisher())) {
            // The engine keeps the extensions that it was created with.
            System.clearProperty(property);
            engine.start();
            Files.writeString(ignored, "after");
            for (final Path changed : List.of(json, sql, text)) {
                Files.writeString(changed, "after");
                assertEquals(Set.of(changed), awaitRebuild(rebuilds, Set.of(changed)));
            }

            // A rescan covers the same files as watching does.
            engine.handleWatchBatch(new WatchBatch(
                List.of(new WatchedFile(root, WatchEventKind.MODIFIED, Instant.now())), Instant.now()));
            assertEquals(Set.of(json, sql, text), awaitRebuild(rebuilds, Set.of(json, sql, text)));
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    /** Skips repeated events for earlier writes and returns the first rebuild that covers all expected files. */
    private static Set<Path> awaitRebuild(
        final java.util.concurrent.BlockingQueue<List<Path>> rebuilds, final Set<Path> expected
    ) throws InterruptedException {
        final long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            final List<Path> rebuilt = rebuilds.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertTrue(rebuilt != null, () -> "no rebuild for " + expected);
            if (rebuilt.containsAll(expected)) {
                return Set.copyOf(rebuilt);
            }
        }
    }

    private Path configurationFile(final String directory) throws IOException {
        final Path configuration = temporaryDirectory.resolve(directory).resolve("application.yml");
        Files.createDirectories(configuration.getParent());
        Files.writeString(configuration, "value: one", StandardCharsets.UTF_8);
        return configuration;
    }

    private static ReloadEngine engine(
        final Path configuration,
        final ContextRebuildHandler handler,
        final TransactionalResourcePublisher publisher
    ) {
        final Path root = configuration.getParent();
        final EngineConfig config = new EngineConfig(
            List.of(root), root.resolve("classes"), Duration.ofMillis(10), Duration.ofMillis(10),
            ReloadEngineWatcherLifecycleTest.class.getClassLoader());
        return new ReloadEngine(
            config,
            new ReloadListener() { },
            Optional.of(handler),
            Optional.empty(),
            Optional.empty(),
            Optional.of(publisher),
            () -> false,
            replacements -> RedefinitionResult.success(replacements.size(), Duration.ZERO),
            (name, loader) -> Optional.empty(),
            ReloadEngine.defaultFileOperations());
    }

    private static TransactionalResourcePublisher noOpPublisher() {
        return ignored -> new TransactionalResourcePublisher.Publication() {
            @Override
            public void publish() {
            }

            @Override
            public void commit() {
            }

            @Override
            public void rollback() {
            }
        };
    }

    private static WatchBatch batch(final Path changedPath) {
        final Instant detectedAt = Instant.now();
        return new WatchBatch(
            List.of(new WatchedFile(changedPath, WatchEventKind.MODIFIED, detectedAt)), detectedAt);
    }

    private static Thread daemonWatcher(final Runnable action) {
        return Thread.ofPlatform().daemon(true).name("test-source-watcher").unstarted(action);
    }

    private static void awaitUninterruptibly(final CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (final InterruptedException exception) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record TransactionEvent(String phase, Thread thread, boolean daemon) {
        private static TransactionEvent capture(final String phase) {
            return new TransactionEvent(phase, Thread.currentThread(), Thread.currentThread().isDaemon());
        }
    }

    public static final class ForkedJvmRecoveryProbe {
        private ForkedJvmRecoveryProbe() {
        }

        public static void main(final String[] arguments) throws Exception {
            final Path marker = Path.of(arguments[0]);
            final Path root = Path.of(arguments[1]);
            final Path configuration = root.resolve("application.yml");
            Files.createDirectories(root);
            Files.writeString(configuration, "value: one", StandardCharsets.UTF_8);
            final CountDownLatch replacementStarted = new CountDownLatch(1);
            final TransactionalContextRebuildHandler handler = new TransactionalContextRebuildHandler() {
                @Override
                public ContextReplacementOutcome replace(final List<Path> changedSources) {
                    append(marker, "replace daemon=" + Thread.currentThread().isDaemon());
                    replacementStarted.countDown();
                    return ContextReplacementOutcome.recoveryRequired(
                        RebuildOutcome.failure(Duration.ZERO, "replacement failed"));
                }

                @Override
                public RebuildOutcome recover(final List<Path> changedSources) {
                    append(marker, "recover daemon=" + Thread.currentThread().isDaemon());
                    return RebuildOutcome.success(Duration.ZERO, "previous context active");
                }
            };
            final TransactionalResourcePublisher publisher = ignored -> new TransactionalResourcePublisher.Publication() {
                @Override
                public void publish() {
                }

                @Override
                public void commit() {
                }

                @Override
                public void rollback() {
                    try {
                        Thread.sleep(750);
                    } catch (final InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("rollback interrupted", exception);
                    }
                    append(marker, "rollback daemon=" + Thread.currentThread().isDaemon());
                }
            };
            final ReloadEngine engine = engine(configuration, handler, publisher);
            daemonWatcher(() -> engine.handleWatchBatch(batch(configuration))).start();
            if (!replacementStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("replacement did not start");
            }
        }

        private static void append(final Path marker, final String value) {
            try {
                Files.writeString(marker, value + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (final IOException exception) {
                throw new IllegalStateException("cannot write probe marker", exception);
            }
        }
    }
}

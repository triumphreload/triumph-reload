package com.triumphinteractive.reload.watch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.Watchable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SourceWatcherTest {
    private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    Path temporaryDirectory;

    @Test
    void directLanguageRootsKeepBuildOutputNamedPackages() {
        for (final String language : List.of("java", "groovy", "resources", "webapp")) {
            final Path root = temporaryDirectory.resolve("app/src").resolve(language);
            for (final String output : List.of("build", "out", "target")) {
                assertFalse(SourceWatcher.isExcludedUnderRoot(root, root.resolve("com/acme").resolve(output),
                    outputExcludingConfig()), language + "/" + output);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/kotlin", "src/main/kotlin", "src/test/kotlin"})
    void kotlinRootsKeepBuildOutputNamedPackages(final String sourceRoot) {
        final Path root = temporaryDirectory.resolve("app").resolve(sourceRoot);
        for (final String output : List.of("build", "out", "target")) {
            assertFalse(SourceWatcher.isExcludedUnderRoot(root, root.resolve("com/acme").resolve(output),
                outputExcludingConfig()), sourceRoot + "/" + output);
        }
    }

    @Test
    void checkoutUnderSrcStillExcludesBuildOutAndTarget() throws Exception {
        final Path project = Files.createDirectories(temporaryDirectory.resolve("src/checkout/app"));
        final WatcherConfig config = outputExcludingConfig();
        for (final String output : List.of("build", "out", "target")) {
            final Path excluded = Files.createDirectories(project.resolve(output));
            assertTrue(SourceWatcher.isExcludedUnderRoot(project, excluded, config), output);
        }
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        try (SourceWatcher watcher = new SourceWatcher(Set.of(project), config, batches::add)) {
            watcher.start();
            for (final String output : List.of("build", "out", "target")) {
                Files.writeString(project.resolve(output).resolve("Ignored.java"), "class Ignored {}");
            }
            assertNoBatches(batches);
            final Path included = project.resolve("Included.java");
            Files.writeString(included, "class Included {}");
            await(() -> containsChange(batches, included, WatchEventKind.CREATED));
        }
    }

    @Test
    void customSourceSetRootsKeepBuildNamedPackages() {
        final WatcherConfig config = outputExcludingConfig();
        for (final String root : List.of("app/src/generated/java", "app/src/support/java", "app/src/generated/resources")) {
            final Path sourceRoot = temporaryDirectory.resolve(root);
            for (final String output : List.of("build", "out", "target")) {
                assertFalse(SourceWatcher.isExcludedUnderRoot(sourceRoot, sourceRoot.resolve("com/acme").resolve(output), config),
                    root + " " + output);
            }
        }
    }

    @Test
    void sharedExclusionRuleKeepsBuildNamedFoldersInsideSourceTrees() {
        final WatcherConfig config = WatcherConfig.defaults();
        final Path resources = temporaryDirectory.resolve("app/src/main/resources");
        assertFalse(SourceWatcher.isExcludedUnderRoot(resources, resources.resolve("static/build"), config));
        final Path tests = temporaryDirectory.resolve("app/src/test/java");
        assertFalse(SourceWatcher.isExcludedUnderRoot(tests, tests.resolve("com/acme/target"), config));
        final Path project = temporaryDirectory.resolve("app");
        assertTrue(SourceWatcher.isExcludedUnderRoot(project, project.resolve("build/classes"), config));
        assertFalse(SourceWatcher.isExcludedUnderRoot(project, project.resolve("src/main/java/com/acme/build"), config));
    }

    @Test
    void reportsCreatedFiles() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path source = temporaryDirectory.resolve("Created.java");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.writeString(source, "class Created {}", StandardOpenOption.CREATE_NEW);

            await(() -> containsChange(batches, source, WatchEventKind.CREATED));
        }
    }

    @Test
    void reportsModifiedFiles() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path source = Files.writeString(temporaryDirectory.resolve("Modified.java"), "class Modified {}");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.writeString(source, "class Modified { int value; }", StandardOpenOption.TRUNCATE_EXISTING);

            await(() -> containsChange(batches, source, WatchEventKind.MODIFIED));
        }
    }

    @Test
    void reportsDeletedFiles() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path source = Files.writeString(temporaryDirectory.resolve("Deleted.java"), "class Deleted {}");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.delete(source);

            await(() -> containsChange(batches, source, WatchEventKind.DELETED));
        }
    }

    @Test
    void reportsTheFinalStateWhenAFileIsDeletedAndRecreatedDuringTheQuietPeriod() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path source = Files.writeString(temporaryDirectory.resolve("Atomic.java"), "class Atomic {}");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.delete(source);
            Files.writeString(source, "class Atomic { int value; }", StandardOpenOption.CREATE_NEW);

            await(() -> containsPath(batches, source));
            assertFalse(containsChange(batches, source, WatchEventKind.DELETED));
            assertTrue(
                containsChange(batches, source, WatchEventKind.CREATED)
                    || containsChange(batches, source, WatchEventKind.MODIFIED)
            );
        }
    }

    @Test
    void coalescesRapidWritesToOneBatchEntry() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path source = Files.writeString(temporaryDirectory.resolve("Coalesced.java"), "class Coalesced {}");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            for (int index = 0; index < 10; index++) {
                Files.writeString(source, "class Coalesced { int value = " + index + "; }", StandardOpenOption.TRUNCATE_EXISTING);
            }

            await(() -> !batches.isEmpty());
            assertEquals(1, batches.getFirst().files().stream().filter(file -> file.path().equals(normalize(source))).count());
        }
    }

    @Test
    void ignoresExcludedDirectoriesWithoutCaseSensitivity() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path excludedDirectory = Files.createDirectory(temporaryDirectory.resolve("Build"));

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.writeString(excludedDirectory.resolve("Ignored.java"), "class Ignored {}");

            assertNoBatches(batches);
        }
    }

    @Test
    void reportsIncludedFilesAlreadyPresentWhenCreatedDirectoryIsRegistered() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path stagingDirectory = Files.createTempDirectory("triumph-reload-watch-");
        final Path nestedDirectory = Files.createDirectories(stagingDirectory.resolve("created/nested"));
        Files.writeString(nestedDirectory.resolve("Present.java"), "class Present {}");
        final Path excluded = Files.createDirectories(stagingDirectory.resolve("created/Build"))
            .resolve("Ignored.java");
        Files.writeString(excluded, "class Ignored {}");
        final Path createdDirectory = temporaryDirectory.resolve("created");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.move(stagingDirectory.resolve("created"), createdDirectory);

            final Path movedSource = createdDirectory.resolve("nested/Present.java");
            final Path movedExcluded = createdDirectory.resolve("Build/Ignored.java");
            await(() -> containsChange(batches, movedSource, WatchEventKind.CREATED));
            assertFalse(containsPath(batches, movedExcluded));
        } finally {
            deleteRecursively(stagingDirectory);
        }
    }

    @Test
    void emitsAFullRebuildWhenAPopulatedWatchedDirectoryIsDeleted() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path watchedDirectory = Files.createDirectories(temporaryDirectory.resolve("watched/nested"));
        Files.writeString(watchedDirectory.resolve("Moved.java"), "class Moved {}");

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            deleteRecursively(temporaryDirectory.resolve("watched"));

            await(() -> containsPath(batches, temporaryDirectory));
        }
    }

    @Test
    void emitsAFullRebuildWhenTheConfiguredRootIsDeleted() throws Exception {
        final Path parent = temporaryDirectory.getParent();
        final Path root = Files.createTempDirectory(parent, "triumph-reload-watch-root-");
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();

        try (SourceWatcher watcher = new SourceWatcher(Set.of(root), testConfig(), batches::add)) {
            watcher.start();
            deleteRecursively(root);

            await(() -> containsPath(batches, root));
            await(() -> !watcher.isRunning());

            Files.createDirectory(root);
            watcher.start();
            final Path recreated = root.resolve("Recreated.java");
            Files.writeString(recreated, "class Recreated {}");
            await(() -> containsChange(batches, recreated, WatchEventKind.CREATED));
        }
    }

    @Test
    void pollsRemainingQuietTimeAndCoalescesWhileEventsArePending() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final List<Long> timeouts = new CopyOnWriteArrayList<>();
        final AtomicLong now = new AtomicLong(1_000_000_000L);
        final AtomicInteger polls = new AtomicInteger();
        final Path source = Files.writeString(temporaryDirectory.resolve("Debounce.java"), "class Debounce {}");
        final long pollNanos = Duration.ofMillis(300).toNanos();
        final long quietNanos = Duration.ofMillis(250).toNanos();
        final WatcherConfig config = new WatcherConfig(
            Duration.ofMillis(300),
            Duration.ofMillis(250),
            Set.of("java"),
            Set.of("build"),
            100
        );

        try (SourceWatcher watcher = new SourceWatcher(
            Set.of(temporaryDirectory),
            config,
            batches::add,
            now::get,
            (service, timeoutNanos) -> {
                timeouts.add(timeoutNanos);
                final int poll = polls.incrementAndGet();
                if (poll == 1 || poll == 2) {
                    return scriptedKey(
                        temporaryDirectory,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        Path.of("Debounce.java")
                    );
                }
                now.addAndGet(quietNanos);
                return null;
            },
            null
        )) {
            watcher.start();
            await(() -> !batches.isEmpty());
            watcher.requestStop();
        }

        assertEquals(pollNanos, timeouts.get(0));
        assertEquals(quietNanos, timeouts.get(1));
        assertEquals(quietNanos, timeouts.get(2));
        assertEquals(1, batches.getFirst().files().stream().filter(file -> file.path().equals(normalize(source))).count());
    }

    @Test
    void resourceThenClassThirtyMillisecondsLaterStaysInOneBatch() throws Exception {
        final long classQuiet = Duration.ofMillis(250).toNanos();
        final long classDelay = Duration.ofMillis(30).toNanos();
        Files.createDirectories(temporaryDirectory.resolve("grails-app/i18n"));
        Files.writeString(temporaryDirectory.resolve("grails-app/i18n/messages.properties"),
            "sample.greeting=scale-v1");
        Files.writeString(temporaryDirectory.resolve("CustomerController.groovy"), "class CustomerController {}");
        final QuietCapture capture = scriptQuiet(
            temporaryDirectory,
            (poll, now, timeoutNanos) -> {
                if (poll == 1) {
                    return scriptedKey(
                        temporaryDirectory,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        Path.of("grails-app/i18n/messages.properties"));
                }
                if (poll == 2 && timeoutNanos >= classDelay) {
                    now.addAndGet(classDelay);
                    return scriptedKey(
                        temporaryDirectory,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        Path.of("CustomerController.groovy"));
                }
                now.addAndGet(timeoutNanos);
                return null;
            });

        assertEquals(classQuiet, capture.timeouts.get(1));
        assertEquals(1, capture.batches.size());
        assertEquals(2, capture.batches.getFirst().files().size());
    }

    @Test
    void i18nCheckoutAncestorDoesNotShortenAnUnrelatedPropertiesBatch() throws Exception {
        final long classQuiet = Duration.ofMillis(250).toNanos();
        final Path projectRoot = Files.createDirectories(temporaryDirectory.resolve("i18n/project"));
        Files.createDirectories(projectRoot.resolve("config"));
        Files.writeString(projectRoot.resolve("config/application.properties"), "sample.setting=true");
        final QuietCapture capture = scriptQuiet(
            projectRoot,
            (poll, now, timeoutNanos) -> {
                if (poll == 1) {
                    return scriptedKey(
                        projectRoot,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        Path.of("config/application.properties"));
                }
                now.addAndGet(timeoutNanos);
                return null;
            });

        assertEquals(classQuiet, capture.timeouts.get(1));
        assertEquals(1, capture.batches.size());
    }

    @Test
    void registrationFailureOnTheFirstEventStillDeliversRootMarkers() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final List<Long> timeouts = new CopyOnWriteArrayList<>();
        final AtomicLong now = new AtomicLong(5_000_000_000L);
        final AtomicInteger polls = new AtomicInteger();
        Files.createDirectory(temporaryDirectory.resolve("fresh"));
        final long pollNanos = Duration.ofMillis(300).toNanos();
        final long quietNanos = Duration.ofMillis(250).toNanos();
        final WatcherConfig config = new WatcherConfig(
            Duration.ofMillis(300),
            Duration.ofMillis(250),
            Set.of("java"),
            Set.of("build"),
            100
        );

        try (SourceWatcher watcher = new SourceWatcher(
            Set.of(temporaryDirectory),
            config,
            batches::add,
            now::get,
            (service, timeoutNanos) -> {
                timeouts.add(timeoutNanos);
                if (polls.incrementAndGet() == 1) {
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_CREATE, Path.of("fresh"));
                }
                now.addAndGet(quietNanos);
                return null;
            },
            (service, directory) -> {
                throw new IOException("injected registration failure");
            }
        )) {
            watcher.start();
            await(() -> containsPath(batches, temporaryDirectory));
            watcher.requestStop();
        }

        assertEquals(pollNanos, timeouts.get(0));
        assertEquals(quietNanos, timeouts.get(1), "root markers must become eligible on the failed registration itself");
        assertTrue(containsPath(batches, temporaryDirectory));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stable", "empty", "deleted", "mixed", "changed", "ordinary"})
    void fastResourcesRequireAQuietSingleNonemptyStableFile(final String scenario) throws Exception {
        final Path name = Path.of("message.properties");
        final Path file = temporaryDirectory.resolve(name);
        Files.writeString(file, scenario.equals("empty") ? "" : "original");
        final AtomicLong clock = new AtomicLong();
        final AtomicInteger polls = new AtomicInteger();
        final AtomicLong delivered = new AtomicLong(-1L);
        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), WatcherConfig.defaults(),
            batch -> delivered.compareAndSet(-1L, clock.get()), clock::get, (service, timeout) -> {
                final int poll = polls.incrementAndGet();
                if (poll == 1) {
                    return scriptedKey(temporaryDirectory, scenario.equals("deleted")
                        ? StandardWatchEventKinds.ENTRY_DELETE : StandardWatchEventKinds.ENTRY_MODIFY, name);
                }
                if (poll == 2 && scenario.equals("mixed")) {
                    clock.addAndGet(1_000_000L);
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, Path.of("Other.java"));
                }
                if (poll == 2 && scenario.equals("changed")) {
                    try {
                        Files.writeString(file, "still changing");
                    } catch (IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                }
                if (poll > 3) {
                    return service.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                clock.addAndGet(timeout);
                return null;
            }, null, path -> !scenario.equals("ordinary") && path.equals(file))) {
            watcher.start();
            await(() -> delivered.get() >= 0L);
        }
        assertEquals(scenario.equals("stable") ? 15_000_000L : scenario.equals("mixed") ? 76_000_000L : 75_000_000L,
            delivered.get());
    }

    @Test
    void speculativeHintFiresAtFifteenMillisWhilePreservingFullQuietPeriodAndCoalescing() throws Exception {
        final Path first = temporaryDirectory.resolve("CustomerController.groovy");
        final Path second = temporaryDirectory.resolve("CustomerService.groovy");
        Files.writeString(first, "class CustomerController {}");
        Files.writeString(second, "class CustomerService {}");

        // 1. Single stable code file: hint fires at 15 ms, batch still delivers at 75 ms.
        final AtomicLong clock1 = new AtomicLong();
        final AtomicInteger polls1 = new AtomicInteger();
        final AtomicLong hintAt1 = new AtomicLong(-1L);
        final AtomicInteger hintCount1 = new AtomicInteger();
        final AtomicLong delivered1 = new AtomicLong(-1L);
        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), WatcherConfig.defaults(),
            batch -> delivered1.compareAndSet(-1L, clock1.get()), clock1::get, (service, timeout) -> {
                final int poll = polls1.incrementAndGet();
                if (poll == 1) {
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, first.getFileName());
                }
                if (poll > 4) {
                    return service.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                clock1.addAndGet(timeout);
                return null;
            }, null, ignored -> false, path -> {
                if (path.equals(first)) {
                    hintCount1.incrementAndGet();
                    hintAt1.compareAndSet(-1L, clock1.get());
                }
            })) {
            watcher.start();
            await(() -> delivered1.get() >= 0L);
        }
        assertEquals(1, hintCount1.get());
        assertEquals(15_000_000L, hintAt1.get());
        assertEquals(75_000_000L, delivered1.get());

        // 2. Second file arrives at 20 ms (after 15 ms hint): both coalesce into one batch at 95 ms.
        final AtomicLong clock2 = new AtomicLong();
        final AtomicInteger polls2 = new AtomicInteger();
        final List<WatchBatch> batches2 = new CopyOnWriteArrayList<>();
        final AtomicLong delivered2 = new AtomicLong(-1L);
        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), WatcherConfig.defaults(),
            batch -> {
                batches2.add(batch);
                delivered2.compareAndSet(-1L, clock2.get());
            }, clock2::get, (service, timeout) -> {
                final int poll = polls2.incrementAndGet();
                if (poll == 1) {
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, first.getFileName());
                }
                if (poll == 2) {
                    clock2.addAndGet(timeout); // advances to 15 ms -> fires hint
                    return null;
                }
                if (poll == 3) {
                    clock2.addAndGet(5_000_000L); // 20 ms -> second file arrives
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, second.getFileName());
                }
                if (poll > 5) {
                    return service.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                clock2.addAndGet(timeout);
                return null;
            }, null, ignored -> false, path -> { })) {
            watcher.start();
            await(() -> delivered2.get() >= 0L);
        }
        assertEquals(1, batches2.size());
        assertEquals(2, batches2.getFirst().files().size());
        assertEquals(95_000_000L, delivered2.get());

        // 3. Repeated modifications to the same file before delivery fire at most one hint per batch.
        final AtomicLong clock3 = new AtomicLong();
        final AtomicInteger polls3 = new AtomicInteger();
        final AtomicInteger hintCount3 = new AtomicInteger();
        final AtomicLong delivered3 = new AtomicLong(-1L);
        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), WatcherConfig.defaults(),
            batch -> delivered3.compareAndSet(-1L, clock3.get()), clock3::get, (service, timeout) -> {
                final int poll = polls3.incrementAndGet();
                if (poll == 1) {
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, first.getFileName());
                }
                if (poll == 2) {
                    clock3.addAndGet(timeout); // 15 ms -> fires first hint
                    return null;
                }
                if (poll == 3) {
                    clock3.addAndGet(5_000_000L); // 20 ms -> second edit to same file
                    return scriptedKey(temporaryDirectory, StandardWatchEventKinds.ENTRY_MODIFY, first.getFileName());
                }
                if (poll > 6) {
                    return service.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                clock3.addAndGet(timeout);
                return null;
            }, null, ignored -> false, path -> hintCount3.incrementAndGet())) {
            watcher.start();
            await(() -> delivered3.get() >= 0L);
        }
        assertEquals(1, hintCount3.get());
        assertEquals(95_000_000L, delivered3.get());
    }

    @Test
    void quietPollTimeoutUsesTheRemainingQuietTimeAndNeverDropsBelowOneMillisecond() {
        final long pollNanos = Duration.ofMillis(300).toNanos();
        final long quietNanos = Duration.ofMillis(250).toNanos();
        final long oneMillis = Duration.ofMillis(1).toNanos();

        assertEquals(pollNanos, SourceWatcher.pollTimeoutNanos(pollNanos, quietNanos, null, 0L));
        assertEquals(quietNanos, SourceWatcher.pollTimeoutNanos(pollNanos, quietNanos, 1_000L, 1_000L));
        assertEquals(pollNanos, SourceWatcher.pollTimeoutNanos(pollNanos, Duration.ofMillis(400).toNanos(), 0L, 0L));
        assertEquals(oneMillis, SourceWatcher.pollTimeoutNanos(pollNanos, quietNanos, 0L, quietNanos));
        assertEquals(oneMillis, SourceWatcher.pollTimeoutNanos(pollNanos, quietNanos, 0L, quietNanos - 500L));
    }

    @Test
    void reportsPackageNamedBuildOutAndTargetUnderASourceRoot() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("src/main/java"));
        final Path buildPackage = sourceRoot.resolve("com/acme/build/Included.java");
        final Path outPackage = sourceRoot.resolve("com/acme/out/Included.java");
        final Path targetPackage = sourceRoot.resolve("com/acme/target/Included.java");
        Files.createDirectories(buildPackage.getParent());
        Files.createDirectories(outPackage.getParent());
        Files.createDirectories(targetPackage.getParent());

        try (SourceWatcher watcher = new SourceWatcher(Set.of(sourceRoot), outputExcludingConfig(), batches::add)) {
            watcher.start();
            Files.writeString(buildPackage, "package com.acme.build; class Included {}");
            Files.writeString(outPackage, "package com.acme.out; class Included {}");
            Files.writeString(targetPackage, "package com.acme.target; class Included {}");

            await(() -> containsChange(batches, buildPackage, WatchEventKind.CREATED)
                && containsChange(batches, outPackage, WatchEventKind.CREATED)
                && containsChange(batches, targetPackage, WatchEventKind.CREATED));
        }
    }

    @Test
    void ignoresBuildOutputButReportsABuildPackageUnderTheProjectRoot() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path included = temporaryDirectory.resolve("src/main/java/com/acme/build/Included.java");
        final Path buildOutput = temporaryDirectory.resolve("build/Ignored.java");
        final Path moduleOutput = temporaryDirectory.resolve("module/build/Ignored.java");
        final Path outOutput = temporaryDirectory.resolve("out/Ignored.java");
        final Path targetOutput = temporaryDirectory.resolve("target/Ignored.java");
        Files.createDirectories(included.getParent());
        Files.createDirectories(buildOutput.getParent());
        Files.createDirectories(moduleOutput.getParent());
        Files.createDirectories(outOutput.getParent());
        Files.createDirectories(targetOutput.getParent());

        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), outputExcludingConfig(), batches::add)) {
            watcher.start();
            Files.writeString(buildOutput, "class Ignored {}");
            Files.writeString(moduleOutput, "class Ignored {}");
            Files.writeString(outOutput, "class Ignored {}");
            Files.writeString(targetOutput, "class Ignored {}");
            Files.writeString(included, "package com.acme.build; class Included {}");

            await(() -> containsChange(batches, included, WatchEventKind.CREATED));
            assertFalse(containsPath(batches, buildOutput));
            assertFalse(containsPath(batches, moduleOutput));
            assertFalse(containsPath(batches, outOutput));
            assertFalse(containsPath(batches, targetOutput));
        }
    }

    @Test
    void defaultsIncludePresentationExtensionsTheClassifierAlreadyTreatsAsResources() {
        assertTrue(WatcherConfig.defaults().includedExtensions().containsAll(Set.of(
            "java", "groovy", "gsp", "gson",
            "properties", "yml", "yaml", "xml",
            "html", "htm", "ftlh", "ftl", "mustache", "peb", "css", "js",
            "png", "jpg", "jpeg", "gif", "svg", "ico",
            "woff", "woff2", "ttf", "map"
        )));
    }

    @Test
    void reportsAPresentationFileUsingDefaultExtensions() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final Path html = temporaryDirectory.resolve("index.html");

        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), WatcherConfig.defaults(), batches::add)) {
            watcher.start();
            Files.writeString(html, "<p>reloaded</p>");

            await(() -> containsChange(batches, html, WatchEventKind.CREATED));
        }
    }

    @Test
    void exclusionsIgnoreAncestorsOutsideTheConfiguredRoot() throws Exception {
        final Path buildAncestor = Files.createDirectories(temporaryDirectory.resolve("Build/project/src"));
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();

        try (SourceWatcher watcher = new SourceWatcher(Set.of(buildAncestor), testConfig(), batches::add)) {
            watcher.start();
            final Path source = buildAncestor.resolve("Included.java");
            Files.writeString(source, "class Included {}");

            await(() -> containsChange(batches, source, WatchEventKind.CREATED));
        }
    }

    @Test
    void ignoresNonIncludedExtensions() throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();

        try (SourceWatcher watcher = watcher(batches::add)) {
            watcher.start();
            Files.writeString(temporaryDirectory.resolve("Ignored.txt"), "ignored");

            assertNoBatches(batches);
        }
    }

    @Test
    void listenerFailureDoesNotStopLaterBatches() throws Exception {
        final AtomicInteger invocations = new AtomicInteger();
        try (SourceWatcher watcher = new SourceWatcher(Set.of(temporaryDirectory), testConfig(), batch -> {
            if (invocations.getAndIncrement() == 0) {
                throw new IllegalStateException("expected test listener failure");
            }
        })) {
            watcher.start();
            Files.writeString(temporaryDirectory.resolve("First.java"), "class First {}");
            await(() -> invocations.get() == 1);

            Files.writeString(temporaryDirectory.resolve("Second.java"), "class Second {}");
            await(() -> invocations.get() == 2);
            assertTrue(watcher.isRunning());
        }
    }

    @Test
    void stopIsIdempotent() {
        final SourceWatcher watcher = watcher(batch -> { });

        watcher.start();
        assertTrue(watcher.isRunning());
        watcher.stop();
        watcher.stop();

        assertFalse(watcher.isRunning());
    }

    @Test
    void validatesWatcherConfiguration() {
        assertInvalidConfig(
            null,
            Duration.ofMillis(1),
            Set.of("java"),
            Set.of(),
            1,
            "pollInterval"
        );
        assertInvalidConfig(
            Duration.ZERO,
            Duration.ofMillis(1),
            Set.of("java"),
            Set.of(),
            1,
            "pollInterval"
        );
        assertInvalidConfig(
            Duration.ofMillis(1),
            Duration.ofMillis(-1),
            Set.of("java"),
            Set.of(),
            1,
            "quietPeriod"
        );
        assertInvalidConfig(Duration.ofMillis(1), Duration.ofMillis(1), null, Set.of(), 1, "includedExtensions");
        assertInvalidConfig(Duration.ofMillis(1), Duration.ofMillis(1), Set.of(), Set.of(), 1, "includedExtensions");
        assertInvalidConfig(Duration.ofMillis(1), Duration.ofMillis(1), Set.of("java"), Set.of(), 0, "maxBatchSize");
    }

    @Test
    void batchesAreImmutableAndSortedByPath() {
        final Instant detectedAt = Instant.now();
        final WatchedFile later = new WatchedFile(Path.of("z.java"), WatchEventKind.CREATED, detectedAt);
        final WatchedFile earlier = new WatchedFile(Path.of("a.java"), WatchEventKind.MODIFIED, detectedAt);

        final WatchBatch batch = new WatchBatch(List.of(later, earlier), detectedAt);

        assertEquals(List.of(earlier, later), batch.files());
        assertThrows(UnsupportedOperationException.class, () -> batch.files().add(earlier));
    }

    private QuietCapture scriptQuiet(final Path root, final ScriptedPoll script) throws Exception {
        final List<WatchBatch> batches = new CopyOnWriteArrayList<>();
        final List<Long> timeouts = new CopyOnWriteArrayList<>();
        final AtomicLong now = new AtomicLong(1_000_000_000L);
        final AtomicInteger polls = new AtomicInteger();
        final WatcherConfig config = new WatcherConfig(
            Duration.ofMillis(300),
            Duration.ofMillis(250),
            Set.of("java", "groovy", "gsp", "properties"),
            Set.of("build"),
            100);
        try (SourceWatcher watcher = new SourceWatcher(
            Set.of(root),
            config,
            batches::add,
            now::get,
            (service, timeoutNanos) -> {
                timeouts.add(timeoutNanos);
                return script.poll(polls.incrementAndGet(), now, timeoutNanos);
            },
            null
        )) {
            watcher.start();
            await(() -> !batches.isEmpty());
            watcher.requestStop();
        }
        return new QuietCapture(batches, timeouts);
    }

    private SourceWatcher watcher(final WatchBatchListener listener) {
        return new SourceWatcher(Set.of(temporaryDirectory), testConfig(), listener);
    }

    private WatcherConfig testConfig() {
        return new WatcherConfig(
            Duration.ofMillis(25),
            Duration.ofMillis(200),
            Set.of("java"),
            Set.of("build"),
            100
        );
    }

    private WatcherConfig outputExcludingConfig() {
        return new WatcherConfig(
            Duration.ofMillis(25),
            Duration.ofMillis(200),
            Set.of("java"),
            Set.of("build", "out", "target"),
            100
        );
    }

    private static WatchKey scriptedKey(
        final Path directory,
        final WatchEvent.Kind<Path> kind,
        final Path context
    ) {
        final WatchEvent<Path> event = new WatchEvent<>() {
            @Override
            public Kind<Path> kind() {
                return kind;
            }

            @Override
            public Path context() {
                return context;
            }

            @Override
            public int count() {
                return 1;
            }
        };
        return new WatchKey() {
            private final List<WatchEvent<?>> pending = new ArrayList<>(List.of(event));

            @Override
            public boolean isValid() {
                return true;
            }

            @Override
            public List<WatchEvent<?>> pollEvents() {
                final List<WatchEvent<?>> drained = List.copyOf(pending);
                pending.clear();
                return drained;
            }

            @Override
            public boolean reset() {
                return true;
            }

            @Override
            public void cancel() {
            }

            @Override
            public Watchable watchable() {
                return directory;
            }
        };
    }

    private boolean containsChange(final List<WatchBatch> batches, final Path path, final WatchEventKind kind) {
        final Path normalizedPath = normalize(path);
        return batches.stream()
            .flatMap(batch -> batch.files().stream())
            .anyMatch(file -> file.path().equals(normalizedPath) && file.kind() == kind);
    }

    private boolean containsPath(final List<WatchBatch> batches, final Path path) {
        final Path normalizedPath = normalize(path);
        return batches.stream()
            .flatMap(batch -> batch.files().stream())
            .anyMatch(file -> file.path().equals(normalizedPath));
    }

    private void deleteRecursively(final Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private Path normalize(final Path path) {
        return path.toAbsolutePath().normalize();
    }

    private void await(final BooleanSupplier condition) throws InterruptedException {
        final Instant deadline = Instant.now().plus(AWAIT_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "condition did not become true before the deadline");
    }

    private void assertNoBatches(final List<WatchBatch> batches) throws InterruptedException {
        final Instant deadline = Instant.now().plus(Duration.ofSeconds(1));
        while (Instant.now().isBefore(deadline)) {
            assertTrue(batches.isEmpty(), "ignored files must not produce a batch");
            Thread.sleep(25);
        }
    }

    private void assertInvalidConfig(
        final Duration pollInterval,
        final Duration quietPeriod,
        final Set<String> includedExtensions,
        final Set<String> excludedDirectoryNames,
        final int maxBatchSize,
        final String messageFragment
    ) {
        final IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> new WatcherConfig(pollInterval, quietPeriod, includedExtensions, excludedDirectoryNames, maxBatchSize)
        );
        assertTrue(exception.getMessage().contains(messageFragment));
    }

    @FunctionalInterface
    private interface ScriptedPoll {
        WatchKey poll(int poll, AtomicLong now, long timeoutNanos);
    }

    private record QuietCapture(List<WatchBatch> batches, List<Long> timeouts) {
    }
}

package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class StagedGroovyWorkerTest {
    @Test
    void ignoresMixedOrUnstagedCompilesAndCustomLoaders(@TempDir final Path root) throws Exception {
        final Path file = root.resolve("Sample.groovy");
        final Path out = root.resolve("classes");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        // Default auto mode fails closed when the classpath lacks certified Grails/Groovy transforms.
        assertFalse(StagedGroovyWorker.eligible("auto", List.of(file), root, out, app));
        assertTrue(StagedGroovyWorker.eligible("auto", List.of(file), root, out, app, ignored -> true));
        assertTrue(StagedGroovyWorker.eligible("enabled", List.of(file), root, out, app));
        assertFalse(StagedGroovyWorker.eligible("off", List.of(file), root, out, app));
        assertFalse(StagedGroovyWorker.eligible("enabled", List.of(file, root.resolve("Helper.java")), root, out, app));
        assertFalse(StagedGroovyWorker.eligible("enabled", List.of(file), root, root, app));
        assertFalse(StagedGroovyWorker.eligible("enabled", List.of(file), root, out, new ClassLoader(app) { }));
        try (var foreignUrlLoader = new java.net.URLClassLoader(new java.net.URL[] { root.toUri().toURL() }, app)) {
            assertFalse(StagedGroovyWorker.eligible("enabled", List.of(file), root, out, foreignUrlLoader));
        }
    }

    @Test
    void auditsJarManifestClassPathForPublishedReintroductionAndCompetingClasses(@TempDir final Path root)
        throws Exception {
        final Path published = Files.createDirectories(root.resolve("published"));
        final Path libDir = Files.createDirectories(root.resolve("lib"));

        // 1. Manifest Class-Path reintroducing published directory is rejected even when published is empty.
        final Path reintroJar = writeJar(libDir.resolve("reintro.jar"), "../published/", List.of());
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(reintroJar)), java.util.Set.of()));

        // Add a published class in com/example/app.
        final Path appPkg = Files.createDirectories(published.resolve("com/example/app"));
        Files.write(appPkg.resolve("Service.class"), new byte[] { 1, 2, 3 });

        // 2. Manifest Class-Path pointing to a competing JAR in the same package is rejected.
        final Path competingJar = writeJar(libDir.resolve("competing.jar"), null,
            List.of("com/example/app/Shadow.class"));
        final Path wrapperJar = writeJar(libDir.resolve("wrapper.jar"), "competing.jar", List.of());
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(wrapperJar)), java.util.Set.of()));

        // 3. Transitive manifest Class-Path (hop1 -> hop2 -> competing.jar) is rejected.
        final Path hop2 = writeJar(libDir.resolve("hop2.jar"), "competing.jar", List.of());
        final Path hop1 = writeJar(libDir.resolve("hop1.jar"), "hop2.jar", List.of());
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(hop1)), java.util.Set.of()));

        // 4. Manifest Class-Path pointing to a competing directory is rejected.
        final Path competingDir = Files.createDirectories(libDir.resolve("extra-classes/com/example/app"));
        Files.write(competingDir.resolve("Other.class"), new byte[] { 4, 5, 6 });
        final Path dirWrapperJar = writeJar(libDir.resolve("dir-wrapper.jar"), "extra-classes/", List.of());
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(dirWrapperJar)), java.util.Set.of()));

        // 5. Clean cyclic manifest Class-Path with non-competing classes and missing optional entry is accepted.
        final Path cleanB = writeJar(libDir.resolve("clean-b.jar"), "clean-a.jar missing-optional.jar",
            List.of("org/other/Util.class"));
        final Path cleanA = writeJar(libDir.resolve("clean-a.jar"), "clean-b.jar",
            List.of("org/other/Helper.class"));
        assertFalse(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(cleanA), cpEntry(cleanB)), java.util.Set.of()));

        // 6. Case-insensitive manifest entry (META-INF/manifest.mf) is still audited by JarFile.getManifest().
        final Path lowerManifestJar = libDir.resolve("lower-manifest.jar");
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(lowerManifestJar))) {
            out.putNextEntry(new java.util.zip.ZipEntry("META-INF/manifest.mf"));
            out.write("Manifest-Version: 1.0\r\nClass-Path: ../published/\r\n\r\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(lowerManifestJar)), java.util.Set.of()));

        // 7. AppClassLoader eligibility also rejects published classes competing with launch classpath classes.
        final Path appPublished = Files.createDirectories(root.resolve("app-published"));
        final Path appShadowPkg = Files.createDirectories(appPublished.resolve("com/triumphinteractive/reload/engine"));
        Files.write(appShadowPkg.resolve("Shadowed.class"), new byte[] { 1, 2, 3 });
        assertFalse(StagedGroovyWorker.eligible("enabled", List.of(root.resolve("Sample.groovy")),
            appPublished, root.resolve("out"), ClassLoader.getSystemClassLoader()));

        // 8. Nested directory symlink inside a launch directory fails closed when OS permits symlink creation.
        final Path symlinkRoot = Files.createDirectories(root.resolve("symlink-launch"));
        final Path hiddenTarget = Files.createDirectories(root.resolve("hidden-target"));
        Files.write(hiddenTarget.resolve("Shadow.class"), new byte[] { 1, 2, 3 });
        final Path symlinkPkg = symlinkRoot.resolve("com/example");
        Files.createDirectories(symlinkPkg);
        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(symlinkPkg.resolve("app"), hiddenTarget);
            symlinkCreated = true;
        } catch (final IOException | UnsupportedOperationException unsupportedOnHost) {
            // Skip symlink creation assertion on hosts without symlink privilege.
        }
        if (symlinkCreated) {
            assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
                published.toRealPath(), List.of(cpEntry(symlinkRoot)), java.util.Set.of()));
        }

        // 9. Hidden package prefix rejects subpackage classes in dependency JARs even when published lacks them.
        final Path subpackageJar = writeJar(libDir.resolve("subpkg.jar"), null,
            List.of("com/example/app/internal/HiddenHelper.class"));
        assertFalse(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(subpackageJar)), java.util.Set.of()));
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(), List.of(cpEntry(subpackageJar)), java.util.Set.of("com/example/app")));

        // 10. Both JDK URLClassPath resolution bases:
        // (a) Direct launch entry uses File.getCanonicalFile() (matching URLClassPath.toFileURL on both
        //     symlink-resolving Unix and symlink-preserving Windows JBR 21).
        // (b) Subsequent manifest Class-Path hop preserves the non-canonical URL (new URL(base, token)).
        final Path deepRealDir = Files.createDirectories(root.resolve("deep/nested/real"));
        final Path deepTargetJar = writeJar(deepRealDir.resolve("target.jar"), "../published/", List.of());
        final Path directCanonicalDir = Files.createDirectories(root.resolve("canonical-sibling"));
        final Path directCanonicalJar = writeJar(directCanonicalDir.resolve("direct.jar"), "../published/", List.of());

        // Deterministic synthetic coverage of both resolution bases:
        // (i) Non-canonical symlink base (lib/bridge.jar -> deep/nested/real/target.jar) hits ../published/.
        final Path syntheticLinkRaw = libDir.resolve("bridge.jar").toAbsolutePath().normalize();
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(),
            List.of(new StagedGroovyWorker.ClasspathEntry(syntheticLinkRaw, deepTargetJar.toRealPath())),
            java.util.Set.of()));
        // (ii) Canonical target base (canonical-sibling/direct.jar) hits ../published/.
        assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
            published.toRealPath(),
            List.of(new StagedGroovyWorker.ClasspathEntry(
                directCanonicalJar.toRealPath(), directCanonicalJar.toRealPath())),
            java.util.Set.of()));

        final Path deepLaunchLinkDir = Files.createDirectories(root.resolve("deep/launch-links"));
        final Path directLaunchLink = deepLaunchLinkDir.resolve("direct-link.jar");
        final Path directViaLink = libDir.resolve("direct-via-link.jar");
        final Path manifestHopLink = libDir.resolve("hop-link.jar");
        boolean jarSymlinksCreated = false;
        try {
            Files.createSymbolicLink(directLaunchLink, directCanonicalJar);
            Files.createSymbolicLink(directViaLink, deepTargetJar);
            Files.createSymbolicLink(manifestHopLink, deepTargetJar);
            jarSymlinksCreated = true;
        } catch (final IOException | UnsupportedOperationException unsupportedOnHost) {
            // Skip real JAR symlink assertions on hosts without symlink privilege.
        }
        if (jarSymlinksCreated) {
            // (a) Direct launch symlink parsed via parseLaunchClasspath matches File.getCanonicalFile()
            // on the current JVM/OS and catches published reintroduction relative to that exact base.
            final Path expectedDirectBase = directLaunchLink.toFile().getCanonicalFile().toPath();
            final var parsedDirect = StagedGroovyWorker.parseLaunchClasspath(directLaunchLink.toString());
            assertEquals(expectedDirectBase, parsedDirect.getFirst().baseUrlPath());
            assertEquals(directCanonicalJar.toRealPath(), parsedDirect.getFirst().real());
            if (expectedDirectBase.equals(directCanonicalJar.toRealPath())) {
                assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
                    published.toRealPath(), parsedDirect, java.util.Set.of()));
            } else {
                final var parsedViaLink = StagedGroovyWorker.parseLaunchClasspath(directViaLink.toString());
                assertEquals(directViaLink.toFile().getCanonicalFile().toPath(), parsedViaLink.getFirst().baseUrlPath());
                assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
                    published.toRealPath(), parsedViaLink, java.util.Set.of()));
            }

            // (b) Manifest hop from lib/starter.jar -> hop-link.jar (symlink to deep/nested/real/target.jar):
            // target.jar's ../published/ resolves relative to lib/hop-link.jar -> root/published.
            final Path starterJar = writeJar(libDir.resolve("starter.jar"), "hop-link.jar", List.of());
            final var parsedStarter = StagedGroovyWorker.parseLaunchClasspath(starterJar.toString());
            assertTrue(StagedGroovyWorker.hasCompetingLaunchClasspathClasses(
                published.toRealPath(), parsedStarter, java.util.Set.of()));
        }

        // 11. Empty classpath or empty leading/interior/trailing classpath elements are rejected (fail closed).
        final String sep = File.pathSeparator;
        final String valid = cleanA.toString();
        assertEquals(null, StagedGroovyWorker.parseLaunchClasspath(""));
        assertEquals(null, StagedGroovyWorker.parseLaunchClasspath(sep + valid));
        assertEquals(null, StagedGroovyWorker.parseLaunchClasspath(valid + sep));
        assertEquals(null, StagedGroovyWorker.parseLaunchClasspath(valid + sep + sep + valid));
        assertEquals(null, StagedGroovyWorker.parseLaunchClasspath(libDir + File.separator + "*"));
        assertEquals(1, StagedGroovyWorker.parseLaunchClasspath(valid).size());
    }

    @Test
    void launchAuditCacheInvalidatesOnJarMutationTransientFailureAndRetargetedSymlink(@TempDir final Path root)
        throws Exception {
        final Path published = Files.createDirectories(root.resolve("published"));
        final Path appPkg = Files.createDirectories(published.resolve("com/example/app"));
        Files.write(appPkg.resolve("Service.class"), new byte[] { 1, 2, 3 });
        final Path libDir = Files.createDirectories(root.resolve("lib"));
        final Path depJar = writeJar(libDir.resolve("dep.jar"), null, List.of("org/other/Clean.class"));
        final Path source = root.resolve("Sample.groovy");
        final Path staging = root.resolve("staging");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final String originalCp = System.getProperty("java.class.path");
        try {
            // 1. Warm the launch audit cache via eligible(), then mutate the JAR in place.
            System.setProperty("java.class.path", published + File.pathSeparator + depJar);
            assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

            // Replace clean JAR with competing class (different size + fresh mtime).
            writeJar(depJar, null, List.of("com/example/app/Shadow.class", "org/other/Clean.class"));
            Files.setLastModifiedTime(depJar, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(depJar).toMillis() + 2_000L));
            assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

            // 2. Transiently unreadable/corrupt JAR must fail closed without staying sticky once restored.
            Files.writeString(depJar, "not-a-zip");
            Files.setLastModifiedTime(depJar, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(depJar).toMillis() + 2_000L));
            assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

            writeJar(depJar, null, List.of("org/other/Clean.class"));
            Files.setLastModifiedTime(depJar, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(depJar).toMillis() + 2_000L));
            assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

            // 3. Manifest-referenced directory symlink retargeted while keeping original target intact.
            final Path cleanTarget = Files.createDirectories(root.resolve("clean-dir"));
            final Path dirtyTarget = Files.createDirectories(root.resolve("dirty-dir/com/example/app"));
            Files.write(dirtyTarget.resolve("Competing.class"), new byte[] { 7, 8, 9 });
            final Path dirLink = libDir.resolve("linked-dir");
            boolean dirSymlinkCreated = false;
            try {
                Files.createSymbolicLink(dirLink, cleanTarget);
                dirSymlinkCreated = true;
            } catch (final IOException | UnsupportedOperationException unsupportedOnHost) {
                // Skip symlink retarget assertion on hosts without symlink privilege.
            }
            if (dirSymlinkCreated) {
                final Path linkJar = writeJar(libDir.resolve("link-holder.jar"), "linked-dir/", List.of());
                System.setProperty("java.class.path", published + File.pathSeparator + linkJar);
                assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                // Retarget the symlink to dirty-dir while cleanTarget remains untouched on disk.
                Files.delete(dirLink);
                Files.createSymbolicLink(dirLink, root.resolve("dirty-dir"));
                assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

                // 4. Direct classpath JAR symlink retargeted while original clean JAR remains intact.
                final Path cleanTargetJar = writeJar(libDir.resolve("clean-target.jar"), null,
                    List.of("org/other/CleanTarget.class"));
                final Path dirtyTargetJar = writeJar(libDir.resolve("dirty-target.jar"), null,
                    List.of("com/example/app/ShadowViaLink.class"));
                final Path directJarLink = libDir.resolve("direct-jar-link.jar");
                Files.createSymbolicLink(directJarLink, cleanTargetJar);
                System.setProperty("java.class.path", published + File.pathSeparator + directJarLink);
                assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                Files.delete(directJarLink);
                Files.createSymbolicLink(directJarLink, dirtyTargetJar);
                assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

                // 5. Direct classpath alias initially resolving to publishedReal, then retargeted to competing dir.
                final Path publishedAlias = libDir.resolve("published-alias");
                Files.createSymbolicLink(publishedAlias, published);
                System.setProperty("java.class.path", published + File.pathSeparator + publishedAlias);
                assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                Files.delete(publishedAlias);
                Files.createSymbolicLink(publishedAlias, root.resolve("dirty-dir"));
                assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

                // 6. Duplicate canonical entries: cleanTargetJar followed by dupAlias -> cleanTargetJar, then
                // retarget dupAlias -> dirtyTargetJar while cleanTargetJar stays untouched.
                final Path dupAlias = libDir.resolve("dup-jar-alias.jar");
                Files.createSymbolicLink(dupAlias, cleanTargetJar);
                System.setProperty("java.class.path",
                    published + File.pathSeparator + cleanTargetJar + File.pathSeparator + dupAlias);
                assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                Files.delete(dupAlias);
                Files.createSymbolicLink(dupAlias, dirtyTargetJar);
                assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));

                // 7. Un-normalized symlink traversal (parentLink/../dep.jar) retains symlink segment so retargeting
                // parentLink invalidates the cached audit.
                final Path cleanBox = Files.createDirectories(root.resolve("box-clean/sub"));
                final Path dirtyBox = Files.createDirectories(root.resolve("box-dirty/sub"));
                writeJar(root.resolve("box-clean/traversed.jar"), null, List.of("org/other/CleanTraversed.class"));
                writeJar(root.resolve("box-dirty/traversed.jar"), null, List.of("com/example/app/DirtyTraversed.class"));
                final Path parentLink = libDir.resolve("parent-link");
                Files.createSymbolicLink(parentLink, cleanBox);
                final Path traversedJar = parentLink.resolve("../traversed.jar");
                if (Files.exists(traversedJar)) {
                    final var parsedTraversed = StagedGroovyWorker.parseLaunchClasspath(traversedJar.toString());
                    assertEquals(traversedJar.toAbsolutePath(), parsedTraversed.getFirst().original());
                    System.setProperty("java.class.path", published + File.pathSeparator + traversedJar);
                    assertTrue(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                    Files.delete(parentLink);
                    Files.createSymbolicLink(parentLink, dirtyBox);
                    if (traversedJar.toRealPath().equals(root.resolve("box-dirty/traversed.jar").toRealPath())) {
                        assertFalse(StagedGroovyWorker.eligible("enabled", List.of(source), published, staging, app));
                    }
                }
            }
        } finally {
            if (originalCp == null) {
                System.clearProperty("java.class.path");
            } else {
                System.setProperty("java.class.path", originalCp);
            }
        }
    }

    private static StagedGroovyWorker.ClasspathEntry cpEntry(final Path path) throws IOException {
        return new StagedGroovyWorker.ClasspathEntry(path.toAbsolutePath().normalize(), path.toRealPath());
    }

    private static Path writeJar(final Path target, final String classPathAttr, final List<String> entries)
        throws IOException {
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        if (classPathAttr != null) {
            manifest.getMainAttributes().put(java.util.jar.Attributes.Name.CLASS_PATH, classPathAttr);
        }
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(target), manifest)) {
            for (final String entry : entries) {
                out.putNextEntry(new java.util.zip.ZipEntry(entry));
                out.write(new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE });
                out.closeEntry();
            }
        }
        return target;
    }

    @Test
    void closedWorkerRefusesCompilationWhileDisabledAutoWorkerFallsBackLocally(@TempDir final Path root)
        throws Exception {
        final Path source = root.resolve("Plain.groovy");
        final Path published = Files.createDirectory(root.resolve("published"));
        Files.writeString(source, "class Plain { String value() { 'ok' } }");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final StagedGroovyWorker closedWorker = new StagedGroovyWorker("off");
        closedWorker.close();
        try (var local = new IncrementalCompiler();
             var disabledWorker = new StagedGroovyWorker("auto", ignored -> true)) {
            assertThrows(IOException.class,
                () -> closedWorker.compile(local, List.of(source), root.resolve("out1"), published, app, "baseline"));
            disabledWorker.disable();
            assertThrows(IOException.class,
                () -> disabledWorker.compileRemote(local, List.of(source), root.resolve("out-remote"), published, app, "edit"));
            assertEquals(null, disabledWorker.handle());
            assertTrue(disabledWorker.compile(local, List.of(source), root.resolve("out2"), published, app, "edit")
                .success());
        }
    }

    @Test
    void resolvesConfiguredModeWithPrimaryPrecedenceAndFailClosedDefault() {
        final String oldPrimary = System.getProperty("triumph.reload.groovyWorker");
        final String oldLegacy = System.getProperty("triumph.reload.experimentalGroovyWorker");
        try {
            System.clearProperty("triumph.reload.groovyWorker");
            System.clearProperty("triumph.reload.experimentalGroovyWorker");
            assertEquals("auto", StagedGroovyWorker.resolveConfiguredMode());

            System.setProperty("triumph.reload.experimentalGroovyWorker", "verify");
            assertEquals("verify", StagedGroovyWorker.resolveConfiguredMode());

            System.setProperty("triumph.reload.groovyWorker", "off");
            assertEquals("off", StagedGroovyWorker.resolveConfiguredMode());

            System.setProperty("triumph.reload.groovyWorker", "bogus");
            assertEquals("off", StagedGroovyWorker.resolveConfiguredMode());
        } finally {
            if (oldPrimary == null) {
                System.clearProperty("triumph.reload.groovyWorker");
            } else {
                System.setProperty("triumph.reload.groovyWorker", oldPrimary);
            }
            if (oldLegacy == null) {
                System.clearProperty("triumph.reload.experimentalGroovyWorker");
            } else {
                System.setProperty("triumph.reload.experimentalGroovyWorker", oldLegacy);
            }
        }
    }

    @Test
    void speculativeSlotDrainWaitsForRunningWorkAndAbortBeforeStartPreventsDeadlock() throws Exception {
        final Path source = Path.of("Sample.groovy");
        final ClassLoader loader = ClassLoader.getSystemClassLoader();

        // 1. Running task: cancelAndDrain MUST wait until the task finishes its finally block.
        final var runningSlot = new ReloadEngine.SpeculativeSlot(List.of(source), loader, 1L);
        final var entered = new java.util.concurrent.CountDownLatch(1);
        final var release = new java.util.concurrent.CountDownLatch(1);
        final var exited = new java.util.concurrent.atomic.AtomicBoolean();
        final var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            runningSlot.bindFuture(executor.submit(() -> {
                if (!runningSlot.beginExecution()) {
                    return;
                }
                try {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    exited.set(true);
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    runningSlot.finishExecution(null);
                }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            final var drainer = Thread.ofPlatform().start(() -> {
                assertTrue(runningSlot.cancelAndDrain(5, TimeUnit.SECONDS));
                assertTrue(exited.get(), "drain returned before running speculative task exited");
            });
            Thread.sleep(50);
            assertTrue(drainer.isAlive(), "drain must block while speculative task is still running");
            release.countDown();
            drainer.join(5000);
            assertFalse(drainer.isAlive());
            assertTrue(runningSlot.isCompleted());

            // 1b. Timeout while running returns false so mutation fails closed.
            final var timedOutSlot = new ReloadEngine.SpeculativeSlot(List.of(source), loader, 3L);
            assertTrue(timedOutSlot.beginExecution());
            assertFalse(timedOutSlot.cancelAndDrain(10, TimeUnit.MILLISECONDS));
            timedOutSlot.finishExecution(null);
            assertTrue(timedOutSlot.cancelAndDrain(1, TimeUnit.SECONDS));

            // 2. Queued/unstarted task: abortBeforeStart releases awaiters immediately with no deadlock.
            final var queuedSlot = new ReloadEngine.SpeculativeSlot(List.of(source), loader, 2L);
            assertTrue(queuedSlot.abortBeforeStart());
            assertFalse(queuedSlot.beginExecution());
            assertTrue(queuedSlot.isCompleted());
            assertEquals(null, queuedSlot.awaitResult(1, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void workerPreservesOwnershipAndSeesNewSiblingBytes(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path log = root.resolve("child.log");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", published + File.pathSeparator + System.getProperty("triumph.testClasspath"),
            getClass().getName(), root.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue(), Files.readString(log));
        } finally {
            final var descendants = child.descendants().toList();
            descendants.forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            for (final ProcessHandle descendant : descendants) {
                descendant.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    public static void main(final String[] args) throws Exception {
        final Path root = Path.of(args[0]);
        final Path published = root.resolve("published");
        final Path source = root.resolve("Page.groovy");
        final Path helper = root.resolve("Helper.java");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final ProcessHandle child;
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("verify")) {
            Files.writeString(helper, "public class Helper { public static int value() { return 1; } }");
            assertTrue(local.compile(List.of(helper), published).success());
            Files.writeString(source, "class Page { def render() { return { Helper.value() } } }");
            final var compiled = worker.compile(local, List.of(source), root.resolve("a"), published, app, "baseline");
            assertTrue(compiled.success(), compiled.diagnostics().toString());
            assertEquals(compiled.classBytes().keySet(), compiled.sourceOwnership().get(source));
            assertTrue(compiled.classBytes().size() > 1);
            child = worker.handle();
            Files.writeString(source, "class Page { broken");
            assertFalse(worker.compile(local, List.of(source), root.resolve("b"), published, app, "edit").success());
            Files.writeString(source, "@groovy.transform.CompileStatic class Page { int read() { Helper.value() } }");
            assertTrue(worker.compile(local, List.of(source), root.resolve("c"), published, app, "edit").success());
            Files.writeString(helper, "public class Helper { public static int replacement() { return 2; } }");
            assertTrue(local.compile(List.of(helper), published).success());
            // The parent may retain Helper. Exercise the worker without the in-process reference.
            assertTrue(child.isAlive());
        }
        assertFalse(child.isAlive());
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("enabled")) {
            assertFalse(worker.compile(local, List.of(source), root.resolve("d"), published, app, "edit").success());
            Files.writeString(source, "@groovy.transform.CompileStatic class Page { int read() { Helper.replacement() } }");
            assertTrue(worker.compile(local, List.of(source), root.resolve("e"), published, app, "edit").success());
            Files.writeString(helper, "public class Helper { public static int changed() { return 3; } }");
            assertTrue(local.compile(List.of(helper), published).success());
            final String current = new String(Files.readAllBytes(published.resolve("Helper.class")),
                java.nio.charset.StandardCharsets.ISO_8859_1);
            assertTrue(current.contains("changed") && !current.contains("replacement"));
            assertFalse(worker.compile(local, List.of(source), root.resolve("f"), published, app, "edit").success());
            final ProcessHandle other = worker.handle();
            Files.writeString(source, "@groovy.transform.CompileStatic class Page { int read() { Helper.changed() } }");
            assertTrue(worker.compile(local, List.of(source), root.resolve("current"), published, app, "edit").success());
            assertEquals(other.pid(), worker.handle().pid());
            other.destroyForcibly();
            other.onExit().get(5, TimeUnit.SECONDS);
            assertThrows(IOException.class,
                () -> worker.compile(local, List.of(source), root.resolve("g"), published, app, "edit"));
            assertTrue(worker.compile(local, List.of(root.resolve("nested/../Page.groovy")),
                root.resolve("h"), published, app, "edit").success());
            assertTrue(worker.handle().isAlive());
            worker.retire();
            assertEquals(null, worker.handle());
        }
        // Auto mode transparently respawns a fresh worker if an existing worker dies mid-session,
        // preserving sibling class isolation on the very same save, and fails closed if worker
        // compilation cannot recover (never silently compiling against a stale parent loader).
        try (var local = new IncrementalCompiler();
             var autoWorker = new StagedGroovyWorker("auto", ignored -> true)) {
            assertTrue(autoWorker.compile(local, List.of(source), root.resolve("auto1"), published, app, "edit")
                .success());
            final ProcessHandle firstAuto = autoWorker.handle();
            assertTrue(firstAuto != null && firstAuto.isAlive());
            firstAuto.destroyForcibly();
            firstAuto.onExit().get(5, TimeUnit.SECONDS);
            // Crashed worker respawns transparently and compiles against fresh published bytes.
            assertTrue(autoWorker.compile(local, List.of(source), root.resolve("auto2"), published, app, "edit")
                .success());
            final ProcessHandle respawned = autoWorker.handle();
            assertTrue(respawned != null && respawned.isAlive() && respawned.pid() != firstAuto.pid());
            // Removed method on Helper must still be rejected on the respawned worker.
            Files.writeString(source, "@groovy.transform.CompileStatic class Page { int read() { Helper.value() } }");
            assertFalse(autoWorker.compile(local, List.of(source), root.resolve("auto3"), published, app, "edit")
                .success());
            // Unrecoverable worker error (missing published root) fails closed instead of local fallback.
            assertThrows(IOException.class, () -> autoWorker.compile(
                local, List.of(source), root.resolve("auto4"), root.resolve("missing-published"), app, "edit"));
        }
    }

    @Test
    void workerLoadsClasspathEntriesWithNonAsciiPaths(@TempDir final Path root) throws Exception {
        final String name = "Jos\u00e9 libs";
        org.junit.jupiter.api.Assumptions.assumeTrue(
            StagedGroovyWorker.launcherCharset().newEncoder().canEncode(name),
            "the launcher charset cannot represent the test path");
        final Path library = Files.createDirectory(root.resolve(name));
        Files.createDirectory(root.resolve("published"));
        final Path dependency = root.resolve("Dependency.java");
        Files.writeString(dependency, "package lib; public class Dependency { public static int value() { return 1; } }");
        try (var local = new IncrementalCompiler()) {
            assertTrue(local.compile(List.of(dependency), library).success());
        }
        final Process process = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", library + File.pathSeparator + System.getProperty("triumph.testClasspath"),
            NonAsciiClasspathProbe.class.getName(), root.toString()).redirectErrorStream(true).start();
        assertSuccessfulExit(process, 60);
    }

    /** Reads the merged output on another thread, so a child that hangs cannot outlive the timeout. */
    private static void assertSuccessfulExit(final Process process, final long seconds) throws Exception {
        final var output = new java.io.ByteArrayOutputStream();
        final Thread drain = Thread.ofVirtual().start(() -> {
            try {
                process.getInputStream().transferTo(output);
            } catch (final IOException closed) {
                // The process was destroyed; what it wrote so far is still reported.
            }
        });
        try {
            final boolean exited = process.waitFor(seconds, TimeUnit.SECONDS);
            if (exited) {
                drain.join(TimeUnit.SECONDS.toMillis(10));
            }
            assertTrue(exited, () -> "the process did not exit within " + seconds + " s: " + output);
            assertEquals(0, process.exitValue(), output::toString);
        } finally {
            process.destroyForcibly();
        }
    }

    /** Accepts the request and never answers. */
    public static final class SilentProbe {
        public static void main(final String[] args) throws Exception {
            Thread.sleep(TimeUnit.MINUTES.toMillis(5));
        }
    }

    /** Ends before it reads the request, like a JVM that rejects its options. */
    public static final class ExitingProbe {
        public static void main(final String[] args) {
            System.exit(7);
        }
    }

    private static Process probe(final Class<?> type) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("triumph.testClasspath"), type.getName())
            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    /** The worker failures that another attempt cannot fix, with a part of the reported reason. */
    private enum Fault {
        LAUNCH("injected: cannot run program", 30, () -> {
            throw new IOException("injected: cannot run program");
        }),
        // The probe prints text, which is not a response.
        PROTOCOL("Unexpected compiler worker response", 30, () -> probe(HangingProbe.class)),
        TIMEOUT("no response within 2 s", 2, () -> probe(SilentProbe.class)),
        EXIT("exit code 7", 30, () -> probe(ExitingProbe.class));

        private final String reason;
        private final StagedGroovyWorker.Settings settings;
        private final java.util.concurrent.Callable<Process> process;

        Fault(final String reason, final int seconds, final java.util.concurrent.Callable<Process> process) {
            this.reason = reason;
            this.settings = new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(seconds), "768m");
            this.process = process;
        }

        private StagedGroovyWorker worker(
            final String mode,
            final java.util.concurrent.atomic.AtomicReference<Process> last,
            final java.util.concurrent.atomic.AtomicInteger starts
        ) {
            return new StagedGroovyWorker(mode, ignored -> true, settings, command -> {
                starts.incrementAndGet();
                try {
                    last.set(process.call());
                    return last.get();
                } catch (final IOException failure) {
                    throw failure;
                } catch (final Exception unexpected) {
                    throw new IllegalStateException(unexpected);
                }
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    @Timeout(90)
    void autoModeCompilesInProcessAfterTheWorkerFails(final Fault fault, @TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { String value() { 'ok' } }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final var last = new java.util.concurrent.atomic.AtomicReference<Process>();
        final var starts = new java.util.concurrent.atomic.AtomicInteger();
        try (var warnings = new WarningCapture(StagedGroovyWorker.class);
             var local = new IncrementalCompiler(); var worker = fault.worker("auto", last, starts)) {
            assertTrue(worker.enabledFor(app, published));
            for (int save = 0; save < 3; save++) {
                final CompilationResult result = worker.compile(
                    local, List.of(source), root.resolve("out" + save), published, app, "edit");
                assertTrue(result.success(), result.diagnostics()::toString);
                assertEquals(java.util.Set.of("Plain"), result.classBytes().keySet());
            }

            assertEquals(1, starts.get(), "a failed worker must not be started again");
            assertFalse(worker.enabledFor(app, published));
            assertEquals(1, warnings.messages().size(), warnings.messages()::toString);
            assertTrue(warnings.messages().getFirst().contains(fault.reason), warnings.messages()::toString);
            assertTrue(last.get() == null || last.get().waitFor(10, TimeUnit.SECONDS), "the process must be stopped");
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    @Timeout(90)
    void aFailedSpeculativeCompileAlsoSwitchesTheAutoWorkerOff(final Fault fault, @TempDir final Path root)
        throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final var starts = new java.util.concurrent.atomic.AtomicInteger();
        try (var local = new IncrementalCompiler(); var worker = fault.worker(
            "auto", new java.util.concurrent.atomic.AtomicReference<>(), starts)) {
            final IOException failure = assertThrows(IOException.class, () -> worker.compileRemote(
                local, List.of(source), root.resolve("speculative"), published, app, "speculative"));
            assertTrue(failure.getMessage().contains(fault.reason), failure::getMessage);
            assertTrue(worker.compile(local, List.of(source), root.resolve("out"), published, app, "edit").success());
            assertEquals(1, starts.get(), "the save must not wait for the same failure again");
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    @Timeout(90)
    void strictModesRejectEverySaveAndNameTheCause(final Fault fault, @TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        for (final String mode : List.of("enabled", "verify")) {
            final var starts = new java.util.concurrent.atomic.AtomicInteger();
            try (var local = new IncrementalCompiler(); var worker = fault.worker(
                mode, new java.util.concurrent.atomic.AtomicReference<>(), starts)) {
                for (int save = 1; save <= 2; save++) {
                    final IOException failure = assertThrows(IOException.class, () -> worker.compile(
                        local, List.of(source), root.resolve("out"), published, app, "edit"));
                    assertTrue(failure.getMessage().startsWith("Groovy worker failed: "), failure::getMessage);
                    assertTrue(failure.getMessage().contains(fault.reason), failure::getMessage);
                    assertEquals(save, starts.get(), "the next save must try the worker again");
                }
                assertTrue(worker.isConfigured());
            }
        }
    }

    @Test
    @Timeout(60)
    void anInterruptedCompileNeverFallsBackOrDisablesTheWorker(@TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("auto", ignored -> true,
            StagedGroovyWorker.Settings.DEFAULTS, command -> probe(SilentProbe.class))) {
            Thread.currentThread().interrupt();
            final boolean interrupted;
            try {
                assertThrows(IOException.class, () -> worker.compile(
                    local, List.of(source), root.resolve("out"), published, app, "edit"));
            } finally {
                interrupted = Thread.interrupted();
            }
            assertTrue(interrupted, "the interrupt flag must be restored");
            assertTrue(worker.isConfigured());
            assertFalse(Files.exists(root.resolve("out/Plain.class")));
        }
    }

    @Test
    @Timeout(60)
    void aFatalErrorWhileStartingTheWorkerIsNotAFallback(@TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final OutOfMemoryError fatal = new OutOfMemoryError("injected");
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("auto", ignored -> true,
            StagedGroovyWorker.Settings.DEFAULTS, command -> {
                throw fatal;
            })) {
            assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> worker.compile(local, List.of(source),
                root.resolve("out"), published, ClassLoader.getSystemClassLoader(), "edit")));
        }
    }

    @Test
    void readsTheConfiguredTimeoutAndHeap(@TempDir final Path root) throws Exception {
        assertEquals(new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(45), "768m"),
            settings(null, null));
        assertEquals(new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(120), "2G"),
            settings(" 120 ", "2G"));
        assertEquals("64m", settings("1", "64m").maxHeap());
        for (final String timeout : List.of("", "0", "-1", "3601", "1.5", "45s", "99999999999")) {
            final var failure = assertThrows(IllegalArgumentException.class, () -> settings(timeout, null));
            assertTrue(failure.getMessage().contains("triumph.reload.groovyWorker.timeoutSeconds"), failure::getMessage);
            assertTrue(failure.getMessage().contains("'" + timeout + "'"), failure::getMessage);
        }
        for (final String heap : List.of("", "768", "0m", "63m", "1.5g", "2t", "768m -version", "999999999999g")) {
            final var failure = assertThrows(IllegalArgumentException.class, () -> settings(null, heap));
            assertTrue(failure.getMessage().contains("triumph.reload.groovyWorker.maxHeap"), failure::getMessage);
        }

        final var command = new java.util.concurrent.atomic.AtomicReference<List<String>>();
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("enabled", ignored -> true,
            new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(90), "1g"), arguments -> {
                command.set(arguments);
                throw new IOException("not started");
            })) {
            final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
            assertThrows(IOException.class, () -> worker.compile(local, List.of(source), root.resolve("out"),
                Files.createDirectory(root.resolve("published")), ClassLoader.getSystemClassLoader(), "edit"));
            assertTrue(command.get().contains("-Xmx1g"), command.get()::toString);
            assertEquals(java.time.Duration.ofSeconds(95), worker.longestCompilation());
        }
    }

    @Test
    void anInvalidSettingOnlyMattersWhenTheWorkerCanRun() {
        final String previous = System.getProperty(StagedGroovyWorker.TIMEOUT_PROPERTY);
        System.setProperty(StagedGroovyWorker.TIMEOUT_PROPERTY, "soon");
        try {
            new StagedGroovyWorker("off").close();
            assertThrows(IllegalArgumentException.class, () -> new StagedGroovyWorker("enabled"));
        } finally {
            restore(StagedGroovyWorker.TIMEOUT_PROPERTY, previous);
        }
    }

    private static StagedGroovyWorker.Settings settings(final String timeout, final String heap) {
        final String previousTimeout = System.getProperty(StagedGroovyWorker.TIMEOUT_PROPERTY);
        final String previousHeap = System.getProperty(StagedGroovyWorker.MAX_HEAP_PROPERTY);
        try {
            restore(StagedGroovyWorker.TIMEOUT_PROPERTY, timeout);
            restore(StagedGroovyWorker.MAX_HEAP_PROPERTY, heap);
            return StagedGroovyWorker.Settings.fromSystemProperties();
        } finally {
            restore(StagedGroovyWorker.TIMEOUT_PROPERTY, previousTimeout);
            restore(StagedGroovyWorker.MAX_HEAP_PROPERTY, previousHeap);
        }
    }

    private static void restore(final String property, final String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    public static final class HangingProbe {
        public static void main(final String[] args) throws Exception {
            System.out.println("started");
            Thread.sleep(TimeUnit.MINUTES.toMillis(5));
        }
    }

    @Test
    void hangingChildProcessIsStoppedAtItsTimeout() throws Exception {
        final Process process = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("triumph.testClasspath"), HangingProbe.class.getName())
            .redirectErrorStream(true).start();
        final long started = System.nanoTime();
        final AssertionError failure = assertThrows(AssertionError.class, () -> assertSuccessfulExit(process, 3));

        assertTrue(failure.getMessage().contains("did not exit"), failure::getMessage);
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 60, "the timeout had no effect");
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "the process must be destroyed");
    }

    public static final class NonAsciiClasspathProbe {
        public static void main(final String[] args) throws Exception {
            final Path root = Path.of(args[0]);
            final Path source = Files.writeString(root.resolve("Page.groovy"),
                "@groovy.transform.CompileStatic class Page { int read() { lib.Dependency.value() } }");
            try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("enabled")) {
                final var result = worker.compile(local, List.of(source), root.resolve("out"),
                    root.resolve("published"), ClassLoader.getSystemClassLoader(), "edit");
                if (worker.handle() == null || !result.success()) {
                    throw new AssertionError("worker=" + worker.handle() + " " + result.diagnostics());
                }
            }
        }
    }

    @Test
    void argumentFileUsesTheLauncherCharsetAndEscapesEncodedBytes() throws Exception {
        final var windows = java.nio.charset.Charset.forName("windows-1252");
        final String path = "C:\\Users\\Jos\u00e9\\a.jar";
        org.junit.jupiter.api.Assertions.assertArrayEquals(
            "-cp \"C:\\\\Users\\\\Jos\u00e9\\\\a.jar\"\n".getBytes(windows),
            StagedGroovyWorker.classpathArguments(path, windows));
        // The second byte of this double-byte character is a backslash, which the launcher unescapes.
        org.junit.jupiter.api.Assertions.assertArrayEquals(
            new byte[] {'-', 'c', 'p', ' ', '"', (byte) 0x95, 0x5C, 0x5C, '"', '\n'},
            StagedGroovyWorker.classpathArguments("\u8868", java.nio.charset.Charset.forName("windows-31j")));
        assertThrows(java.nio.charset.CharacterCodingException.class,
            () -> StagedGroovyWorker.classpathArguments("\u8868", windows));
    }

    @Test
    void unrepresentablePathMakesTheWorkerUnlaunchable(@TempDir final Path root) {
        final var ascii = java.nio.charset.StandardCharsets.US_ASCII;
        final var unicode = java.nio.charset.StandardCharsets.UTF_8;
        assertFalse(StagedGroovyWorker.launchable(root.resolve("Jos\u00e9"), ascii));
        assertTrue(StagedGroovyWorker.launchable(root.resolve("Jos\u00e9"), unicode));
    }

    @Test
    void lossyLauncherCharsetMakesTheWorkerUnlaunchable(@TempDir final Path root) {
        final var japanese = java.nio.charset.Charset.forName("windows-31j");
        for (final String character : List.of("\u00a5", "\u203e")) {
            // The encoder accepts the character but writes the byte of a backslash or a tilde.
            assertTrue(japanese.newEncoder().canEncode(character));
            assertFalse(character.equals(new String(character.getBytes(japanese), japanese)));
            assertFalse(StagedGroovyWorker.launchable(root.resolve("price" + character), japanese));
            assertThrows(java.nio.charset.CharacterCodingException.class,
                () -> StagedGroovyWorker.classpathArguments("lib" + character + ".jar", japanese));
        }
        assertTrue(StagedGroovyWorker.launchable(root.resolve("\u8868"), japanese));
    }

    @Test
    void launchabilityUsesTheResolvedPublishedPath(@TempDir final Path root) throws Exception {
        final Path target = Files.createDirectory(root.resolve("Jos\u00e9"));
        final Path link = root.resolve("published");
        if (File.separatorChar == '\\') {
            // A junction needs no privilege, unlike a symbolic link.
            final Process process = new ProcessBuilder(
                "cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
            assertSuccessfulExit(process, 20);
        } else {
            Files.createSymbolicLink(link, target);
        }
        assertFalse(StagedGroovyWorker.launchable(link, java.nio.charset.StandardCharsets.US_ASCII));
        assertTrue(StagedGroovyWorker.launchable(link, java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void unlaunchablePathCompilesInProcessInAutoMode(@TempDir final Path root) throws Exception {
        final String name = "\u8868\u00e9\u0416\u05d0";
        org.junit.jupiter.api.Assumptions.assumeFalse(
            StagedGroovyWorker.launcherCharset().newEncoder().canEncode(name), "the launcher charset is Unicode");
        final Path published = Files.createDirectory(root.resolve(name));
        final Path source = Files.writeString(root.resolve("Local.groovy"), "class Local { int read() { 1 } }");
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("auto", ignored -> true)) {
            final ClassLoader app = ClassLoader.getSystemClassLoader();
            assertTrue(worker.compile(local, List.of(source), root.resolve("out"), published, app, "edit").success());
            assertEquals(null, worker.handle());
            assertFalse(worker.enabledFor(app, published));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"enabled", "verify"})
    void strictModesRejectAGroovySaveThatTheLauncherCannotReceive(final String mode, @TempDir final Path root)
        throws Exception {
        final Path published = Files.createDirectory(root.resolve("Jos\u00e9"));
        final Path groovy = Files.writeString(root.resolve("Local.groovy"), "class Local { int read() { 1 } }");
        final Path java = Files.writeString(root.resolve("Other.java"), "public class Other { }");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final var starts = new java.util.concurrent.atomic.AtomicInteger();
        final String previous = System.getProperty("sun.jnu.encoding");
        System.setProperty("sun.jnu.encoding", "US-ASCII");
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker(mode, ignored -> true,
            StagedGroovyWorker.Settings.DEFAULTS, command -> {
                starts.incrementAndGet();
                throw new IOException("must not be started");
            })) {
            final Path output = root.resolve("out");
            final IOException failure = assertThrows(IOException.class,
                () -> worker.compile(local, List.of(groovy), output, published, app, "edit"));
            assertTrue(failure.getMessage().contains("the US-ASCII launcher charset cannot represent a classpath entry"),
                failure::getMessage);
            assertTrue(failure.getMessage().contains("'" + mode + "'"), failure::getMessage);
            assertFalse(Files.exists(output.resolve("Local.class")), "strict modes never compile in process");
            assertEquals(0, starts.get());

            // Nothing in these saves is for the worker.
            assertTrue(worker.compile(local, List.of(java), root.resolve("java"), published, app, "edit").success());
            assertTrue(worker.compile(local, List.of(java, groovy), root.resolve("mixed"), published, app, "edit")
                .success());
            assertTrue(worker.isConfigured(), "the next save must be checked again");
        } finally {
            restore("sun.jnu.encoding", previous);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"enabled, Example.GROOVY", "enabled, Example.Groovy",
        "verify, Example.GROOVY", "verify, Example.Groovy"})
    void strictModesNeverCompileAMixedCaseGroovyExtensionInProcess(
        final String mode, final String name, @TempDir final Path root
    ) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path groovy = Files.writeString(root.resolve(name), "class Example { int read() { 1 } }");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final var starts = new java.util.concurrent.atomic.AtomicInteger();
        assertTrue(StagedGroovyWorker.eligible(mode, List.of(groovy), published, root.resolve("out"), app));
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker(mode, ignored -> true,
            StagedGroovyWorker.Settings.DEFAULTS, command -> {
                starts.incrementAndGet();
                throw new IOException("the test has no worker");
            })) {
            final Path output = root.resolve("out");
            final IOException failure = assertThrows(IOException.class,
                () -> worker.compile(local, List.of(groovy), output, published, app, "edit"));
            assertTrue(failure.getMessage().contains("the test has no worker"), failure::getMessage);
            assertEquals(1, starts.get());
            assertFalse(Files.exists(output.resolve("Example.class")), "strict modes never compile in process");
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Example.GROOVY", "Example.Groovy"})
    @Timeout(90)
    void theWorkerCompilesAMixedCaseGroovyExtensionLikeTheLocalCompiler(final String name, @TempDir final Path root)
        throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path groovy = Files.writeString(root.resolve(name), "class Example { int read() { 1 } }");
        try (var local = new IncrementalCompiler(); var worker = new StagedGroovyWorker("verify")) {
            final CompilationResult result = worker.compile(local, List.of(groovy), root.resolve("out"), published,
                ClassLoader.getSystemClassLoader(), "edit");
            assertTrue(result.success(), result.diagnostics()::toString);
            assertEquals(java.util.Set.of("Example"), result.classBytes().keySet());
            assertTrue(worker.handle() != null, "the worker compiled it");
        }
    }

    @Test
    void strictModesRejectAnUnsupportedClassLoaderAlsoAfterARebuild(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path groovy = Files.writeString(root.resolve("Local.groovy"), "class Local { int read() { 1 } }");
        try (var local = new IncrementalCompiler(); var strict = new StagedGroovyWorker("enabled");
             var auto = new StagedGroovyWorker("auto", ignored -> true);
             var custom = new java.net.URLClassLoader(new java.net.URL[0], getClass().getClassLoader())) {
            strict.retireForUnsupportedLoader();
            auto.retireForUnsupportedLoader();
            final IOException failure = assertThrows(IOException.class, () -> strict.compile(
                local, List.of(groovy), root.resolve("strict"), published, custom, "edit"));
            assertTrue(failure.getMessage().contains("classloader java.net.URLClassLoader"), failure::getMessage);
            assertTrue(auto.compile(local, List.of(groovy), root.resolve("auto"), published, custom, "edit").success());
        }
    }

    /** Starts a process only when the test allows it, whatever interrupts it meanwhile. */
    private static final class SlowStarter implements StagedGroovyWorker.ProcessStarter {
        private final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CompletableFuture<Process> started =
            new java.util.concurrent.CompletableFuture<>();

        @Override
        public Process start(final List<String> command) throws IOException {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
            final Process process = probe(SilentProbe.class);
            started.complete(process);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return process;
        }

        private void assertLateProcessIsStopped() throws Exception {
            release.countDown();
            assertTrue(started.get(30, TimeUnit.SECONDS).waitFor(30, TimeUnit.SECONDS),
                "a process that nobody waits for must be stopped");
        }
    }

    @Test
    @Timeout(90)
    void theTimeoutCoversTheStartOfTheProcess(@TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final SlowStarter starter = new SlowStarter();
        final var worker = new StagedGroovyWorker("enabled", ignored -> true,
            new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(1), "768m"), starter);
        try (var local = new IncrementalCompiler()) {
            final long before = System.nanoTime();
            final IOException failure = assertThrows(IOException.class, () -> worker.compile(
                local, List.of(source), root.resolve("out"), published, app, "edit"));
            assertTrue(failure.getMessage().contains("the worker process did not start within 1 s"),
                failure::getMessage);
            assertTrue(failure.getMessage().contains(StagedGroovyWorker.TIMEOUT_PROPERTY), failure::getMessage);

            worker.close();
            assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(15), "neither may wait for the start");
            assertEquals(1L, starter.release.getCount(), "the process is still starting");
            starter.assertLateProcessIsStopped();
            assertEquals(null, worker.handle());
        } finally {
            starter.release.countDown();
            worker.close();
        }
    }

    @Test
    @Timeout(90)
    void closingEndsACompilationWhoseProcessIsStillStarting(@TempDir final Path root) throws Exception {
        final Path source = Files.writeString(root.resolve("Plain.groovy"), "class Plain { }");
        final Path published = Files.createDirectory(root.resolve("published"));
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final SlowStarter starter = new SlowStarter();
        final var worker = new StagedGroovyWorker("auto", ignored -> true,
            new StagedGroovyWorker.Settings(java.time.Duration.ofSeconds(600), "768m"), starter);
        try (var local = new IncrementalCompiler()) {
            final var compilation = new java.util.concurrent.FutureTask<>(() -> worker.compile(
                local, List.of(source), root.resolve("out"), published, app, "edit"));
            Thread.ofPlatform().daemon(true).start(compilation);
            assertTrue(starter.entered.await(30, TimeUnit.SECONDS));

            worker.close();
            final var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> compilation.get(15, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException, () -> String.valueOf(failure.getCause()));
            assertEquals(1L, starter.release.getCount(), "the process is still starting");
            starter.assertLateProcessIsStopped();
        } finally {
            starter.release.countDown();
            worker.close();
        }
    }

    @Test
    void compilerPropertyChangesRetireAndRespawnWorkerWithUpdatedValue(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path source = root.resolve("PropProbe.groovy");
        Files.writeString(source, "class PropProbe { static String read() { 'ok' } }");
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final String key = "grails.compile.artefacts.closures.convert";
        final String previous = System.getProperty(key);
        System.clearProperty(key);
        try (var local = new IncrementalCompiler();
             var worker = new StagedGroovyWorker("enabled")) {
            assertTrue(worker.compile(local, List.of(source), root.resolve("out1"), published, app, "base").success());
            final long pid1 = worker.handle().pid();
            // Same properties reuse the warm worker.
            assertTrue(worker.compile(local, List.of(source), root.resolve("out2"), published, app, "same").success());
            assertEquals(pid1, worker.handle().pid());

            // Adding a forwarded compiler property retires the worker and launches a fresh one.
            System.setProperty(key, "true");
            assertTrue(worker.compile(local, List.of(source), root.resolve("out3"), published, app, "added").success());
            final long pid2 = worker.handle().pid();
            assertNotEquals(pid1, pid2);
            assertEquals("true", StagedGroovyWorker.snapshotCompilerProperties().get(key));

            // Mutating the property retires and respawns again.
            System.setProperty(key, "false");
            assertTrue(worker.compile(local, List.of(source), root.resolve("out4"), published, app, "mutated").success());
            final long pid3 = worker.handle().pid();
            assertNotEquals(pid2, pid3);
            assertEquals("false", StagedGroovyWorker.snapshotCompilerProperties().get(key));

            // Removing the property retires and respawns again.
            System.clearProperty(key);
            assertTrue(worker.compile(local, List.of(source), root.resolve("out5"), published, app, "removed").success());
            final long pid4 = worker.handle().pid();
            assertNotEquals(pid3, pid4);
            assertFalse(StagedGroovyWorker.snapshotCompilerProperties().containsKey(key));
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void groovyForInPerIterationCaptureMatchesInProcessCompilerByteForByte(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path source = root.resolve("LoopCapture.groovy");
        Files.writeString(source, """
            class LoopCapture {
                static List<Integer> capture() {
                    def closures = []
                    for (item in [1, 2, 3]) {
                        closures << { -> item }
                    }
                    closures.collect { it.call() }
                }
            }
            """);
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final String key = "groovy.forin.per.iteration.capture";
        final String previous = System.getProperty(key);
        try (var local = new IncrementalCompiler();
             var worker = new StagedGroovyWorker("verify")) {
            System.setProperty(key, "false");
            final var falseResult = worker.compile(local, List.of(source), root.resolve("outFalse"), published, app, "f");
            assertTrue(falseResult.success());
            final long pidFalse = worker.handle().pid();

            System.setProperty(key, "true");
            final var trueResult = worker.compile(local, List.of(source), root.resolve("outTrue"), published, app, "t");
            assertTrue(trueResult.success());
            assertNotEquals(pidFalse, worker.handle().pid());
            assertFalse(java.util.Arrays.equals(
                falseResult.classBytes().get("LoopCapture"),
                trueResult.classBytes().get("LoopCapture")),
                "groovy.forin.per.iteration.capture must change compiled bytecode and remain identical to local");
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void astTestEnablePropertyIsForwardedInVerifyMode(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path source = root.resolve("AstTestProbe.groovy");
        Files.writeString(source, """
            import groovy.transform.ASTTest
            @ASTTest(value = { assert false : 'ASTTest should be disabled' })
            class AstTestProbe {
                static String value() { 'ok' }
            }
            """);
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final String key = "groovy.asttest.enable";
        final String previous = System.getProperty(key);
        try (var local = new IncrementalCompiler();
             var worker = new StagedGroovyWorker("verify")) {
            System.setProperty(key, "false");
            final var result = worker.compile(local, List.of(source), root.resolve("outDisabled"), published, app, "ast");
            assertTrue(result.success(), "Disabled @ASTTest must succeed and match in-process compiler byte-for-byte");
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void isolatedBaselinesInvalidateWhenCompilerPropertiesChange(@TempDir final Path root) throws Exception {
        final Path published = Files.createDirectory(root.resolve("published"));
        final Path source = root.resolve("BaselinePropProbe.groovy");
        final byte[] content = "class BaselinePropProbe { static String v() { 'ok' } }".getBytes();
        final ClassLoader app = ClassLoader.getSystemClassLoader();
        final String key = "groovy.forin.per.iteration.capture";
        final String previous = System.getProperty(key);
        final var baselines = new IsolatedBaselines();
        final var stamp = IsolatedBaselines.OutputStamp.of(published);
        try {
            System.setProperty(key, "false");
            final var propsFalse = StagedGroovyWorker.snapshotCompilerProperties();
            assertTrue(baselines.offer(source, content, app, baselines.generation(), stamp,
                java.util.Map.of("BaselinePropProbe", new byte[] { 1, 2, 3 }), propsFalse));
            assertTrue(baselines.lookup(source, content, app, () -> stamp).isPresent());

            // Changing a forwarded compiler property must invalidate the cached baseline entry.
            System.setProperty(key, "true");
            assertTrue(baselines.lookup(source, content, app, () -> stamp).isEmpty());
            // Offering an entry captured under stale properties must also be refused.
            assertFalse(baselines.offer(source, content, app, baselines.generation(), stamp,
                java.util.Map.of("BaselinePropProbe", new byte[] { 1, 2, 3 }), propsFalse));
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void staticInitializedGroovyPropertyChangeFallsBackToInProcessCompiler(@TempDir final Path root) throws Exception {
        // Run in an isolated child JVM so latching static compiler divergence permanently for the
        // JVM lifetime cannot affect sibling tests in the main JUnit runner JVM.
        final String javaBin = Path.of(System.getProperty("java.home"), "bin",
            File.separatorChar == '\\' ? "java.exe" : "java").toString();
        for (final String mode : new String[] { "indy", "extension" }) {
            final Process process = new ProcessBuilder(
                javaBin,
                "-cp", System.getProperty("triumph.testClasspath", System.getProperty("java.class.path")),
                StaticPropertyDivergenceProbe.class.getName(),
                root.resolve(mode).toAbsolutePath().toString(),
                mode)
                .redirectErrorStream(true)
                .start();
            assertSuccessfulExit(process, 60);
        }
    }

    public static final class StaticPropertyDivergenceProbe {
        public static void main(final String[] args) throws Exception {
            final Path root = Path.of(args[0]);
            final String mode = args[1];
            final Path published = Files.createDirectories(root.resolve("published"));
            final ClassLoader app = ClassLoader.getSystemClassLoader();
            if ("extension".equals(mode)) {
                final Path source = root.resolve("ExtProbe.groovy");
                Files.writeString(source, """
                    @groovy.transform.CompileStatic
                    class ExtProbe {
                        static String cap(String s) { s.capitalize() }
                    }
                    """);
                System.setProperty("groovy.extension.disable", "capitalize");
                try (var local = new IncrementalCompiler();
                     var worker = new StagedGroovyWorker("auto", ignored -> true)) {
                    // Compiling under groovy.extension.disable=capitalize initializes ExtensionMethodCache
                    // without String.capitalize(), and divergence must latch permanently even after clearing.
                    final var disabledCompile = worker.compile(local, List.of(source), root.resolve("out1"),
                        published, app, "ext-disabled");
                    if (disabledCompile.success() || worker.handle() != null) {
                        throw new AssertionError("expected compile failure and local fallback when capitalize disabled");
                    }
                    System.clearProperty("groovy.extension.disable");
                    if (!StagedGroovyWorker.staticCompilerPropertiesDiverged()) {
                        throw new AssertionError("extension divergence must remain latched after clearing property");
                    }
                    final var afterClear = worker.compile(local, List.of(source), root.resolve("out2"),
                        published, app, "ext-restored");
                    if (afterClear.success() || worker.handle() != null) {
                        throw new AssertionError("worker must stay bypassed after clearing groovy.extension.disable");
                    }
                }
                return;
            }
            final Path source = root.resolve("DynamicPropAssign.groovy");
            Files.writeString(source, """
                class DynamicPropAssign {
                    static void assign(def target) {
                        target.value = 42
                    }
                }
                """);
            try (var local = new IncrementalCompiler();
                 var strict = new StagedGroovyWorker("verify");
                 var worker = new StagedGroovyWorker("auto", ignored -> true)) {
                final var initial = worker.compile(local, List.of(source), root.resolve("out1"), published, app, "init");
                if (!initial.success() || worker.handle() == null || !worker.handle().isAlive()) {
                    throw new AssertionError("expected live worker on initial compile");
                }
                // Mutating groovy.indy.setproperty after compiler initialization must fall back to local
                // and permanently latch divergence even after the property is cleared/restored.
                System.setProperty("groovy.indy.setproperty", "true");
                if (!StagedGroovyWorker.staticCompilerPropertiesDiverged()) {
                    throw new AssertionError("expected divergence after mutating groovy.indy.setproperty");
                }
                final var afterToggle = worker.compile(local, List.of(source), root.resolve("out2"), published, app, "mut");
                if (!afterToggle.success() || worker.handle() != null) {
                    throw new AssertionError("expected retired worker and local fallback on static property change");
                }
                try {
                    strict.compile(local, List.of(source), root.resolve("outStrict"), published, app, "mut");
                    throw new AssertionError("a strict mode must not compile in process");
                } catch (final IOException expected) {
                    if (!expected.getMessage().contains("groovy.indy.setproperty")) {
                        throw new AssertionError("the reason must name the property", expected);
                    }
                }
                final var localRef = local.compile(List.of(source), root.resolve("outLocal"), published, app);
                if (!java.util.Arrays.equals(localRef.classBytes().get("DynamicPropAssign"),
                    afterToggle.classBytes().get("DynamicPropAssign"))) {
                    throw new AssertionError("local fallback bytes mismatch");
                }
                // Restoring the property to its launch value must NOT re-enable the worker.
                System.clearProperty("groovy.indy.setproperty");
                if (!StagedGroovyWorker.staticCompilerPropertiesDiverged()) {
                    throw new AssertionError("static divergence must remain latched after clearing property");
                }
                final var afterRestore = worker.compile(local, List.of(source), root.resolve("out3"), published, app, "restored");
                if (!afterRestore.success() || worker.handle() != null) {
                    throw new AssertionError("worker must remain bypassed after static property restoration");
                }
            }
        }
    }
}

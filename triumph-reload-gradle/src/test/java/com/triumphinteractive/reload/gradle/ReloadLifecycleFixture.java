package com.triumphinteractive.reload.gradle;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class ReloadLifecycleFixture {
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration RELOAD_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern READY = Pattern.compile("READY port=(\\d+) pid=(\\d+)");

    private ReloadLifecycleFixture() {
    }

    static Observation run(final Path projectDirectory, final Path buildRoot) throws Exception {
        return run(projectDirectory, buildRoot, false, null);
    }

    static Observation runFromMavenLocal(final Path projectDirectory, final Path buildRoot,
                                         final Path isolatedMavenRepo) throws Exception {
        return run(projectDirectory, buildRoot, false, isolatedMavenRepo);
    }

    static Observation runWithForcedFailure(final Path projectDirectory, final Path buildRoot) throws Exception {
        return run(projectDirectory, buildRoot, true, null);
    }

    private static Observation run(final Path projectDirectory, final Path buildRoot,
                                   final boolean failAfterReady, final Path isolatedMavenRepo) throws Exception {
        final Path sourceDirectory = projectDirectory.resolve("src/main/java/example");
        final Path reloadable = sourceDirectory.resolve("Reloadable.java");
        Files.createDirectories(sourceDirectory);
        if (isolatedMavenRepo == null) {
            writeBuild(projectDirectory, buildRoot);
        } else {
            writeMavenLocalBuild(projectDirectory, isolatedMavenRepo);
        }
        Files.writeString(sourceDirectory.resolve("Application.java"), applicationSource());
        final String originalSource = reloadableSource("before");
        Files.writeString(reloadable, originalSource);

        final LaunchedProcess launched = start(projectDirectory, buildRoot, isolatedMavenRepo);
        Ready ready = null;
        boolean tierOneApplied = false;
        boolean sourceRestored = false;
        boolean processCleanedUp = false;
        try {
            ready = launched.awaitReady();
            assertTrue(ProcessHandle.of(ready.pid()).map(ProcessHandle::isAlive).orElse(false),
                "the plugin-owned application process must be alive");
            assertTrue(launched.awaitOutput("[triumph] watching source roots with the Gradle development launcher",
                STARTUP_TIMEOUT), () -> "watcher startup was not observed:\n" + launched.output());
            assertEquals("before|pid=" + ready.pid(), request(ready.port(), "message", SHUTDOWN_TIMEOUT));

            if (failAfterReady) {
                throw new ForcedLifecycleFailure();
            }

            Files.writeString(reloadable, reloadableSource("after"));
            assertEquals("after|pid=" + ready.pid(), awaitMessage(ready));
            assertTrue(launched.awaitOutput("[triumph] tier=IN_PLACE applied=true", RELOAD_TIMEOUT),
                () -> "Tier 1 completion was not observed:\n" + launched.output());

            assertEquals("stopping", request(ready.port(), "shutdown", SHUTDOWN_TIMEOUT));
            assertTrue(launched.awaitExit(SHUTDOWN_TIMEOUT),
                () -> "the Gradle launch process did not exit:\n" + launched.output());
            assertFalse(ProcessHandle.of(ready.pid()).map(ProcessHandle::isAlive).orElse(false),
                "the plugin-owned application process must be cleaned up");
            tierOneApplied = true;
        } catch (ForcedLifecycleFailure expected) {
            if (!failAfterReady) {
                throw expected;
            }
        } finally {
            try {
                Files.writeString(reloadable, originalSource);
                sourceRestored = originalSource.equals(Files.readString(reloadable));
            } finally {
                try {
                    processCleanedUp = launched.close();
                } finally {
                    deleteGradleState(projectDirectory.resolve(".gradle"));
                }
            }
        }
        assertNotNull(ready, "the lifecycle must reach application readiness");
        assertTrue(sourceRestored, "the edited source must be restored");
        assertTrue(processCleanedUp, "all plugin-owned processes and readers must be cleaned up");
        return new Observation(ready.pid(), tierOneApplied, sourceRestored, processCleanedUp);
    }

    private static void deleteGradleState(final Path directory) throws IOException, InterruptedException {
        final long deadline = System.nanoTime() + SHUTDOWN_TIMEOUT.toNanos();
        IOException lastFailure = null;
        while (System.nanoTime() < deadline && Files.exists(directory)) {
            try (var paths = Files.walk(directory)) {
                for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
                lastFailure = null;
            } catch (IOException failure) {
                lastFailure = failure;
                Thread.sleep(100);
            }
        }
        if (Files.exists(directory)) {
            throw new IOException("Could not remove fixture Gradle state: " + directory, lastFailure);
        }
    }

    private static void writeBuild(final Path projectDirectory, final Path buildRoot) throws IOException {
        final String escapedRoot = buildRoot.toString().replace("\\", "\\\\");
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                includeBuild('%s')
                repositories {
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            includeBuild('%s')
            rootProject.name = 'reload-lifecycle-consumer'
            """.formatted(escapedRoot, escapedRoot));
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload'
            }
            repositories {
                mavenCentral()
            }
            triumphReload {
                mainClass = 'example.Application'
                pollInterval = java.time.Duration.ofMillis(50)
                quietPeriod = java.time.Duration.ofMillis(50)
            }
            """);
    }

    private static void writeMavenLocalBuild(final Path projectDirectory, final Path isolatedMavenRepo)
        throws IOException {
        if (isolatedMavenRepo.startsWith(Path.of(System.getProperty("user.home"), ".m2").toAbsolutePath().normalize())) {
            throw new IOException("Maven Local reload fixture must not use ~/.m2: " + isolatedMavenRepo);
        }
        final String version = publishedVersion();
        Files.writeString(projectDirectory.resolve("settings.gradle"), """
            pluginManagement {
                repositories {
                    mavenLocal()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
            }
            rootProject.name = 'reload-lifecycle-maven-local-consumer'
            """);
        Files.writeString(projectDirectory.resolve("build.gradle"), """
            plugins {
                id 'java'
                id 'com.triumphinteractive.reload' version '%s'
            }
            repositories {
                mavenLocal()
                mavenCentral()
            }
            triumphReload {
                mainClass = 'example.Application'
                pollInterval = java.time.Duration.ofMillis(50)
                quietPeriod = java.time.Duration.ofMillis(50)
            }
            """.formatted(version));
    }

    private static String publishedVersion() throws IOException {
        final Path properties = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
            .getParent().resolve("gradle.properties");
        for (final String line : Files.readAllLines(properties)) {
            if (line.startsWith("version=")) {
                return line.substring("version=".length()).trim();
            }
        }
        throw new IOException("gradle.properties does not declare version.");
    }

    private static LaunchedProcess start(final Path projectDirectory, final Path buildRoot,
                                         final Path isolatedMavenRepo) throws IOException {
        final String wrapper = System.getProperty("os.name").startsWith("Windows") ? "gradlew.bat" : "gradlew";
        final java.util.List<String> command = new java.util.ArrayList<>();
        command.add(buildRoot.resolve(wrapper).toString());
        if (isolatedMavenRepo != null) {
            command.add("-Dmaven.repo.local=" + isolatedMavenRepo.toAbsolutePath());
        }
        command.addAll(ConsumerBuild.frameworkArguments());
        command.add("triumphReloadRun");
        command.add("--no-daemon");
        command.add("--console=plain");
        command.add("--stacktrace");
        final Process process = new ProcessBuilder(command)
            .directory(projectDirectory.toFile())
            .redirectErrorStream(true)
            .start();
        return new LaunchedProcess(process);
    }

    private static String applicationSource() {
        return """
            package example;

            import java.io.BufferedReader;
            import java.io.BufferedWriter;
            import java.io.InputStreamReader;
            import java.io.OutputStreamWriter;
            import java.net.InetAddress;
            import java.net.ServerSocket;
            import java.net.Socket;
            import java.nio.charset.StandardCharsets;

            public final class Application {
                private Application() {
                }

                public static void main(String[] args) throws Exception {
                    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                        System.out.printf("READY port=%d pid=%d%n", server.getLocalPort(), ProcessHandle.current().pid());
                        while (true) {
                            try (Socket client = server.accept();
                                 BufferedReader input = new BufferedReader(new InputStreamReader(
                                     client.getInputStream(), StandardCharsets.UTF_8));
                                 BufferedWriter output = new BufferedWriter(new OutputStreamWriter(
                                     client.getOutputStream(), StandardCharsets.UTF_8))) {
                                String command = input.readLine();
                                if ("shutdown".equals(command)) {
                                    output.write("stopping\\n");
                                    output.flush();
                                    return;
                                }
                                output.write(Reloadable.message() + "|pid=" + ProcessHandle.current().pid() + "\\n");
                                output.flush();
                            }
                        }
                    }
                }
            }
            """;
    }

    private static String reloadableSource(final String message) {
        return """
            package example;

            public final class Reloadable {
                private Reloadable() {
                }

                public static String message() {
                    return "%s";
                }
            }
            """.formatted(message);
    }

    private static String awaitMessage(final Ready ready) throws Exception {
        final long deadline = System.nanoTime() + RELOAD_TIMEOUT.toNanos();
        String response = "";
        while (System.nanoTime() < deadline) {
            final long remainingMillis = Math.max(1L,
                Math.min(Duration.ofSeconds(2).toMillis(),
                    Duration.ofNanos(Math.max(1L, deadline - System.nanoTime())).toMillis()));
            response = request(ready.port(), "message", Duration.ofMillis(remainingMillis));
            if (response.equals("after|pid=" + ready.pid())) {
                return response;
            }
            Thread.sleep(100);
        }
        fail("Timed out waiting for redefined behavior; last response was " + response);
        throw new AssertionError("unreachable");
    }

    private static String request(final int port, final String command, final Duration timeout) throws IOException {
        try (Socket socket = new Socket()) {
            final int timeoutMillis = Math.toIntExact(Math.max(1L, Math.min(Integer.MAX_VALUE, timeout.toMillis())));
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMillis);
            socket.setSoTimeout(timeoutMillis);
            try (BufferedWriter output = new BufferedWriter(
                     new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                 BufferedReader input = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                output.write(command);
                output.newLine();
                output.flush();
                final String response = input.readLine();
                assertNotNull(response, "the application must respond to the fixture request");
                return response;
            }
        }
    }

    record Observation(long pid, boolean tierOneApplied, boolean sourceRestored, boolean processCleanedUp) {
    }

    private record Ready(int port, long pid) {
    }

    private static final class LaunchedProcess {
        private final Process process;
        private final StringBuilder output = new StringBuilder();
        private final Set<ProcessHandle> ownedProcesses = ConcurrentHashMap.newKeySet();
        private final Thread reader;

        private LaunchedProcess(final Process process) {
            this.process = process;
            captureOwnedProcesses();
            reader = Thread.ofPlatform().daemon(true).name("triumph-reload-test-output").start(this::readOutput);
        }

        private Ready awaitReady() throws InterruptedException {
            final long deadline = System.nanoTime() + STARTUP_TIMEOUT.toNanos();
            synchronized (output) {
                while (System.nanoTime() < deadline) {
                    captureOwnedProcesses();
                    final Matcher matcher = READY.matcher(output);
                    if (matcher.find()) {
                        return new Ready(Integer.parseInt(matcher.group(1)), Long.parseLong(matcher.group(2)));
                    }
                    if (!process.isAlive()) {
                        fail("the Gradle launch process ended before readiness:\n" + output);
                    }
                    output.wait(100);
                }
            }
            fail("Timed out waiting for application readiness:\n" + output());
            throw new AssertionError("unreachable");
        }

        private boolean awaitOutput(final String expected, final Duration timeout) throws InterruptedException {
            final long deadline = System.nanoTime() + timeout.toNanos();
            synchronized (output) {
                while (System.nanoTime() < deadline) {
                    captureOwnedProcesses();
                    if (output.indexOf(expected) >= 0) {
                        return true;
                    }
                    output.wait(100);
                }
                return output.indexOf(expected) >= 0;
            }
        }

        private boolean awaitExit(final Duration timeout) throws InterruptedException {
            captureOwnedProcesses();
            return process.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        private String output() {
            synchronized (output) {
                return output.toString();
            }
        }

        private void readOutput() {
            try (BufferedReader input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = input.readLine()) != null) {
                    captureOwnedProcesses();
                    synchronized (output) {
                        output.append(line).append(System.lineSeparator());
                        output.notifyAll();
                    }
                }
            } catch (IOException exception) {
                synchronized (output) {
                    output.append("output read failure: ").append(exception.getMessage()).append(System.lineSeparator());
                    output.notifyAll();
                }
            }
        }


        private boolean close() throws InterruptedException {
            captureOwnedProcesses();
            final ProcessHandle root = process.toHandle();
            ownedProcesses.stream().filter(handle -> handle.pid() != root.pid()).filter(ProcessHandle::isAlive)
                .forEach(ProcessHandle::destroy);
            if (root.isAlive()) {
                root.destroy();
            }
            final long deadline = System.nanoTime() + SHUTDOWN_TIMEOUT.toNanos();
            final long gracefulDeadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (System.nanoTime() < gracefulDeadline
                && ownedProcesses.stream().anyMatch(ProcessHandle::isAlive)) {
                captureOwnedProcesses();
                Thread.sleep(50);
            }
            ownedProcesses.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            while (System.nanoTime() < deadline && ownedProcesses.stream().anyMatch(ProcessHandle::isAlive)) {
                Thread.sleep(50);
            }
            reader.join(Math.max(1L,
                Duration.ofNanos(Math.max(1L, deadline - System.nanoTime())).toMillis()));
            return ownedProcesses.stream().noneMatch(ProcessHandle::isAlive) && !reader.isAlive();
        }

        private void captureOwnedProcesses() {
            final ProcessHandle root = process.toHandle();
            ownedProcesses.add(root);
            if (root.isAlive()) {
                root.descendants().forEach(ownedProcesses::add);
            }
        }
    }

    private static final class ForcedLifecycleFailure extends Exception {
        private static final long serialVersionUID = 1L;
    }
}

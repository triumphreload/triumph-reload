package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Publishes Grails scale outputs with the same Gradle pipeline the fixture was launched from. */
final class ProofGroovyCompiler implements AutoCloseable {
    private final Path repo;
    private final Path classOutput;
    private final Path resourceOutput;
    private final Path cache;
    private final CreationTimeProbe creationTimeProbe;
    private DaemonRegistry daemonRegistry;
    private String clientOutputTail = "<no client output>";
    private Long clientPid;
    private IdeaIncrementalCompiler incremental;
    private java.util.Set<String> changedClasses = java.util.Set.of();

    static String compileMode() {
        final String mode = System.getProperty("triumph.comparisonCompile", "incremental");
        if (!List.of("incremental", "gradle").contains(mode)) {
            throw new IllegalArgumentException("Unknown comparison compile mode: " + mode);
        }
        return mode;
    }

    void prepare() throws Exception {
        if (compileMode().equals("incremental")) {
            incremental = IdeaIncrementalCompiler.open(
                Path.of(System.getProperty("triumph.comparisonCompilerSettings")), classOutput, resourceOutput);
        }
    }

    String baseline(final List<Path> sources) throws Exception {
        return incremental == null ? requirePublished(publishMatchingBaseline(true, true), true)
            : requirePublished(incremental.publish(sources), sources.stream().anyMatch(ProofGroovyCompiler::classSource));
    }

    String publish(final List<Path> sources) throws Exception {
        changedClasses = java.util.Set.of();
        if (incremental != null) {
            final String result = requirePublished(incremental.publish(sources),
                sources.stream().anyMatch(ProofGroovyCompiler::classSource));
            changedClasses = incremental.changedClasses();
            return result;
        }
        final Map<String, byte[]> before = IdeaIncrementalCompiler.classes(classOutput);
        final String result = publishMatchingBaseline(sources.stream().anyMatch(ProofGroovyCompiler::classSource),
            sources.stream().anyMatch(path -> !classSource(path)));
        requirePublished(result, true);
        final Map<String, byte[]> after = IdeaIncrementalCompiler.classes(classOutput);
        changedClasses = after.entrySet().stream()
            .filter(entry -> !java.util.Arrays.equals(before.get(entry.getKey()), entry.getValue()))
            .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
        return result;
    }

    static String requirePublished(final String result, final boolean compiled) throws IOException {
        if (!(compiled ? "compiled" : "resource-copied").equals(result)) {
            throw new IOException("Comparison publication failed: " + sanitizeDiagnostic(String.valueOf(result)));
        }
        return result;
    }

    String compileScope() {
        return incremental == null ? "" : incremental.compiledSources().size() + "/" + incremental.totalSources();
    }

    List<String> changedClasses() {
        return changedClasses.stream().sorted().toList();
    }

    private static boolean classSource(final Path path) {
        return path.toString().endsWith(".groovy") || path.toString().endsWith(".java");
    }

    ProofGroovyCompiler(final Path repo, final Path classOutput, final Path resourceOutput) {
        this(repo, classOutput, resourceOutput, DaemonRegistry::creationTimeIsReliable);
    }

    ProofGroovyCompiler(final Path repo, final Path classOutput, final Path resourceOutput,
        final CreationTimeProbe creationTimeProbe) {
        this.repo = repo;
        this.classOutput = classOutput;
        this.resourceOutput = resourceOutput;
        this.cache = repo.resolve("verification-runner/build/comparison-gradle-cache");
        this.creationTimeProbe = creationTimeProbe;
    }

    String publishMatchingBaseline(final boolean groovy, final boolean resources)
        throws IOException, InterruptedException {
        if (!groovy && !resources) {
            return "resource-copied";
        }
        final List<String> tasks = new ArrayList<>();
        if (groovy) {
            tasks.add(":samples:grails-scale:compileGroovy");
        }
        if (resources) {
            tasks.add(":samples:grails-scale:processResources");
        }
        return gradle(tasks);
    }

    String gradle(final List<String> tasks) throws IOException, InterruptedException {
        return gradle(tasks, Duration.ofMinutes(3));
    }

    String gradle(final List<String> tasks, final Duration timeout) throws IOException, InterruptedException {
        Files.createDirectories(classOutput);
        Files.createDirectories(resourceOutput);
        final boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        final Path wrapper = repo.resolve(windows ? "gradlew.bat" : "gradlew");
        // toRealPath expands an 8.3 short %TEMP% (e.g. JAMESF~1); Gradle 9 cannot manage its
        // buildOutputCleanup lock under a short-name --project-cache-dir on Windows.
        Files.createDirectories(cache);
        final List<String> command = new ArrayList<>();
        command.add(wrapper.toAbsolutePath().normalize().toString());
        // Reuse one mode-owned daemon for baseline and measured builds; its private PID logs
        // also identify it on Windows, where ProcessHandle arguments are unavailable.
        if (daemonRegistry == null) {
            final DaemonRegistry registry = new DaemonRegistry(
                Files.createTempDirectory(cache.toRealPath(), "daemons-"), creationTimeProbe);
            if (registry.created == null) {
                throw new IOException("Cannot launch comparison Gradle daemon: reliable filesystem creation times are unavailable");
            }
            DaemonRegistry.awaitLaunchWindow(registry.created);
            daemonRegistry = registry;
        }
        command.add("--daemon");
        command.add("-Dorg.gradle.daemon.registry.base=" + daemonRegistry.directory);
        command.add("--offline");
        command.add("-q");
        command.add("--project-cache-dir");
        command.add(cache.toRealPath().toString());
        // The first build in this cache has no task history, so Gradle would rebuild the library jars.
        // The server under test holds those jars open, which fails on Windows. The outer proof task has
        // already built them, so the nested compile excludes them.
        for (final String library : List.of("core", "watch", "agent", "engine", "spring", "grails")) {
            command.add("-x");
            command.add(":triumph-reload-" + library + ":jar");
        }
        command.addAll(tasks);
        final Path log = Files.createTempFile("triumph-proof-compile-", ".log");
        Process process = null;
        try {
            final ProcessBuilder builder = new ProcessBuilder(command)
                .directory(repo.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
            process = builder.start();
            clientPid = process.pid();
            final boolean finished;
            try {
                finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                if (!stopCompiler(process)) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Gradle publish process tree survived interruption");
                }
                throw interrupted;
            }
            if (!finished) {
                if (!stopCompiler(process)) {
                    throw new IOException("Gradle publish process tree survived timeout");
                }
                return "compile-timeout";
            }
            if (process.exitValue() != 0) {
                final String output = Files.readString(log, StandardCharsets.UTF_8).replace('\n', ' ').trim();
                return "compile-failed:" + output;
            }
            return "compiled";
        } finally {
            clientOutputTail = readClientOutputTail(log);
            if (process == null || !process.isAlive()) {
                try {
                    Files.deleteIfExists(log);
                } catch (IOException locked) {
                    log.toFile().deleteOnExit();
                }
            }
        }
    }

    Long daemonPid() throws IOException {
        if (daemonRegistry == null) {
            return null;
        }
        final List<OwnedProcess> daemons = daemonRegistry.ownedDaemons().stream()
            .filter(OwnedProcess::isAlive).toList();
        if (daemons.size() != 1) {
            throw new IOException("Expected one live comparison-owned Gradle daemon, found " + daemons.size()
                + "\n" + failureDiagnostics());
        }
        return daemons.getFirst().handle().pid();
    }

    String failureDiagnostics() {
        final StringBuilder report = new StringBuilder("Proof compiler daemon discovery diagnostics\n");
        report.append("runtime: java=").append(System.getProperty("java.version"))
            .append(" vendor=").append(System.getProperty("java.vendor"))
            .append(" arch=").append(System.getProperty("os.arch"))
            .append(" clientPid=").append(clientPid).append('\n');
        if (daemonRegistry != null) {
            report.append("registry birth=").append(daemonRegistry.created).append('\n');
            appendTree(report, "private-registry", daemonRegistry.directory, Integer.MAX_VALUE);
        }
        final String configuredHome = System.getenv("GRADLE_USER_HOME");
        final Path userHome = configuredHome == null ? Path.of(System.getProperty("user.home"), ".gradle")
            : Path.of(configuredHome);
        report.append("Gradle user home: ").append(configuredHome == null ? "default" : "GRADLE_USER_HOME")
            .append(" (inherited, not private)\n");
        appendTree(report, "gradle-user-home", userHome, 1);
        appendTree(report, "gradle-user-home/daemon", userHome.resolve("daemon"), Integer.MAX_VALUE);
        report.append("client output tail (40 lines / 16384 bytes maximum):\n")
            .append(clientOutputTail).append('\n');
        final var descendants = ProcessHandle.current().descendants().map(ProcessHandle::pid)
            .collect(java.util.stream.Collectors.toSet());
        report.append("related Java processes (diagnostic only, not ownership):\n");
        try (var processes = ProcessHandle.allProcesses()) {
            processes.forEach(handle -> {
                final ProcessHandle.Info info = handle.info();
                final String command = info.command().orElse("");
                final String commandLine = info.commandLine().orElse("");
                final boolean registryMatch = daemonRegistry != null
                    && commandLine.contains(daemonRegistry.directory.toString());
                if ((descendants.contains(handle.pid()) || registryMatch)
                    && (command.endsWith("java") || command.endsWith("java.exe")
                        || command.endsWith("javaw.exe"))) {
                    final String safeCommand = sanitizeDiagnostic(commandLine.isEmpty()
                        ? command + " <arguments unavailable>" : commandLine);
                    report.append("pid=").append(handle.pid()).append(" started=")
                        .append(info.startInstant()).append(" registryMatch=").append(registryMatch)
                        .append(" command=").append(safeCommand, 0, Math.min(512, safeCommand.length()))
                        .append('\n');
                }
            });
        }
        return report.toString();
    }

    private void appendTree(final StringBuilder report, final String label, final Path root, final int depth) {
        report.append(label).append(":\n");
        if (!Files.exists(root)) {
            report.append("<absent>\n");
            return;
        }
        try (var files = Files.walk(root, depth)) {
            final var entries = files.limit(201).toList();
            for (final Path entry : entries.stream().limit(200).toList()) {
                final var attributes = Files.readAttributes(entry, BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
                report.append(label).append('/').append(root.relativize(entry))
                    .append(attributes.isDirectory() ? "/" : "")
                    .append(" size=").append(attributes.size())
                    .append(" birth=").append(attributes.creationTime())
                    .append(" mtime=").append(attributes.lastModifiedTime())
                    .append(entry.toString().endsWith(".out.log") ? " [daemon-output-log]" : "")
                    .append('\n');
            }
            if (entries.size() > 200) {
                report.append("<tree truncated at 200 entries>\n");
            }
        } catch (IOException | java.io.UncheckedIOException unavailable) {
            report.append("<tree unavailable: ").append(unavailable.getClass().getSimpleName()).append(">\n");
        }
        if (depth > 1) {
            report.append(label).append(" *.out.log search:\n");
            try (var files = Files.walk(root)) {
                for (final Path log : files.filter(path -> path.getFileName().toString().endsWith(".out.log"))
                    .sorted().toList()) {
                    report.append(label).append('/').append(root.relativize(log)).append('\n');
                }
            } catch (IOException | java.io.UncheckedIOException unavailable) {
                report.append("<log search unavailable: ").append(unavailable.getClass().getSimpleName()).append(">\n");
            }
        }
    }

    private String readClientOutputTail(final Path log) {
        try (var channel = Files.newByteChannel(log)) {
            channel.position(Math.max(0, channel.size() - 16384));
            final ByteBuffer buffer = ByteBuffer.allocate(16384);
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {
            }
            buffer.flip();
            final List<String> lines = StandardCharsets.UTF_8.decode(buffer).toString().lines().toList();
            return sanitizeDiagnostic(String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size())));
        } catch (IOException unavailable) {
            return "<client output unavailable: " + unavailable.getClass().getSimpleName() + ">";
        }
    }

    static String sanitizeDiagnostic(final String text) {
        return text
            .replace(System.getProperty("java.home"), "<java-home>")
            .replace(System.getProperty("user.home"), "<user-home>")
            .replace(System.getProperty("user.dir"), "<working-directory>")
            .replaceAll("(?im)^.*(?:password|passwd|secret|token|credential|authorization|api[_-]?key).*$",
                "<sensitive line redacted>")
            .replaceAll("(?i)https?://[^\\s]+", "<url>")
            .replaceAll("-D([^=\\s]+)=(?:\"[^\"]*\"|[^\\s]+)", "-D$1=<value>")
            .replaceAll("\"(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)[^\"]*\"", "\"<path>\"")
            .replaceAll("'(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)[^']*'", "'<path>'")
            .replaceAll("(?<![A-Za-z0-9])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)[^\\s,;\\]\\)\"']+", "<path>");
    }

    private boolean stopCompiler(final Process process) throws IOException {
        if (!destroyCompiler(process, daemonRegistry)) {
            return false;
        }
        daemonRegistry = null;
        return true;
    }

    @Override
    public void close() throws IOException {
        if (incremental != null) {
            incremental.close();
        }
        if (daemonRegistry != null && !stopCompiler(null)) {
            throw new IOException("Owned Gradle daemon survived cleanup");
        }
    }

    @FunctionalInterface
    interface CreationTimeProbe {
        boolean isReliable(Path directory) throws IOException;
    }

    static final class DaemonRegistry {
        private final Path directory;
        private final Instant created;
        private final Map<Path, Optional<OwnedProcess>> identities = new LinkedHashMap<>();

        DaemonRegistry(final Path directory) throws IOException {
            this(directory, DaemonRegistry::creationTimeIsReliable);
        }

        DaemonRegistry(final Path directory, final CreationTimeProbe creationTimeProbe) throws IOException {
            this.directory = directory;
            final Instant timestamp = Files.readAttributes(directory, BasicFileAttributes.class).creationTime().toInstant();
            this.created = creationTimeProbe.isReliable(directory) && timestamp.isAfter(Instant.EPOCH) ? timestamp : null;
        }

        static void awaitLaunchWindow(final Instant created) throws IOException, InterruptedException {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Instant.now().truncatedTo(ChronoUnit.SECONDS).isAfter(created)) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Cannot launch comparison Gradle daemon: process start clock did not advance past registry creation");
                }
                Thread.sleep(10);
            }
        }

        static boolean creationTimeIsReliable(final Path directory) throws IOException {
            final Path probeDirectory = Files.createTempDirectory(directory, "creation-time-probe-");
            Path probeFile = null;
            try {
                probeFile = Files.createFile(probeDirectory.resolve("probe"));
                final FileTime directoryCreated = Files.readAttributes(probeDirectory, BasicFileAttributes.class)
                    .creationTime();
                final FileTime fileCreated = Files.readAttributes(probeFile, BasicFileAttributes.class).creationTime();
                final FileTime future = FileTime.from(Instant.now().plusSeconds(TimeUnit.DAYS.toSeconds(1)));
                Files.setLastModifiedTime(probeFile, future);
                Files.setLastModifiedTime(probeDirectory, future);
                return directoryCreated.toInstant().isAfter(Instant.EPOCH)
                    && fileCreated.toInstant().isAfter(Instant.EPOCH)
                    && directoryCreated.equals(Files.readAttributes(probeDirectory, BasicFileAttributes.class).creationTime())
                    && fileCreated.equals(Files.readAttributes(probeFile, BasicFileAttributes.class).creationTime());
            } catch (IOException | UnsupportedOperationException unavailable) {
                return false;
            } finally {
                if (probeFile != null) {
                    Files.deleteIfExists(probeFile);
                }
                Files.deleteIfExists(probeDirectory);
            }
        }

        private List<OwnedProcess> ownedDaemons() throws IOException {
            if (created == null) {
                System.err.println("Skipping proof compiler daemon adoption: reliable creation time unavailable");
                return List.of();
            }
            try (var files = Files.walk(directory)) {
                for (final Path file : files.filter(path -> path.getFileName().toString()
                    .matches("daemon-[0-9]+\\.out\\.log")).toList()) {
                    if (!identities.containsKey(file)) {
                        final String name = file.getFileName().toString();
                        final long pid = Long.parseLong(name.substring("daemon-".length(), name.indexOf(".out.log")));
                        try {
                            final Instant logCreated = Files.readAttributes(file, BasicFileAttributes.class)
                                .creationTime().toInstant();
                            identities.put(file, ProcessHandle.of(pid)
                                .flatMap(handle -> OwnedProcess.capture(handle, created, logCreated)));
                        } catch (IOException unavailable) {
                            System.err.println("Skipping proof compiler PID " + pid + ": log creation time unavailable");
                            identities.put(file, Optional.empty());
                        }
                    }
                }
            }
            return identities.values().stream().flatMap(Optional::stream).toList();
        }
    }

    private record OwnedProcess(ProcessHandle handle, Instant started) {
        private static Optional<OwnedProcess> capture(
            final ProcessHandle handle, final Instant notBefore, final Instant notAfter
        ) {
            final Optional<Instant> started = handle.info().startInstant();
            if (started.isEmpty() || notBefore != null && started.orElseThrow().isBefore(notBefore)
                || notAfter != null && started.orElseThrow().isAfter(notAfter)) {
                System.err.println("Skipping proof compiler PID " + handle.pid()
                    + ": start identity unavailable or outside registry/log creation window"
                    + " (started=" + started + ", registry=" + notBefore + ", log=" + notAfter + ")");
                return Optional.empty();
            }
            return Optional.of(new OwnedProcess(handle, started.orElseThrow()));
        }

        private boolean matchesIdentity() {
            return handle.info().startInstant().filter(started::equals).isPresent();
        }

        private boolean isAlive() {
            return handle.isAlive() && matchesIdentity();
        }

        private void destroy() {
            if (handle.isAlive()) {
                if (matchesIdentity()) {
                    handle.destroyForcibly();
                } else {
                    System.err.println("Skipping proof compiler PID " + handle.pid() + ": retained start identity changed or unavailable");
                }
            }
        }
    }

    static boolean destroyCompiler(final Process process, final DaemonRegistry daemonRegistry) throws IOException {
        final java.util.LinkedHashSet<OwnedProcess> handles = new java.util.LinkedHashSet<>();
        if (process != null) {
            process.descendants().forEach(handle -> OwnedProcess.capture(handle, null, null).ifPresent(handles::add));
            OwnedProcess.capture(process.toHandle(), null, null).ifPresent(handles::add);
            handles.forEach(OwnedProcess::destroy);
        }
        for (final OwnedProcess daemon : daemonRegistry.ownedDaemons()) {
            if (daemon.isAlive()) {
                daemon.handle().descendants()
                    .forEach(handle -> OwnedProcess.capture(handle, null, null).ifPresent(handles::add));
            }
            handles.add(daemon);
        }
        handles.forEach(OwnedProcess::destroy);
        boolean interrupted = false;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (handles.stream().anyMatch(OwnedProcess::isAlive) && System.nanoTime() < deadline) {
                handles.forEach(OwnedProcess::destroy);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return handles.stream().noneMatch(OwnedProcess::isAlive);
    }

}

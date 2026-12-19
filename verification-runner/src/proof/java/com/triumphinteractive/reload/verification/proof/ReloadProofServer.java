package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** Owns one directly launched JBR application and every source changed during its proof. */
public final class ReloadProofServer implements AutoCloseable {
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final Process process;
    private final Path stdout;
    private final Path stderr;
    private final int port;
    private final LinkedHashMap<Path, SourceSnapshot> sources = new LinkedHashMap<>();
    private final Set<ProcessHandle> descendants = new LinkedHashSet<>();
    private ClasspathSnapshot classpathSnapshot;
    private Thread shutdownHook;

    ReloadProofServer(final Process process, final Path stdout, final Path stderr, final int port) {
        this.process = process;
        this.stdout = stdout;
        this.stderr = stderr;
        this.port = port;
    }

    public static ReloadProofServer start(
        final Path jbr,
        final List<String> jvmArgs,
        final String main,
        final List<String> appArgs,
        final Path workingDir,
        final Predicate<ReloadProofServer> readyPredicate
    ) throws IOException {
        return start(jbr, jvmArgs, main, appArgs, workingDir, readyPredicate, Duration.ofMinutes(2));
    }

    public static ReloadProofServer start(
        final Path jbr,
        final List<String> jvmArgs,
        final String main,
        final List<String> appArgs,
        final Path workingDir,
        final Predicate<ReloadProofServer> readyPredicate,
        final Duration readyTimeout
    ) throws IOException {
        return startWithSuiteSnapshot(null, jbr, jvmArgs, main, appArgs, workingDir, readyPredicate, readyTimeout);
    }

    // A suite that mutates the classpath before server launch must restore its pre-compiler
    // baseline in its own finally block, including on launch failure.
    static ReloadProofServer startWithSuiteSnapshot(
        final ClasspathSnapshot suiteSnapshot,
        final Path jbr,
        final List<String> jvmArgs,
        final String main,
        final List<String> appArgs,
        final Path workingDir,
        final Predicate<ReloadProofServer> readyPredicate,
        final Duration readyTimeout
    ) throws IOException {
        final String token = UUID.randomUUID().toString().replace("-", "");
        Path stdout = null;
        Path stderr = null;
        try {
            stdout = Files.createTempFile("triumph-proof-" + token, ".out.log");
            stderr = Files.createTempFile("triumph-proof-" + token, ".err.log");
            final List<String> command = new ArrayList<>();
            command.add(jbr.toString());
            command.add("-Dtriumph.proof.token=" + token);
            command.addAll(jvmArgs);
            command.add(main);
            command.addAll(appArgs);
            final ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile());
            final ClasspathSnapshot classpathSnapshot = suiteSnapshot == null
                ? ClasspathSnapshot.capture(jvmArgs, workingDir) : null;
            final Process process = builder.start();
            final ReloadProofServer server = new ReloadProofServer(process, stdout, stderr, findPort(appArgs));
            server.classpathSnapshot = classpathSnapshot;
            server.shutdownHook = new Thread(() -> {
                try {
                    server.restoreSources();
                } catch (IOException ignored) {
                }
            }, "triumph-proof-restore");
            Runtime.getRuntime().addShutdownHook(server.shutdownHook);
            try {
                server.await(readyPredicate, readyTimeout, "application readiness");
                return server;
            } catch (RuntimeException exception) {
                try {
                    server.close();
                } catch (RuntimeException closeFailure) {
                    closeFailure.addSuppressed(exception);
                    throw closeFailure;
                }
                throw new StartupFailedException("application did not become ready", exception);
            }
        } catch (StartupFailedException exception) {
            throw exception;
        } catch (IOException exception) {
            if (stdout != null) {
                Files.deleteIfExists(stdout);
            }
            if (stderr != null) {
                Files.deleteIfExists(stderr);
            }
            throw new StartupFailedException("could not launch application", exception);
        }
    }

    /** Launch or readiness failed after logs and processes were cleaned up. */
    public static final class StartupFailedException extends IOException {
        private static final long serialVersionUID = 1L;

        public StartupFailedException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    public static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(false);
            return socket.getLocalPort();
        }
    }

    public long pid() {
        return process.pid();
    }

    public String httpGet(final String path) throws IOException {
        final ProbeResponse response = httpTry(path);
        if (response.status() != 200) {
            throw new IOException("GET " + path + " returned HTTP " + response.status() + ": " + response.body());
        }
        return response.body();
    }

    URI endpoint(final String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    public ProbeResponse httpTry(final String path) throws IOException {
        return httpTry(path, 2_000, 20_000);
    }

    public ProbeResponse httpTry(final String path, final int connectTimeoutMs, final int readTimeoutMs)
        throws IOException {
        final URL url = endpoint(path).toURL();
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Connection", "close");
        connection.setRequestProperty("Cache-Control", "no-cache, no-store");
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setConnectTimeout(connectTimeoutMs);
        connection.setReadTimeout(readTimeoutMs);
        try {
            final int status = connection.getResponseCode();
            final java.io.InputStream stream = status >= 400
                ? connection.getErrorStream()
                : connection.getInputStream();
            try (stream) {
                final byte[] bytes = stream == null ? new byte[0] : stream.readAllBytes();
                final long receivedAt = System.nanoTime();
                final long declared = connection.getContentLengthLong();
                if (declared >= 0 && declared != bytes.length) {
                    throw new IOException("Incomplete response from " + path);
                }
                // Reject malformed UTF-8 instead of silently replacing bytes or trimming the payload.
                final String body = StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                return new ProbeResponse(status, body, receivedAt);
            }
        } finally {
            connection.disconnect();
        }
    }

    public String awaitHttp(final String path, final Predicate<String> predicate, final Duration timeout) {
        return awaitResponse(path, predicate, timeout).body();
    }

    ProbeResponse awaitResponse(final String path, final Predicate<String> predicate, final Duration timeout) {
        final ProbeResponse[] result = {null};
        final long deadline = System.nanoTime() + timeout.toNanos();
        await(server -> {
            try {
                final ProbeResponse response = server.httpTry(path);
                if (response.status() == 200 && response.receivedAt() <= deadline && predicate.test(response.body())) {
                    result[0] = response;
                    return true;
                }
            } catch (IOException ignored) {
                // A disconnected request never establishes visibility.
            }
            return false;
        }, timeout, "HTTP " + path);
        return result[0];
    }

    public String logs() {
        try {
            return Files.readString(stdout, StandardCharsets.UTF_8)
                + System.lineSeparator() + Files.readString(stderr, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("Could not read proof logs", exception);
        }
    }

    /** Byte offset into the target's append-only stdout file. */
    public int logLength() {
        try {
            return Math.toIntExact(Files.size(stdout));
        } catch (IOException exception) {
            throw new IllegalStateException("Could not read proof logs", exception);
        }
    }

    public String logsFrom(final int offset) {
        try (var input = Files.newInputStream(stdout)) {
            input.skipNBytes(Math.max(0, offset));
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("Could not read proof logs", exception);
        }
    }

    public void awaitLog(final Predicate<String> condition, final Duration timeout, final String description) {
        await(server -> condition.test(server.logs()), timeout, description);
    }

    public synchronized void replaceSource(final Path path, final String newContent) throws IOException {
        final Path absolute = path.toAbsolutePath().normalize();
        // A session can edit the same file repeatedly. Never replay intermediate versions on close.
        if (!sources.containsKey(absolute)) {
            sources.put(absolute, new SourceSnapshot(absolute));
        }
        atomicReplace(absolute, newContent.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized void restoreSources() throws IOException {
        IOException failure = null;
        final var snapshots = sources.reversed().values().iterator();
        while (snapshots.hasNext()) {
            try {
                snapshots.next().close();
                snapshots.remove();
            } catch (IOException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    static void atomicReplace(final Path path, final byte[] bytes) throws IOException {
        final Path absolute = path.toAbsolutePath().normalize();
        final Path temporary = Files.createTempFile(absolute.getParent(), ".triumph-proof-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void await(final Predicate<ReloadProofServer> predicate, final Duration timeout, final String description) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        int polls = 0;
        while (System.nanoTime() < deadline) {
            if (polls++ % 8 == 0) {
                descendants.addAll(process.descendants().toList());
            }
            if (!process.isAlive()) {
                throw new IllegalStateException("Process exited before " + description + ". Logs:\n" + logs());
            }
            if (predicate.test(this)) {
                return;
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for " + description, exception);
            }
        }
        throw new IllegalStateException("Timed out waiting for " + description + ". Logs:\n" + logs());
    }

    @Override
    public void close() {
        RuntimeException restoreFailure = null;
        if (!sources.isEmpty()) {
            try {
                logs();
            } catch (RuntimeException exception) {
                restoreFailure = exception;
            }
        }
        RuntimeException terminationFailure;
        try {
            terminationFailure = terminateOwnedProcesses();
        } catch (RuntimeException exception) {
            terminationFailure = exception;
        }
        try {
            restoreFailure = restoreChangedSources(restoreFailure);
        } finally {
            if (terminationFailure != null) {
                if (restoreFailure == null) {
                    restoreFailure = terminationFailure;
                } else {
                    restoreFailure.addSuppressed(terminationFailure);
                }
            }
            if (terminationFailure == null && classpathSnapshot != null) {
                try {
                    classpathSnapshot.restore();
                    classpathSnapshot = null;
                } catch (IOException exception) {
                    final IllegalStateException failure = new IllegalStateException("Classpath restoration failed", exception);
                    if (restoreFailure == null) {
                        restoreFailure = failure;
                    } else {
                        restoreFailure.addSuppressed(failure);
                    }
                }
            }
        }
        if (restoreFailure != null) {
            throw restoreFailure;
        }
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // Shutdown has already started and owns the hook now.
            }
            shutdownHook = null;
        }
    }

    private RuntimeException restoreChangedSources(RuntimeException failure) {
        try {
            restoreSources();
        } catch (IOException exception) {
            final IllegalStateException wrapped = new IllegalStateException("Source restoration failed", exception);
            if (failure == null) {
                failure = wrapped;
            } else {
                failure.addSuppressed(wrapped);
            }
        } catch (RuntimeException exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }
        return failure;
    }

    private RuntimeException terminateOwnedProcesses() {
        descendants.addAll(process.descendants().toList());
        final Set<ProcessHandle> handles = new LinkedHashSet<>(descendants);
        handles.add(process.toHandle());
        handles.forEach(ProcessHandle::destroy);
        final long deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
        while (handles.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
            handles.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        IOException deleteFailure = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                Files.deleteIfExists(stdout);
                Files.deleteIfExists(stderr);
                deleteFailure = null;
                break;
            } catch (IOException exception) {
                deleteFailure = exception;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (deleteFailure != null) {
            // Windows can keep a just-exited child's log handle open briefly; these are temp files.
            stdout.toFile().deleteOnExit();
            stderr.toFile().deleteOnExit();
            System.err.println("proof log still locked, deleting on exit: " + deleteFailure.getMessage());
        }
        if (handles.stream().anyMatch(ProcessHandle::isAlive)) {
            return new IllegalStateException("Run-owned process survived cleanup: " + process.pid());
        }
        return null;
    }

    private static int findPort(final List<String> appArgs) {
        return appArgs.stream()
            .filter(argument -> argument.startsWith("--server.port="))
            .mapToInt(argument -> Integer.parseInt(argument.substring("--server.port=".length())))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("appArgs must include --server.port"));
    }
}

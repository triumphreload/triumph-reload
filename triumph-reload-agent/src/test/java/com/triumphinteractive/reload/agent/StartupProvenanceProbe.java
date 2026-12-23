package com.triumphinteractive.reload.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class StartupProvenanceProbe {
    private StartupProvenanceProbe() { }

    public static void main(final String[] arguments) throws Exception {
        final Path directory = Path.of(System.getProperty("triumph.bootstrap.dir"));
        if (arguments[0].equals("custom") || arguments[0].equals("filesystem")) {
            final Thread contender = new Thread(() -> {
                try { EarlyDefinitions.loader.define(Files.readAllBytes(directory.resolve("second.class")));
                    EarlyDefinitions.loser.complete(null); }
                catch (final Throwable failure) { EarlyDefinitions.loser.complete(failure); }
            }, "contender");
            try {
                contender.start();
                require(EarlyDefinitions.contenderEntered.await(10, TimeUnit.SECONDS), "Contender did not resolve Base");
                EarlyDefinitions.releaseWinner.countDown();
                final Class<?> actual = EarlyDefinitions.winner.get(10, TimeUnit.SECONDS);
                EarlyDefinitions.releaseContender.countDown();
                require(EarlyDefinitions.loser.get(10, TimeUnit.SECONDS) instanceof LinkageError, "Contender must lose");
                require(actual.getMethod("value").invoke(null).equals(1), "Pre-premain winner changed");
                require(DefinedClassBytes.get(actual).isEmpty(), "Rejected contender was incorrectly promoted");
                if (arguments[0].equals("custom")) {
                    require(EarlyDefinitions.appendCalled, "Instrumentation append hook was not exercised");
                }
                require(TriumphAgent.startupEvidenceBlocker().orElseThrow().contains(arguments[0].equals("custom")
                    ? "java.system.class.loader" : "java.nio.file.spi.DefaultFileSystemProvider"),
                    "The blocker must name the startup hook: " + TriumphAgent.startupEvidenceBlocker());
            } finally {
                EarlyDefinitions.releaseWinner.countDown();
                EarlyDefinitions.releaseContender.countDown();
                EarlyDefinitions.thread.join(10_000);
                contender.join(10_000);
            }
        } else if (arguments[0].equals("earlier") || arguments[0].equals("tool-options")) {
            final Class<?> type = new RaceLoader(directory).define(Files.readAllBytes(directory.resolve("first.class")));
            require(type.getMethod("value").invoke(null).equals(2), "The earlier agent did not start");
            require(DefinedClassBytes.get(type).isEmpty(), "An agent that started earlier leaves no trusted evidence");
            final String reason = TriumphAgent.startupEvidenceBlocker().orElseThrow();
            require(reason.contains("another Java agent starts before the Triumph agent"
                + " (-javaagent:earlier.jar=<hidden>). "), reason);
            requireNoSecret(reason, directory);
        } else if (arguments[0].equals("slash-main")) {
            final String reason = TriumphAgent.startupEvidenceBlocker().orElseThrow();
            require(reason.equals("the JVM was not started from a plain main class or an executable jar"), reason);
            require(System.getProperty("sun.java.command").contains(StartupProvenanceTest.SECRET),
                "The command of this JVM must hold the secret that the reason leaves out");
            requireNoSecret(reason, directory);
        } else {
            require(TriumphAgent.startupEvidenceBlocker().isEmpty(),
                "A trusted startup has no blocker: " + TriumphAgent.startupEvidenceBlocker());
            final Class<?> type = new RaceLoader(directory).define(Files.readAllBytes(directory.resolve("first.class")));
            final boolean launcher = arguments[0].equals("launcher");
            require(type.getMethod("value").invoke(null).equals(launcher ? 2 : 1), "Unexpected running body");
            require(java.util.Arrays.equals(Files.readAllBytes(directory.resolve("first.class")),
                DefinedClassBytes.get(type).orElseThrow()), "Recorder must retain the input base");
        }
        System.out.println("STARTUP PASS " + arguments[0]);
    }

    public static final class SystemLoader extends ClassLoader {
        public SystemLoader(final ClassLoader parent) throws Exception {
            super(parent);
            EarlyDefinitions.start();
        }

        public void appendToClassPathForInstrumentation(final String path) {
            EarlyDefinitions.appendCalled = true;
        }
    }

    private static final class EarlyDefinitions {
        private static final CountDownLatch winnerEntered = new CountDownLatch(1);
        private static final CountDownLatch contenderEntered = new CountDownLatch(1);
        private static final CountDownLatch releaseWinner = new CountDownLatch(1);
        private static final CountDownLatch releaseContender = new CountDownLatch(1);
        private static final CompletableFuture<Class<?>> winner = new CompletableFuture<>();
        private static final CompletableFuture<Throwable> loser = new CompletableFuture<>();
        private static RaceLoader loader;
        private static Thread thread;
        private static boolean appendCalled;

        private static void start() throws Exception {
            start(Path.of(System.getProperty("triumph.bootstrap.dir")));
        }

        private static void start(final Path directory) throws Exception {
            loader = new RaceLoader(directory);
            final byte[] first = Files.readAllBytes(directory.resolve("first.class"));
            thread = new Thread(() -> {
                try { winner.complete(loader.define(first)); }
                catch (final Throwable failure) { winner.completeExceptionally(failure); }
            }, "winner");
            thread.setDaemon(true);
            thread.start();
            require(winnerEntered.await(10, TimeUnit.SECONDS), "Winner did not enter pre-premain superclass resolution");
        }
    }

    private static final class RaceLoader extends ClassLoader {
        static { require(registerAsParallelCapable(), "Parallel loader required"); }
        private final Path directory;
        private final ProtectionDomain domain;

        private RaceLoader(final Path directory) throws Exception {
            super(null);
            this.directory = directory;
            domain = new ProtectionDomain(new java.security.CodeSource(directory.toUri().toURL(),
                (java.security.cert.Certificate[]) null), null);
        }

        private Class<?> define(final byte[] bytes) {
            return defineClass("bootstrap.Target", bytes, 0, bytes.length, domain);
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (!name.equals("bootstrap.Base")) { return super.loadClass(name, resolve); }
            try {
                if (Thread.currentThread().getName().equals("winner")) {
                    EarlyDefinitions.winnerEntered.countDown();
                    require(EarlyDefinitions.releaseWinner.await(20, TimeUnit.SECONDS), "Winner release timed out");
                } else if (Thread.currentThread().getName().equals("contender")) {
                    EarlyDefinitions.contenderEntered.countDown();
                    require(EarlyDefinitions.releaseContender.await(20, TimeUnit.SECONDS), "Contender release timed out");
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        final byte[] bytes = Files.readAllBytes(directory.resolve("base.class"));
                        loaded = defineClass(name, bytes, 0, bytes.length, domain);
                    }
                    return loaded;
                }
            } catch (final java.io.IOException | InterruptedException failure) {
                throw new ClassNotFoundException(name, failure);
            }
        }
    }

    public static final class LauncherAgent {
        private LauncherAgent() { }

        public static void premain(final String arguments, final Instrumentation instrumentation) throws Exception {
            agentmain(arguments, instrumentation);
        }

        public static void agentmain(final String arguments, final Instrumentation instrumentation) throws Exception {
            final byte[] changed = Files.readAllBytes(Path.of(System.getProperty("triumph.bootstrap.dir"), "second.class"));
            instrumentation.addTransformer(new ClassFileTransformer() {
                @Override
                public byte[] transform(final ClassLoader loader, final String name, final Class<?> redefined,
                    final ProtectionDomain domain, final byte[] bytes) {
                    return "bootstrap/Target".equals(name) ? changed : null;
                }
            }, false);
        }
    }

    public static final class FileSystemProvider extends java.nio.file.spi.FileSystemProvider {
        private final java.nio.file.spi.FileSystemProvider delegate;

        public FileSystemProvider(final java.nio.file.spi.FileSystemProvider delegate) throws Exception {
            this.delegate = delegate;
            EarlyDefinitions.start(delegate.getFileSystem(java.net.URI.create("file:///"))
                .getPath(System.getProperty("triumph.bootstrap.dir")));
            System.clearProperty("java.nio.file.spi.DefaultFileSystemProvider");
        }

        @Override public String getScheme() { return "file"; }
        @Override public java.nio.file.FileSystem getFileSystem(final java.net.URI uri) {
            return delegate.getFileSystem(uri);
        }
        @Override public java.nio.file.FileSystem newFileSystem(final java.net.URI uri,
            final java.util.Map<String, ?> environment) { throw new UnsupportedOperationException(); }
        @Override public Path getPath(final java.net.URI uri) { return delegate.getPath(uri); }
        @Override public java.nio.channels.SeekableByteChannel newByteChannel(final Path path,
            final java.util.Set<? extends java.nio.file.OpenOption> options,
            final java.nio.file.attribute.FileAttribute<?>... attributes) { throw new UnsupportedOperationException(); }
        @Override public java.nio.file.DirectoryStream<Path> newDirectoryStream(final Path path,
            final java.nio.file.DirectoryStream.Filter<? super Path> filter) { throw new UnsupportedOperationException(); }
        @Override public void createDirectory(final Path path, final java.nio.file.attribute.FileAttribute<?>... attributes) {
            throw new UnsupportedOperationException();
        }
        @Override public void delete(final Path path) { throw new UnsupportedOperationException(); }
        @Override public void copy(final Path source, final Path target, final java.nio.file.CopyOption... options) {
            throw new UnsupportedOperationException();
        }
        @Override public void move(final Path source, final Path target, final java.nio.file.CopyOption... options) {
            throw new UnsupportedOperationException();
        }
        @Override public boolean isSameFile(final Path first, final Path second) { throw new UnsupportedOperationException(); }
        @Override public boolean isHidden(final Path path) { throw new UnsupportedOperationException(); }
        @Override public java.nio.file.FileStore getFileStore(final Path path) { throw new UnsupportedOperationException(); }
        @Override public void checkAccess(final Path path, final java.nio.file.AccessMode... modes) {
            throw new UnsupportedOperationException();
        }
        @Override public <V extends java.nio.file.attribute.FileAttributeView> V getFileAttributeView(final Path path,
            final Class<V> type, final java.nio.file.LinkOption... options) { throw new UnsupportedOperationException(); }
        @Override public <A extends java.nio.file.attribute.BasicFileAttributes> A readAttributes(final Path path,
            final Class<A> type, final java.nio.file.LinkOption... options) { throw new UnsupportedOperationException(); }
        @Override public java.util.Map<String, Object> readAttributes(final Path path, final String attributes,
            final java.nio.file.LinkOption... options) { throw new UnsupportedOperationException(); }
        @Override public void setAttribute(final Path path, final String attribute, final Object value,
            final java.nio.file.LinkOption... options) { throw new UnsupportedOperationException(); }
    }

    /** The reason is repeated in reload results and in the browser, so it must hold nothing confidential. */
    private static void requireNoSecret(final String reason, final Path directory) {
        require(!reason.contains(StartupProvenanceTest.SECRET) && !reason.contains("token=")
            && !reason.contains("api-key") && !reason.contains(directory.toString()),
            "The reason repeats an agent option, an application argument, or a path: " + reason);
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) { throw new AssertionError(message); }
    }
}

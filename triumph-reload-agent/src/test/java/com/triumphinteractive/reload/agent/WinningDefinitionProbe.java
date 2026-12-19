package com.triumphinteractive.reload.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class WinningDefinitionProbe {
    private WinningDefinitionProbe() { }

    public static void premain(final String arguments, final Instrumentation instrumentation) throws Exception {
        final Path directory = Files.createTempDirectory("winning-definition");
        try {
            final boolean metadata = arguments != null;
            final byte[] initial = metadata ? enclosing(compile(directory, 1), "first") : compile(directory, 1);
            final byte[] first = "deprecated".equals(arguments) ? deprecated(initial, true) : initial;
            final byte[] second = !metadata ? compile(directory, 2) : switch (arguments) {
                case "deprecated" -> deprecated(first, false);
                case "nest-omission" -> metadata(first, false);
                default -> enclosing(first, "second");
            };
            final Loader loader = new Loader();
            final CountDownLatch beforeInstall = new CountDownLatch(1);
            final CountDownLatch releaseFirst = new CountDownLatch(1);
            final CountDownLatch afterRecorder = new CountDownLatch(1);
            final CountDownLatch releaseSecond = new CountDownLatch(1);
            final ClassFileTransformer predecessor = pause(loader, beforeInstall, releaseFirst, "definition-A");
            final ClassFileTransformer successor = pause(loader, afterRecorder, releaseSecond, "definition-B");
            instrumentation.addTransformer(predecessor, false);
            final CompletableFuture<Class<?>> winner = new CompletableFuture<>();
            final CompletableFuture<Throwable> loser = new CompletableFuture<>();
            final Thread firstThread = new Thread(() -> {
                try { winner.complete(loader.define(first)); }
                catch (final Throwable failure) { winner.completeExceptionally(failure); }
            }, "definition-A");
            final Thread secondThread = new Thread(() -> {
                try { loader.define(second); loser.complete(null); }
                catch (final Throwable failure) { loser.complete(failure); }
            }, "definition-B");
            try {
                firstThread.start();
                require(beforeInstall.await(10, TimeUnit.SECONDS), "A did not reach predecessor");
                TriumphAgent.premain(null, instrumentation);
                instrumentation.addTransformer(successor, false);
                secondThread.start();
                require(afterRecorder.await(10, TimeUnit.SECONDS), "B did not reach successor");
                releaseFirst.countDown();
                final Class<?> actual = winner.get(10, TimeUnit.SECONDS);
                loader.define(Files.readAllBytes(directory.resolve("Contender$Peer.class")));
                final var enclosingBefore = actual.getEnclosingMethod();
                final var nestBefore = actual.getNestMembers();
                releaseSecond.countDown();
                require(loser.get(10, TimeUnit.SECONDS) instanceof LinkageError, "B must lose with LinkageError");
                require(actual.getMethod("value").invoke(null).equals(1), "A must be the running definition");
                final var retransforms = new java.util.concurrent.atomic.AtomicInteger();
                final ClassFileTransformer observer = new ClassFileTransformer() {
                    @Override
                    public byte[] transform(final ClassLoader definingLoader, final String name,
                        final Class<?> redefined, final ProtectionDomain domain, final byte[] buffer) {
                        if (redefined != null) { retransforms.incrementAndGet(); }
                        return null;
                    }
                };
                instrumentation.addTransformer(observer, true);
                try {
                    require(DefinedClassBytes.get(actual).isEmpty(), "Rejected B bytes must not become A's live evidence");
                } finally {
                    instrumentation.removeTransformer(observer);
                }
                require(retransforms.get() == 0, "Evidence lookup must never retransform");
                require(DefinedClassBytes.get(actual).isEmpty(), "Unknown evidence must remain unknown");
                require(java.util.Objects.equals(enclosingBefore, actual.getEnclosingMethod()), "Enclosing metadata changed");
                require(java.util.Arrays.equals(nestBefore, actual.getNestMembers()), "Nest metadata changed");
                final Class<?> normal = new Loader().define(first);
                require(DefinedClassBytes.get(normal).isEmpty(), "Preceding agent makes all recorder evidence unknown");
                for (final String method : new String[] {"<clinit>", null}) {
                    final byte[] definition = enclosing(first, method);
                    final Class<?> nested = new Loader().define(definition);
                    require(DefinedClassBytes.get(nested).isEmpty(), "Preceding agent cannot establish sole definition");
                }
                System.out.println("WINNER PASS: A=1 B=LinkageError evidence=UNKNOWN metadata=unchanged");
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
                firstThread.join(10_000);
                if (secondThread.getState() != Thread.State.NEW) { secondThread.join(10_000); }
                instrumentation.removeTransformer(successor);
                instrumentation.removeTransformer(predecessor);
            }
        } finally {
            try (var files = Files.walk(directory)) {
                for (final Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    private static ClassFileTransformer pause(final Loader target, final CountDownLatch entered,
        final CountDownLatch release, final String thread) {
        return new ClassFileTransformer() {
            @Override
            public byte[] transform(final ClassLoader loader, final String name, final Class<?> redefined,
                final ProtectionDomain domain, final byte[] buffer) {
                if (loader == target && redefined == null && Thread.currentThread().getName().equals(thread)) {
                    entered.countDown();
                    try { require(release.await(20, TimeUnit.SECONDS), "Definition release timed out"); }
                    catch (final InterruptedException failure) { throw new AssertionError(failure); }
                }
                return null;
            }
        };
    }

    private static byte[] compile(final Path directory, final int value) throws Exception {
        final Path source = directory.resolve("Contender.java");
        Files.writeString(source, "public class Contender { private final String marker = \"instance-constant\"; "
            + "public static int value() { return " + value + "; } public static class Peer {} }");
        require(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", directory.toString(), source.toString()) == 0, "Compilation failed");
        return Files.readAllBytes(directory.resolve("Contender.class"));
    }

    public static int first() { return 1; }

    public static int second() { return 2; }

    private static byte[] metadata(final byte[] bytes, final boolean deprecated) {
        final var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        if (deprecated) { node.access |= org.objectweb.asm.Opcodes.ACC_DEPRECATED; }
        else { node.nestMembers = null; }
        final var writer = new org.objectweb.asm.ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] deprecated(final byte[] bytes, final boolean present) {
        final var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        node.access = present ? node.access | org.objectweb.asm.Opcodes.ACC_DEPRECATED
            : node.access & ~org.objectweb.asm.Opcodes.ACC_DEPRECATED;
        final var writer = new org.objectweb.asm.ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] enclosing(final byte[] bytes, final String method) {
        final var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        node.outerClass = WinningDefinitionProbe.class.getName().replace('.', '/');
        node.outerMethod = method;
        node.outerMethodDesc = method == null ? null : "<clinit>".equals(method) ? "()V" : "()I";
        if (node.innerClasses.isEmpty()) {
            node.innerClasses.add(new org.objectweb.asm.tree.InnerClassNode("Contender", null, null, 0));
        }
        final var writer = new org.objectweb.asm.ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static void require(final boolean value, final String message) {
        if (!value) { throw new AssertionError(message); }
    }

    private static final class Loader extends ClassLoader {
        static { require(registerAsParallelCapable(), "Loader must be parallel capable"); }
        private final ProtectionDomain domain;

        private Loader() throws Exception {
            super(WinningDefinitionProbe.class.getClassLoader());
            domain = new ProtectionDomain(new java.security.CodeSource(Path.of(".").toAbsolutePath().toUri().toURL(),
                (java.security.cert.Certificate[]) null), null);
        }

        private Class<?> define(final byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length, domain);
        }
    }
}

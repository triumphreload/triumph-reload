package com.triumphinteractive.reload.agent;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;

public final class DefinitionLoadingProbe {
    private DefinitionLoadingProbe() { }

    public static void main(final String[] arguments) throws Exception {
        if (arguments[0].equals("winner-race")) { return; }
        if (arguments[0].equals("semantics")) {
            semantics();
            return;
        }
        final int count = Integer.parseInt(arguments[0]);
        measure(count);
        measure(count * 2);
        long first = Long.MAX_VALUE;
        long second = Long.MAX_VALUE;
        final int repetitions = arguments.length > 1 ? 5 : 1;
        for (int iteration = 0; iteration < repetitions; iteration++) {
            // Reclaim previous temporary ClassLoaders outside the timer so the 2x run does not
            // pay a Metaspace GC pause for the preceding 1x run on shared CI runners.
            System.gc();
            first = Math.min(first, measure(count));
            System.gc();
            second = Math.min(second, measure(count * 2));
        }
        System.out.printf("definitions=%d seconds=%.6f definitions=%d seconds=%.6f ratio=%.3f%n",
            count, first / 1e9, count * 2, second / 1e9, (double) second / first);
        if (arguments.length > 1 && second >= first * 3.5) {
            throw new AssertionError("Definition recording must scale below 3.5x for twice as many classes");
        }
    }

    private static void semantics() throws Exception {
        final var lookup = java.lang.invoke.MethodHandles.privateLookupIn(ClassLoader.class,
            java.lang.invoke.MethodHandles.lookup()).findVirtual(ClassLoader.class, "findLoadedClass",
                java.lang.invoke.MethodType.methodType(Class.class, String.class));
        for (final Loader loader : new Loader[] {new Loader(), new SerialLoader()}) {
            final String name = "probe.Semantics";
            final byte[] definition = bytes(name.replace('.', '/'));
            final var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            final var callbacks = new java.util.concurrent.atomic.AtomicInteger();
            final var retransforms = new java.util.concurrent.atomic.AtomicInteger();
            final java.lang.instrument.ClassFileTransformer observer = new java.lang.instrument.ClassFileTransformer() {
                @Override
                public byte[] transform(final ClassLoader definingLoader, final String binaryName,
                    final Class<?> redefined, final ProtectionDomain domain, final byte[] bytes) {
                    if (redefined != null) { retransforms.incrementAndGet(); }
                    if (definingLoader == loader && redefined == null && name.replace('.', '/').equals(binaryName)) {
                        try {
                            final Class<?> loaded = (Class<?>) lookup.invokeExact((ClassLoader) loader, name);
                            if ((loaded == null) != (callbacks.getAndIncrement() == 0)) {
                                throw new AssertionError("Expected null in first definition and live class in duplicate");
                            }
                        } catch (final Throwable problem) {
                            failure.set(problem);
                        }
                    }
                    return null;
                }
            };
            final var instrumentation = InstrumentationHolder.get().orElseThrow();
            instrumentation.addTransformer(observer, false);
            try {
                final Class<?> type = loader.define(definition);
                if (DefinedClassBytes.get(type).isEmpty()) {
                    throw new AssertionError("First definition must be trusted");
                }
                if (retransforms.get() != 0) { throw new AssertionError("Promotion must never retransform"); }
                try {
                    loader.define(definition);
                    throw new AssertionError("Duplicate definition must fail");
                } catch (final LinkageError expected) {
                    if (callbacks.get() != 2 || failure.get() != null) {
                        throw new AssertionError("Transformer lookup semantics failed", failure.get());
                    }
                }
                if (DefinedClassBytes.get(type).isEmpty() || retransforms.get() != 0) {
                    throw new AssertionError("Rejected duplicate of an already loaded class must preserve its base");
                }
                synchronized (loader.loadingLock(name)) {
                    final var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try { return (Class<?>) lookup.invokeExact((ClassLoader) loader, name); }
                        catch (final Throwable problem) { throw new AssertionError(problem); }
                    });
                    if (result.get(5, java.util.concurrent.TimeUnit.SECONDS) != type) {
                        throw new AssertionError("Lookup did not return defined class");
                    }
                }
                Class.forName("java.lang.String", false, loader);
                try {
                    final Class<?> delegated = (Class<?>) lookup.invokeExact((ClassLoader) loader, "java.lang.String");
                    if (delegated != String.class || delegated.getClassLoader() == loader) {
                        throw new AssertionError("Initiating-loader result must retain defining-loader filter");
                    }
                } catch (final Throwable problem) {
                    throw new AssertionError(problem);
                }
            } finally {
                instrumentation.removeTransformer(observer);
            }
        }
        System.out.println("SEMANTICS PASS: first=null duplicate=defined delegated=parent loader-lock=not-acquired");
    }

    static long measure(final int count) throws Exception {
        final byte[][] definitions = new byte[count][];
        for (int index = 0; index < count; index++) {
            definitions[index] = bytes("probe/Type" + index);
        }
        final Loader loader = new Loader();
        final long start = System.nanoTime();
        for (final byte[] definition : definitions) {
            loader.define(definition);
        }
        return System.nanoTime() - start;
    }

    static byte[] bytes(final String name) throws Exception {
        final var buffer = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(buffer)) {
            output.writeInt(0xcafebabe);
            output.writeShort(0);
            output.writeShort(61);
            output.writeShort(5);
            output.writeByte(1);
            output.writeUTF(name);
            output.writeByte(7);
            output.writeShort(1);
            output.writeByte(1);
            output.writeUTF("java/lang/Object");
            output.writeByte(7);
            output.writeShort(3);
            output.writeShort(0x21);
            output.writeShort(2);
            output.writeShort(4);
            output.writeShort(0);
            output.writeShort(0);
            output.writeShort(0);
            output.writeShort(0);
        }
        return buffer.toByteArray();
    }

    static class Loader extends ClassLoader {
        static { registerAsParallelCapable(); }
        private final ProtectionDomain domain;

        Loader() throws Exception {
            super(null);
            domain = new ProtectionDomain(new CodeSource(Path.of(".").toAbsolutePath().toUri().toURL(),
                (Certificate[]) null), null);
        }

        Class<?> define(final byte[] bytes) {
            final String name = new String(bytes, 13, (bytes[11] & 255) * 256 + (bytes[12] & 255),
                java.nio.charset.StandardCharsets.UTF_8).replace('/', '.');
            return defineClass(name, bytes, 0, bytes.length, domain);
        }

        Object loadingLock(final String name) {
            return getClassLoadingLock(name);
        }
    }

    static final class SerialLoader extends Loader {
        SerialLoader() throws Exception { }
    }
}

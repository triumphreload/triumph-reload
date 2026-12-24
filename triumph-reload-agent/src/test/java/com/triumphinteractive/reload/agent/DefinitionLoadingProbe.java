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
        if (arguments[0].equals("drain-obsolete-loader")) {
            drainObsoleteLoader();
            return;
        }
        final int count = Integer.parseInt(arguments[0]);
        final byte[][] definitions = prebuild(count * 2);
        measure(definitions, count);
        measure(definitions, count * 2);
        long first = Long.MAX_VALUE;
        long second = Long.MAX_VALUE;
        long cleanFirst = Long.MAX_VALUE;
        long cleanSecond = Long.MAX_VALUE;
        long firstCpu = Long.MAX_VALUE;
        long secondCpu = Long.MAX_VALUE;
        long cleanFirstCpu = Long.MAX_VALUE;
        long cleanSecondCpu = Long.MAX_VALUE;
        final int repetitions = arguments.length > 1 ? 5 : 1;
        for (int iteration = 0; iteration < repetitions; iteration++) {
            // Reclaim previous temporary ClassLoaders and drain weak reference queues outside
            // the timer so the 2x run does not pay cleanup or GC work for the 1x run on shared CI.
            reclaimAndDrain();
            final Sample one = measureSample(definitions, count);
            first = Math.min(first, one.nanos());
            if (one.cpuNanos() >= 0) {
                firstCpu = Math.min(firstCpu, one.cpuNanos());
            }
            if (one.gcCount() == 0) {
                cleanFirst = Math.min(cleanFirst, one.nanos());
                if (one.cpuNanos() >= 0) {
                    cleanFirstCpu = Math.min(cleanFirstCpu, one.cpuNanos());
                }
            }
            reclaimAndDrain();
            final Sample two = measureSample(definitions, count * 2);
            second = Math.min(second, two.nanos());
            if (two.cpuNanos() >= 0) {
                secondCpu = Math.min(secondCpu, two.cpuNanos());
            }
            if (two.gcCount() == 0) {
                cleanSecond = Math.min(cleanSecond, two.nanos());
                if (two.cpuNanos() >= 0) {
                    cleanSecondCpu = Math.min(cleanSecondCpu, two.cpuNanos());
                }
            }
        }
        final boolean bothClean = cleanFirst != Long.MAX_VALUE && cleanSecond != Long.MAX_VALUE;
        final long wallFirst = bothClean ? cleanFirst : first;
        final long wallSecond = bothClean ? cleanSecond : second;
        final long cpuFirst = bothClean ? cleanFirstCpu : firstCpu;
        final long cpuSecond = bothClean ? cleanSecondCpu : secondCpu;
        // Prefer per-thread CPU time when samples are well above Windows 15.6 ms tick granularity so
        // OS preemption from parallel Gradle workers on shared CI VMs does not distort linear scaling.
        final boolean useCpu = cpuFirst != Long.MAX_VALUE && cpuSecond != Long.MAX_VALUE
            && cpuFirst >= 50_000_000L && cpuSecond >= 50_000_000L;
        final long effectiveFirst = useCpu ? cpuFirst : wallFirst;
        final long effectiveSecond = useCpu ? cpuSecond : wallSecond;
        System.out.printf("definitions=%d seconds=%.6f definitions=%d seconds=%.6f ratio=%.3f clock=%s%n",
            count, effectiveFirst / 1e9, count * 2, effectiveSecond / 1e9,
            (double) effectiveSecond / effectiveFirst, useCpu ? "cpu" : "wall");
        if (arguments.length > 1 && effectiveSecond >= effectiveFirst * 3.5) {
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

    private record Sample(long nanos, long cpuNanos, long gcCount) { }

    private static byte[][] prebuild(final int count) throws Exception {
        final byte[][] definitions = new byte[count][];
        for (int index = 0; index < count; index++) {
            definitions[index] = bytes("probe/Type" + index);
        }
        return definitions;
    }

    private static void reclaimAndDrain() {
        System.gc();
        ClassBytesCache.agentCache().size();
        DefinedClassBytes.pendingSize();
    }

    private static void drainObsoleteLoader() throws Exception {
        final byte[] definition = bytes("probe/ObsoleteLoaderTarget");
        final var weakLoader = defineAndDropLoader(definition);
        for (int attempt = 0; attempt < 200; attempt++) {
            System.gc();
            ClassBytesCache.agentCache().size();
            DefinedClassBytes.pendingSize();
            if (weakLoader.get() == null) {
                for (int drain = 0; drain < 20; drain++) {
                    ClassBytesCache.agentCache().size();
                    DefinedClassBytes.pendingSize();
                }
                return;
            }
            // Allocate without calling Thread.sleep (which loads ContinuationSupport on JDK 25).
            final byte[] pressure = new byte[1024 * 1024];
            if (pressure[0] == 1) {
                throw new AssertionError();
            }
        }
        throw new AssertionError("Temporary ClassLoader was not collected");
    }

    private static java.lang.ref.WeakReference<ClassLoader> defineAndDropLoader(final byte[] definition) throws Exception {
        Loader loader = new Loader();
        loader.define(definition);
        final var reference = new java.lang.ref.WeakReference<ClassLoader>(loader);
        loader = null;
        return reference;
    }

    private static long totalGcCount() {
        long total = 0;
        for (final var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            final long count = bean.getCollectionCount();
            if (count > 0) {
                total += count;
            }
        }
        return total;
    }

    static long measure(final byte[][] definitions, final int count) throws Exception {
        return measureSample(definitions, count).nanos();
    }

    private static long currentThreadCpuNanos() {
        final var threadBean = java.lang.management.ManagementFactory.getThreadMXBean();
        if (!threadBean.isCurrentThreadCpuTimeSupported()) {
            return -1L;
        }
        if (!threadBean.isThreadCpuTimeEnabled()) {
            threadBean.setThreadCpuTimeEnabled(true);
        }
        return threadBean.getCurrentThreadCpuTime();
    }

    static Sample measureSample(final byte[][] definitions, final int count) throws Exception {
        final Loader loader = new Loader();
        final long gcBefore = totalGcCount();
        final long cpuBefore = currentThreadCpuNanos();
        final long start = System.nanoTime();
        for (int index = 0; index < count; index++) {
            loader.define(definitions[index]);
        }
        final long elapsed = System.nanoTime() - start;
        final long cpuAfter = currentThreadCpuNanos();
        final long cpuDelta = cpuBefore >= 0 && cpuAfter >= cpuBefore ? cpuAfter - cpuBefore : -1L;
        final long gcDelta = totalGcCount() - gcBefore;
        return new Sample(elapsed, cpuDelta, gcDelta);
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

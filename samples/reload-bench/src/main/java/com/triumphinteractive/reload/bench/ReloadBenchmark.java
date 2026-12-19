package com.triumphinteractive.reload.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import com.triumphinteractive.reload.agent.RedefinitionResult;
import com.triumphinteractive.reload.agent.RedefinitionService;
import com.triumphinteractive.reload.engine.CompilationResult;
import com.triumphinteractive.reload.engine.EngineConfig;
import com.triumphinteractive.reload.engine.IncrementalCompiler;
import com.triumphinteractive.reload.engine.ReloadEngine;
import com.triumphinteractive.reload.engine.ReloadOutcome;

/** Measures steady-state method-body reload latency for a long-lived {@link BenchTarget} instance. */
public final class ReloadBenchmark {
    private static final int DEFAULT_ITERATIONS = 50;
    private static final int DEFAULT_WARMUP = 10;
    private static final String TARGET_BINARY_NAME = "com.triumphinteractive.reload.bench.BenchTarget";
    private static final Path DEFAULT_REPORT = Path.of(
        "samples", "reload-bench", "build", "reports", "reload-bench.csv");

    private ReloadBenchmark() {
    }

    /**
     * Runs the benchmark.
     *
     * @param args {@code --iterations}, {@code --warmup}, and {@code --out} options
     * @throws IOException when benchmark sources or the CSV report cannot be read or written
     */
    public static void main(final String[] args) throws IOException {
        final BenchmarkOptions options = BenchmarkOptions.parse(args);
        final int exitCode = run(options);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    private static int run(final BenchmarkOptions options) throws IOException {
        final Path sourceRoot = Path.of("samples", "reload-bench", "src", "main", "java")
            .toAbsolutePath().normalize();
        final Path targetSource = sourceRoot.resolve("com/triumphinteractive/reload/bench/BenchTarget.java");
        final Path outputDirectory = Path.of("samples", "reload-bench", "build", "classes", "java", "main")
            .toAbsolutePath().normalize();
        final byte[] originalSource = Files.readAllBytes(targetSource);
        final Path targetClassFile = outputDirectory.resolve("com/triumphinteractive/reload/bench/BenchTarget.class");
        final byte[] originalClassBytes = Files.readAllBytes(targetClassFile);
        final BenchTarget target = new BenchTarget();
        final ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(sourceRoot), outputDirectory, Duration.ofMillis(1), Duration.ofMillis(1),
                BenchTarget.class.getClassLoader()),
            new SilentReloadListener());
        final IncrementalCompiler compiler = new IncrementalCompiler();
        final RedefinitionService redefinitionService = new RedefinitionService();
        final List<Sample> samples = new ArrayList<>();
        int postWarmupFailures = 0;
        final Path compileDirectory = Files.createTempDirectory("triumph-reload-bench-");

        try (var directLoader = new java.net.URLClassLoader(new java.net.URL[] {compileDirectory.toUri().toURL()}, null)) {
            for (int iteration = 1; iteration <= options.iterations(); iteration++) {
                Files.writeString(targetSource, targetSource(iteration), StandardCharsets.UTF_8);

                final CompilationResult compilation = compiler.compile(List.of(targetSource), compileDirectory);
                final long totalStartedAt = System.nanoTime();
                final ReloadOutcome outcome = engine.reloadNow(List.of(targetSource));
                final double totalMillis = nanosToMillis(System.nanoTime() - totalStartedAt);
                final int observedValue = target.value();
                final boolean correct = outcome.applied() && observedValue == iteration;
                final double compileMillis = durationToMillis(compilation.duration());
                final double redefineMillis = directRedefinitionMillis(compilation, redefinitionService, directLoader);

                samples.add(new Sample(iteration, "total", totalMillis, correct));
                samples.add(new Sample(iteration, "compile", compileMillis, correct));
                samples.add(new Sample(iteration, "redefine", redefineMillis, correct));
                if (iteration > options.warmup() && !correct) {
                    postWarmupFailures++;
                }
            }
        } finally {
            Files.write(targetSource, originalSource);
            Files.write(targetClassFile, originalClassBytes);
            deleteDirectory(compileDirectory);
            engine.close();
        }

        writeCsv(options.output(), samples);
        printProvenance(options);
        printSummary(samples, options.warmup(), postWarmupFailures);
        System.out.println("Phase notes: compile is a separate IncrementalCompiler invocation; redefine is a "
            + "separate RedefinitionService invocation on an isolated target after the full ReloadEngine pipeline.");
        System.out.println("CSV: " + publicationSafePath(options.output()));
        return postWarmupFailures == 0 ? 0 : 1;
    }

    private static void printProvenance(final BenchmarkOptions options) {
        System.out.printf("Command: ReloadBenchmark --iterations %d --warmup %d --out %s%n",
            options.iterations(), options.warmup(), publicationSafePath(options.output()));
        System.out.printf("Environment: OS %s %s; Java %s %s%n",
            System.getProperty("os.name"), System.getProperty("os.version"),
            System.getProperty("java.vendor"), System.getProperty("java.version"));
        System.out.println("Method: iterations 1-" + options.warmup() + " are warmup; retained samples use "
            + "nearest-rank higher percentiles.");
        System.out.println("Boundary: total measures ReloadEngine.reloadNow only; compile and redefine are separate "
            + "invocations; source writes and setup compilation are excluded.");
    }

    private static String publicationSafePath(final Path path) {
        final Path absolutePath = path.toAbsolutePath().normalize();
        final Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        if (absolutePath.startsWith(workingDirectory)) {
            return workingDirectory.relativize(absolutePath).toString().replace('\\', '/');
        }
        final Path fileName = absolutePath.getFileName();
        return "<external>/" + (fileName == null ? "output.csv" : fileName);
    }

    private static double directRedefinitionMillis(
        final CompilationResult compilation,
        final RedefinitionService redefinitionService,
        final ClassLoader directLoader
    ) {
        final byte[] bytes = compilation.classBytes().get(TARGET_BINARY_NAME);
        if (!compilation.success() || bytes == null) {
            return Double.NaN;
        }
        final Class<?> directTarget;
        try {
            directTarget = Class.forName(TARGET_BINARY_NAME, false, directLoader);
        } catch (final ClassNotFoundException failure) {
            throw new IllegalStateException(failure);
        }
        final long startedAt = System.nanoTime();
        final RedefinitionResult result = redefinitionService.redefine(Map.of(directTarget, bytes));
        if (!result.success()) {
            return Double.NaN;
        }
        return nanosToMillis(System.nanoTime() - startedAt);
    }

    private static String targetSource(final int value) {
        return """
            package com.triumphinteractive.reload.bench;

            /** A minimal target whose method body is redefined during the reload benchmark. */
            public final class BenchTarget {
                /** Returns the value installed by the current method body. */
                public int value() {
                    return %d;
                }
            }
            """.formatted(value);
    }

    private static void writeCsv(final Path output, final List<Sample> samples) throws IOException {
        final Path parent = output.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final List<String> lines = new ArrayList<>();
        lines.add("iteration,phase,millis,correct");
        for (final Sample sample : samples) {
            lines.add(String.format(Locale.ROOT, "%d,%s,%.6f,%s", sample.iteration(), sample.phase(),
                sample.millis(), sample.correct()));
        }
        Files.write(output, lines, StandardCharsets.UTF_8);
    }

    private static void printSummary(final List<Sample> samples, final int warmup, final int failures) {
        System.out.println("Warm reload latency summary (post-warmup samples)");
        System.out.println("phase      count      min      p50      p90      p99      max     mean ms");
        for (final String phase : List.of("total", "compile", "redefine")) {
            final List<Double> values = samples.stream()
                .filter(sample -> sample.iteration() > warmup && sample.phase().equals(phase))
                .map(Sample::millis)
                .filter(Double::isFinite)
                .toList();
            final Statistics statistics = Statistics.of(values);
            System.out.printf(Locale.ROOT, "%-9s %5d %8.3f %8.3f %8.3f %8.3f %8.3f %8.3f%n",
                phase, statistics.count(), statistics.min(), statistics.p50(), statistics.p90(), statistics.p99(),
                statistics.max(), statistics.mean());
        }
        System.out.println("correctness failures (post-warmup): " + failures);
    }

    private static double durationToMillis(final Duration duration) {
        return nanosToMillis(duration.toNanos());
    }

    private static double nanosToMillis(final long nanos) {
        return nanos / 1_000_000.0D;
    }

    private static void deleteDirectory(final Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private record Sample(int iteration, String phase, double millis, boolean correct) {
        private Sample {
            phase = Objects.requireNonNull(phase, "phase");
        }
    }

    private record Statistics(int count, double min, double p50, double p90, double p99, double max, double mean) {
        private static Statistics of(final List<Double> values) {
            if (values.isEmpty()) {
                return new Statistics(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            }
            final List<Double> sorted = values.stream().sorted().toList();
            return new Statistics(sorted.size(), sorted.getFirst(), percentile(sorted, 0.50D), percentile(sorted, 0.90D),
                percentile(sorted, 0.99D), sorted.getLast(), values.stream().mapToDouble(Double::doubleValue).average()
                    .orElseThrow());
        }

        private static double percentile(final List<Double> sorted, final double percentile) {
            final int index = Math.max(0, (int) Math.ceil(percentile * sorted.size()) - 1);
            return sorted.get(index);
        }
    }

    private record BenchmarkOptions(int iterations, int warmup, Path output) {
        private BenchmarkOptions {
            if (iterations <= 0) {
                throw new IllegalArgumentException("--iterations must be positive");
            }
            if (warmup < 0 || warmup >= iterations) {
                throw new IllegalArgumentException("--warmup must be non-negative and smaller than --iterations");
            }
            output = Objects.requireNonNull(output, "output").toAbsolutePath().normalize();
        }

        private static BenchmarkOptions parse(final String[] args) {
            int iterations = DEFAULT_ITERATIONS;
            int warmup = DEFAULT_WARMUP;
            Path output = DEFAULT_REPORT;
            for (int index = 0; index < args.length; index += 2) {
                if (index + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for " + args[index]);
                }
                switch (args[index]) {
                    case "--iterations" -> iterations = Integer.parseInt(args[index + 1]);
                    case "--warmup" -> warmup = Integer.parseInt(args[index + 1]);
                    case "--out" -> output = Path.of(args[index + 1]);
                    default -> throw new IllegalArgumentException("Unknown option: " + args[index]);
                }
            }
            return new BenchmarkOptions(iterations, warmup, output);
        }
    }

    private static final class SilentReloadListener implements com.triumphinteractive.reload.core.ReloadListener {
    }
}

package com.triumphinteractive.reload.verification.proof;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DevtoolsMeasurementProofTest {
    @Test
    void measuresDevtoolsAndTriumphHttpReloads() throws Exception {
        final String configuredJbr = System.getProperty("triumph.jbrJava", "");
        assertTrue(!configuredJbr.isBlank() && Files.isRegularFile(Path.of(configuredJbr)),
            "No JBR toolchain was resolved");
        final int warmup = Integer.getInteger("triumph.devtoolsWarmup", 2);
        final int iterations = Integer.getInteger("triumph.devtoolsIterations", 8);
        final List<String> rows = new ArrayList<>();
        rows.add("configuration,mode,phase,iteration,milliseconds");
        measureDevtools(warmup, iterations, rows);
        measureTriumph(warmup, iterations, false, rows);
        measureTriumph(warmup, iterations, true, rows);
        final long measured = rows.stream().skip(1).filter(line -> line.contains(",measured,")).count();
        assertEquals(3L * iterations, measured);
        final Path report = repo().resolve("samples/devtools-baseline/build/reports/reload-comparison.csv");
        Files.createDirectories(report.getParent());
        Files.write(report, rows, StandardCharsets.UTF_8);
    }

    private static void measureDevtools(final int warmup, final int iterations, final List<String> rows) throws Exception {
        final Path source = repo().resolve(
            "samples/devtools-baseline/src/main/java/com/triumphinteractive/reload/samples/devtools/MessageService.java");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String classpath = Files.readString(Path.of(System.getProperty("triumph.devtoolsClasspath")), StandardCharsets.UTF_8);
        final Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        try {
            final int port = ReloadProofServer.freePort();
            try (ReloadProofServer server = ReloadProofServer.start(java, List.of("-cp", classpath),
                System.getProperty("triumph.devtoolsMain"), List.of("--server.port=" + port), repo(),
                candidate -> responds(candidate, "/", "devtools-v1"))) {
                for (int iteration = 1; iteration <= warmup + iterations; iteration++) {
                    final String expected = "devtools-java-proof-" + iteration;
                    final long started = System.nanoTime();
                    server.replaceSource(source, baseline.replace("return \"devtools-v1\";", "return \"" + expected + "\";"));
                    compileDevtools(source, classpath);
                    final ProbeResponse response = server.awaitResponse("/", expected::equals, Duration.ofSeconds(45));
                    addRow(rows, "DevTools", "body", warmup, iteration, started, response.receivedAt());
                }
            }
        } finally {
            ReloadProofServer.atomicReplace(source, baseline.getBytes(StandardCharsets.UTF_8));
            compileDevtools(source, classpath);
        }
    }

    private static void measureTriumph(
        final int warmup,
        final int iterations,
        final boolean structural,
        final List<String> rows
    ) throws Exception {
        final Path source = repo().resolve(
            "samples/spring-sample/src/main/java/com/triumphinteractive/reload/samples/spring/MessageService.java");
        final String baseline = Files.readString(source, StandardCharsets.UTF_8);
        final String classpath = Files.readString(Path.of(System.getProperty("triumph.springClasspath")), StandardCharsets.UTF_8);
        final List<String> jvmArgs = List.of("-XX:+AllowEnhancedClassRedefinition",
            "-javaagent:" + System.getProperty("triumph.agentJar"), "-cp", classpath);
        try (ReloadProofServer server = ReloadProofServer.start(Path.of(System.getProperty("triumph.jbrJava")), jvmArgs,
            System.getProperty("triumph.springMain"), List.of("--server.port=" + ReloadProofServer.freePort()), repo(),
            candidate -> candidate.logs().contains("Triumph Reload Spring sample is running")
                && responds(candidate, "/", "spring-v1"))) {
            for (int iteration = 1; iteration <= warmup + iterations; iteration++) {
                final String expected = "triumph-java-proof-" + (structural ? "structural-" : "body-") + iteration;
                final String method = "structuralValue" + iteration;
                final String changed = structural
                    ? baseline.replace("public class MessageService {",
                            "public class MessageService {\n    public String " + method + "() {\n        return \""
                                + expected + "\";\n    }")
                        .replace("return \"spring-v1\";", "return " + method + "();")
                    : baseline.replace("return \"spring-v1\";", "return \"" + expected + "\";");
                final long started = System.nanoTime();
                server.replaceSource(source, changed);
                final ProbeResponse response = server.awaitResponse("/", expected::equals, Duration.ofSeconds(45));
                addRow(rows, "Triumph", structural ? "structural" : "body", warmup, iteration, started, response.receivedAt());
            }
        } finally {
            ReloadProofServer.atomicReplace(source, baseline.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void compileDevtools(final Path source, final String classpath) {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "A JDK is required");
        final Path output = repo().resolve("samples/devtools-baseline/build/classes/java/main");
        assertEquals(0, compiler.run(null, null, null, "-encoding", "UTF-8", "-classpath", classpath,
            "-d", output.toString(), source.toString()));
    }

    private static boolean responds(final ReloadProofServer server, final String path, final String expected) {
        try {
            return expected.equals(server.httpGet(path));
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    private static void addRow(
        final List<String> rows,
        final String configuration,
        final String mode,
        final int warmup,
        final int iteration,
        final long started,
        final long receivedAt
    ) {
        final String phase = iteration <= warmup ? "warmup" : "measured";
        final int sample = iteration <= warmup ? iteration : iteration - warmup;
        final double millis = (receivedAt - started) / 1_000_000.0;
        rows.add(configuration + "," + mode + "," + phase + "," + sample + ","
            + String.format(java.util.Locale.ROOT, "%.1f", millis));
    }

    private static Path repo() {
        return Path.of(System.getProperty("triumph.repoRoot")).toAbsolutePath().normalize();
    }
}

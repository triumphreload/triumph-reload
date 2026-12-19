package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AuxiliaryProofTest {
    @Test
    void engineStockEnhancedAndPrivacyRunnerPasses() throws Exception {
        final String jbr = System.getProperty("triumph.jbrJava", "");
        assertTrue(!jbr.isBlank() && Files.isRegularFile(Path.of(jbr)), "No JBR toolchain was resolved");
        final Path runtimeJava = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        final Process process = new ProcessBuilder(runtimeJava.toString(), "-cp", System.getProperty("java.class.path"),
            "com.triumphinteractive.reload.verification.RunnerMain", "run", "--root", repo().toString(),
            "--jbr", jbr, "--skip-gradle").redirectErrorStream(true).start();
        final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        assertTrue(output.contains("PASS | Stock Tier 1.5 engine"), output);
        assertTrue(output.contains("PASS | Enhanced Tier 1.5 engine"), output);
        assertTrue(output.contains("PASS | Publication privacy"), output);
    }

    @Test
    void reloadBenchmarkCsvIsCompleteAndCorrect() throws Exception {
        final Path csv = repo().resolve("samples/reload-bench/build/reports/reload-bench.csv");
        final List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        assertEquals("iteration,phase,millis,correct", lines.get(0));
        assertEquals(151, lines.size(), "header plus 150 rows");
        int postWarmupTotals = 0;
        final Set<String> combinations = new HashSet<>();
        for (String line : lines.subList(1, lines.size())) {
            final String[] fields = line.split(",", -1);
            assertEquals(4, fields.length, line);
            final int iteration = Integer.parseInt(fields[0]);
            final String phase = fields[1];
            assertTrue(iteration >= 1 && iteration <= 50, line);
            assertTrue(Set.of("total", "compile", "redefine").contains(phase), line);
            assertTrue(Double.isFinite(Double.parseDouble(fields[2])), line);
            assertTrue(combinations.add(iteration + "|" + phase), "duplicate " + line);
            assertFalse("false".equals(fields[3]), line);
            if (iteration > 10 && "total".equals(phase)) {
                postWarmupTotals++;
            }
        }
        assertEquals(40, postWarmupTotals);
    }

    @Test
    void jvmtiLimitsAcceptBodyAndEitherRejectOrEnhanceStructure() throws Exception {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "A Java 21 JDK is required");
        final Path root = repo().resolve("verification/jvmti-limits");
        final Path output = Files.createTempDirectory("triumph-jvmti-limits-");
        try {
            final Path agent = Files.createDirectories(output.resolve("agent"));
            final Path v1 = Files.createDirectories(output.resolve("v1"));
            compile(compiler, agent, root.resolve("agent/com/triumphinteractive/reload/verify/ProbeAgent.java"));
            for (String version : List.of("v1", "v2-body-only", "v3-added-method", "v4-added-field")) {
                compile(compiler, Files.createDirectories(output.resolve(version)),
                    root.resolve(version + "/com/triumphinteractive/reload/verify/Target.java"));
            }
            compile(compiler, v1, "-classpath", agent + java.io.File.pathSeparator + v1,
                root.resolve("harness/com/triumphinteractive/reload/verify/LimitProbe.java").toString());
            final Path agentJar = output.resolve("probe-agent.jar");
            createAgentJar(agent, agentJar);
            final Path runtimeJava = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            final Process process = new ProcessBuilder(runtimeJava.toString(), "-javaagent:" + agentJar, "-cp",
                v1 + java.io.File.pathSeparator + agentJar,
                "com.triumphinteractive.reload.verify.LimitProbe", output.toString())
                .redirectErrorStream(true).start();
            final String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            final int exit = process.waitFor();
            assertTrue(text.contains("CASE 1 body-only change: SUCCEEDED as expected"), text);
            final boolean stock = text.contains("CASE 2 added method: REJECTED as expected")
                && text.contains("CASE 3 added field: REJECTED as expected") && exit == 0;
            final boolean enhanced = text.contains("CASE 2 added method: DEVIATION - the JVM ACCEPTED a structural change")
                && text.contains("CASE 3 added field: DEVIATION - the JVM ACCEPTED a structural change") && exit == 1;
            assertTrue(stock || enhanced, text);
        } finally {
            deleteTree(output);
        }
    }

    private static void compile(final JavaCompiler compiler, final Path destination, final Path source) {
        compile(compiler, destination, source.toString());
    }

    private static void compile(final JavaCompiler compiler, final Path destination, final String... arguments) {
        final String[] command = new String[arguments.length + 2];
        command[0] = "-d";
        command[1] = destination.toString();
        System.arraycopy(arguments, 0, command, 2, arguments.length);
        assertEquals(0, compiler.run(null, null, null, command), "javac " + String.join(" ", command));
    }

    private static void createAgentJar(final Path classes, final Path jar) throws IOException {
        final Manifest manifest = new Manifest();
        final Attributes attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue("Premain-Class", "com.triumphinteractive.reload.verify.ProbeAgent");
        attributes.putValue("Can-Redefine-Classes", "true");
        attributes.putValue("Can-Retransform-Classes", "true");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest);
             Stream<Path> paths = Files.walk(classes)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                final String name = classes.relativize(path).toString().replace('\\', '/');
                output.putNextEntry(new JarEntry(name));
                Files.copy(path, output);
                output.closeEntry();
            }
        }
    }

    private static void deleteTree(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static Path repo() {
        return Path.of(System.getProperty("triumph.repoRoot")).toAbsolutePath().normalize();
    }
}

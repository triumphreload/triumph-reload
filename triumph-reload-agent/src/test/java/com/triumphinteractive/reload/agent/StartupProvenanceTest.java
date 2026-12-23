package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class StartupProvenanceTest {
    /** Stands for a credential in an agent option or in an argument of the application. */
    static final String SECRET = "super-secret";

    @TempDir Path directory;

    @Test
    void customSystemLoaderDefinitionInFlightBeforePremainCannotPromoteRejectedContender() throws Exception {
        run("custom");
    }

    @Test
    void launcherAgentKeepsThePretransformationBaseTrusted() throws Exception {
        run("launcher");
    }

    @Test
    void plainExecutableJarKeepsSingleDefinitionEvidenceTrusted() throws Exception {
        run("plain");
    }

    @Test
    void laterJavaAgentKeepsBaseEvidenceTrusted() throws Exception {
        run("later");
    }

    @Test
    void leadingSpaceRelativeJarDoesNotTrustTheNeighbouringPlainJar() throws Exception {
        run("leading-space");
    }

    @Test
    void filesystemProviderDefinitionInFlightBeforeRecorderCannotPromoteContender() throws Exception {
        run("filesystem");
    }

    @Test
    void jdwpAgentLibraryKeepsBaseEvidenceTrusted() throws Exception {
        run("agentlib");
    }

    @Test
    void jdwpAgentPathKeepsBaseEvidenceTrusted() throws Exception {
        run("agentpath");
    }

    @Test
    void earlierJavaAgentOnTheCommandLineLeavesNoEvidenceAndNamesItself() throws Exception {
        run("earlier");
    }

    @Test
    void javaAgentFromJavaToolOptionsStartsFirstAndLeavesNoEvidence() throws Exception {
        run("tool-options");
    }

    @Test
    void untrustedLaunchCommandIsReportedWithoutRepeatingTheCommand() throws Exception {
        run("slash-main");
    }

    private void run(final String scenario) throws Exception {
        final boolean executableJar = scenario.equals("launcher") || scenario.equals("plain")
            || scenario.equals("leading-space");
        final boolean earlier = scenario.equals("earlier") || scenario.equals("tool-options");
        final boolean untrusted = scenario.equals("custom") || scenario.equals("filesystem") || earlier
            || scenario.equals("slash-main");
        final boolean launcher = scenario.equals("launcher") || scenario.equals("leading-space");
        final Path source = directory.resolve("Target.java");
        final Path base = directory.resolve("Base.java");
        final Path output = Files.createDirectories(directory.resolve("classes"));
        Files.writeString(base, "package bootstrap; public class Base {}");
        Files.writeString(source, "package bootstrap; public class Target extends Base { "
            + "public static int value() { return 1; } }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", output.toString(), source.toString(), base.toString()));
        Files.copy(output.resolve("bootstrap/Target.class"), directory.resolve("first.class"));
        Files.copy(output.resolve("bootstrap/Base.class"), directory.resolve("base.class"));
        Files.writeString(source, Files.readString(source).replace("return 1", "return 2"));
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", output.toString(), source.toString(), base.toString()));
        Files.copy(output.resolve("bootstrap/Target.class"), directory.resolve("second.class"));
        final List<String> command = new ArrayList<>(List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Dtriumph.bootstrap.dir=" + directory));
        String toolOptions = null;
        if (earlier) {
            final Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Premain-Class", StartupProvenanceProbe.LauncherAgent.class.getName());
            final Path agent = directory.resolve("earlier.jar");
            try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(agent), manifest)) {
                archive.finish();
            }
            // Agents often take a credential as an option. No diagnostic of the Triumph agent may repeat it.
            if (scenario.equals("earlier")) {
                command.add("-javaagent:" + agent + "=token=" + SECRET);
            } else {
                // The Triumph agent is the only one on the command line, and the first one there.
                toolOptions = "\"-javaagent:" + agent + "=token=" + SECRET + "\"";
            }
        }
        command.add("-javaagent:" + System.getProperty("triumph.packagedAgent"));
        if (earlier) {
            command.addAll(List.of("-cp", System.getProperty("triumph.testClasspath"),
                StartupProvenanceProbe.class.getName(), scenario, "--api-key=" + SECRET));
        } else if (scenario.equals("slash-main")) {
            // The launcher accepts a main class with slashes, but the agent can't verify such a command.
            // sun.java.command then ends with the arguments of the application.
            command.addAll(List.of("-cp", System.getProperty("triumph.testClasspath"),
                StartupProvenanceProbe.class.getName().replace('.', '/'), scenario, "--api-key=" + SECRET));
        } else if (scenario.equals("later")) {
            final Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Premain-Class", StartupProvenanceProbe.LauncherAgent.class.getName());
            final Path agent = directory.resolve("later.jar");
            try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(agent), manifest)) {
                archive.finish();
            }
            command.addAll(List.of("-javaagent:" + agent, "-cp", System.getProperty("triumph.testClasspath"),
                StartupProvenanceProbe.class.getName(), "launcher"));
        } else if (executableJar) {
            final Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Main-Class", StartupProvenanceProbe.class.getName());
            if (launcher) {
                manifest.getMainAttributes().putValue("Launcher-Agent-Class",
                    StartupProvenanceProbe.LauncherAgent.class.getName());
            }
            manifest.getMainAttributes().putValue("Class-Path",
                Path.of(StartupProvenanceProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toUri()
                    + " " + Path.of(System.getProperty("triumph.packagedAgent")).toUri());
            final Path jar = directory.resolve(scenario.equals("leading-space") ? " app.jar" : "application with spaces.jar");
            try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                archive.finish();
            }
            if (scenario.equals("leading-space")) {
                manifest.getMainAttributes().remove(new java.util.jar.Attributes.Name("Launcher-Agent-Class"));
                try (JarOutputStream archive = new JarOutputStream(
                    Files.newOutputStream(directory.resolve("app.jar")), manifest)) {
                    archive.finish();
                }
            }
            command.addAll(List.of("-jar", scenario.equals("leading-space") ? " app.jar" : jar.toString(),
                launcher ? "launcher" : "plain"));
        } else if (scenario.equals("custom")) {
            command.addAll(List.of("-Djava.system.class.loader=" + StartupProvenanceProbe.SystemLoader.class.getName(),
                "-cp", System.getProperty("triumph.testClasspath"), StartupProvenanceProbe.class.getName(), "custom"));
        } else if (scenario.equals("filesystem")) {
            command.addAll(List.of("-Djava.nio.file.spi.DefaultFileSystemProvider="
                + StartupProvenanceProbe.FileSystemProvider.class.getName(),
                "-cp", System.getProperty("triumph.testClasspath"), StartupProvenanceProbe.class.getName(), "filesystem"));
        } else {
            final String agent = scenario.equals("agentlib") ? "-agentlib:jdwp"
                : "-agentpath:" + Path.of(System.getProperty("java.home"),
                    System.getProperty("os.name").startsWith("Windows") ? "bin" : "lib",
                    System.mapLibraryName("jdwp"));
            command.addAll(List.of(agent + "=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0",
                "-cp", System.getProperty("triumph.testClasspath"), StartupProvenanceProbe.class.getName(), scenario));
        }
        final Path log = directory.resolve("probe.log");
        final ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        if (toolOptions != null) {
            builder.environment().put("JAVA_TOOL_OPTIONS", toolOptions);
        }
        final Process process = builder.start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "Startup probe timed out");
            final String result = Files.readString(log);
            assertEquals(0, process.exitValue(), result);
            assertTrue(result.contains("STARTUP PASS"), result);
            if (untrusted) {
                assertEquals(1, result.split("live definition evidence is UNKNOWN", -1).length - 1, result);
            }
            // The JVM itself repeats JAVA_TOOL_OPTIONS. Only the lines of the Triumph agent are judged here.
            for (final String diagnostic : result.lines().filter(line -> line.contains("Triumph:")).toList()) {
                assertFalse(diagnostic.contains(SECRET), diagnostic);
                assertFalse(diagnostic.contains("token="), diagnostic);
                assertFalse(diagnostic.contains("api-key"), diagnostic);
                assertFalse(diagnostic.contains(directory.toString()), diagnostic);
            }
            if (scenario.equals("slash-main")) {
                assertTrue(result.contains("cannot be established: the JVM was not started from a plain main class or"
                    + " an executable jar; live definition evidence is UNKNOWN"), result);
            }
            if (earlier) {
                assertTrue(result.contains("cannot be established: another Java agent starts before the Triumph agent"
                    + " (-javaagent:earlier.jar=<hidden>). "), result);
                assertTrue(result.contains("An agent from JAVA_TOOL_OPTIONS or JDK_JAVA_OPTIONS always starts before"
                    + " those of the command line"), result);
            } else if (scenario.equals("custom")) {
                assertTrue(result.contains("cannot be established: the system property java.system.class.loader"
                    + " replaces a JVM service during startup;"), result);
            }
        } finally {
            process.destroyForcibly();
        }
    }
}

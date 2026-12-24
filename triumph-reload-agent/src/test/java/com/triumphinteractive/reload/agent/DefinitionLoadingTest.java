package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class DefinitionLoadingTest {
    @TempDir Path directory;

    @Test
    void recorderScalesLinearlyForDirectoryBackedDefinitions() throws Exception {
        run("10000", "check");
    }

    @Test
    void loadedClassLookupIsReentrantAndDoesNotAcquireLoaderLocks() throws Exception {
        run("semantics");
    }

    @Test
    void drainingObsoleteLoadersDoesNotTriggerClassCircularityOnFreshJvm() throws Exception {
        run("drain-obsolete-loader");
    }

    @Test
    void rejectedConcurrentDefinitionCannotSupplyWinningClassEvidence() throws Exception {
        run("winner-race");
    }

    @Test
    void enclosingMethodRaceRemainsUnknownInForeground() throws Exception {
        run("winner-race", "enclosing-foreground");
    }

    @Test
    void deprecatedRaceRemainsUnknownWithoutMutation() throws Exception {
        run("winner-race", "deprecated");
    }

    @Test
    void nestMemberOmissionRaceRemainsUnknownWithoutMutation() throws Exception {
        run("winner-race", "nest-omission");
    }

    @Test
    void packagedRecorderPreservesLiveMetadataWithoutRetransformation() throws Exception {
        final String separator = java.io.File.pathSeparator;
        final String classpath = System.getProperty("triumph.packagedAgent") + separator
            + Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()) + separator
            + Path.of(groovy.lang.GroovyObject.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + separator
            + Path.of(org.objectweb.asm.ClassReader.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + separator
            + Path.of(org.objectweb.asm.tree.ClassNode.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final Path log = directory.resolve("metadata.log");
        final Process process = new ProcessBuilder(System.getProperty("triumph.jbrJava"),
            "-XX:+AllowEnhancedClassRedefinition", "-javaagent:" + System.getProperty("triumph.packagedAgent"),
            "-cp", classpath, MetadataPreservationProbe.class.getName(), directory.toString())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Metadata probe timed out");
            final String output = Files.readString(log);
            System.out.println(output);
            assertEquals(0, process.exitValue(), output);
        } finally {
            process.destroyForcibly();
        }
    }

    private void run(final String... arguments) throws Exception {
        final Path agent = directory.resolve("agent.jar");
        final Path classes = Path.of(DefinedClassBytes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final var manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", arguments[0].equals("winner-race")
            ? WinningDefinitionProbe.class.getName() : TriumphAgent.class.getName());
        manifest.getMainAttributes().putValue("Can-Retransform-Classes", "true");
        try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(agent), manifest);
             var files = Files.walk(classes)) {
            for (final Path file : files.filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(new java.util.jar.JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
        final String classpath = Path.of(DefinitionLoadingProbe.class.getProtectionDomain().getCodeSource()
            .getLocation().toURI()) + java.io.File.pathSeparator
            + Path.of(DefinedClassBytes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final String asmClasspath = java.io.File.pathSeparator
            + Path.of(org.objectweb.asm.ClassReader.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            + java.io.File.pathSeparator
            + Path.of(org.objectweb.asm.tree.ClassNode.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final var command = new java.util.ArrayList<>(java.util.List.of(
            System.getProperty("triumph.jbrJava"), "-Xms1g", "-Xmx1g", "-Xmn512m", "-XX:MetaspaceSize=512m",
            "-XX:+AllowEnhancedClassRedefinition", "-javaagent:" + agent
                + (arguments.length > 1 && arguments[0].equals("winner-race") ? "=" + arguments[1] : ""),
            "-cp", classpath + asmClasspath, DefinitionLoadingProbe.class.getName()));
        command.addAll(java.util.List.of(arguments));
        final Path log = directory.resolve("probe.log");
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Definition probe timed out");
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (final java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            });
        } finally {
            process.destroyForcibly();
        }
    }
}

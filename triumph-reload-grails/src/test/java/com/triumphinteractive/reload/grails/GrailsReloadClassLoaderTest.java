package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GrailsReloadClassLoaderTest {
    @Test
    void applicationClassesNeverFallBackToWarmParent(@TempDir final Path temporaryDirectory) throws Exception {
        final Path parentOutput = temporaryDirectory.resolve("parent");
        final Path childOutput = temporaryDirectory.resolve("child");
        compile(parentOutput, "com.example.app.DeletedService", "parent");
        Files.createDirectories(childOutput);

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {parentOutput.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(childOutput, parent)) {
            assertThrows(ClassNotFoundException.class,
                () -> loader.loadClass("com.example.app.DeletedService"));
        }
    }

    @Test
    void usesSegmentBoundariesAndKeepsDependenciesParentFirst(@TempDir final Path temporaryDirectory) throws Exception {
        final Path parentOutput = temporaryDirectory.resolve("parent");
        final Path childOutput = temporaryDirectory.resolve("child");
        compile(parentOutput, "com.example.application.Neighbor", "parent-neighbor");
        compile(parentOutput, "com.example.app.Exact", "parent-exact");
        compile(parentOutput, "com.example.app.sub.Nested", "parent-nested");
        compile(childOutput, "com.example.application.Neighbor", "child-neighbor");
        compile(childOutput, "com.example.app.Exact", "child-exact");
        compile(childOutput, "com.example.app.sub.Nested", "child-nested");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {parentOutput.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(childOutput, parent)) {
            assertEquals("parent-neighbor", message(loader.loadClass("com.example.application.Neighbor")));
            assertEquals("child-exact", message(loader.loadClass("com.example.app.Exact")));
            assertEquals("child-nested", message(loader.loadClass("com.example.app.sub.Nested")));
            assertSame(String.class, loader.loadClass("java.lang.String"));
            assertSame(parent.loadClass("org.junit.jupiter.api.Test"), loader.loadClass("org.junit.jupiter.api.Test"));
        }
    }

    @Test
    void replacementDomainClassHasThePublishedFieldAndADistinctIdentity(@TempDir final Path temporaryDirectory)
        throws Exception {
        final String className = "com.example.app.ReloadProbe";
        final Path parentOutput = temporaryDirectory.resolve("parent");
        final Path childOutput = temporaryDirectory.resolve("child");
        compile(parentOutput, className, "old");
        compile(childOutput, className, "new", "public String reloadMarker;");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {parentOutput.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(childOutput, parent)) {
            final Class<?> previous = parent.loadClass(className);
            final Class<?> replacement = loader.loadClass(className);

            assertThrows(NoSuchFieldException.class, () -> previous.getDeclaredField("reloadMarker"));
            assertEquals(String.class, replacement.getDeclaredField("reloadMarker").getType());
            assertNotSame(previous, replacement);
            assertThrows(ClassNotFoundException.class, () -> loader.getParent().loadClass(className));
            final ClassLoader previousContext = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                assertSame(replacement, Class.forName(className, false, Thread.currentThread().getContextClassLoader()));
            } finally {
                Thread.currentThread().setContextClassLoader(previousContext);
            }
        }
    }

    @Test
    void replacementLoaderSimpleNameMatchesGormDevToolsHook(@TempDir final Path temporaryDirectory)
        throws Exception {
        Files.createDirectories(temporaryDirectory);
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(temporaryDirectory.toUri().toURL()), getClass().getClassLoader(), Set.of("com.example.app"))) {
            assertEquals("RestartClassLoader", loader.getClass().getSimpleName());
            assertTrue(loader instanceof GrailsReloadClassLoader);
        }
    }

    @Test
    void replacementLoaderPreservesGroovyWorkerEligibilityWhenClasspathMatches(@TempDir final Path temporaryDirectory)
        throws Exception {
        final Path published = Files.createDirectory(temporaryDirectory.resolve("published"));
        final Path staging = Files.createDirectory(temporaryDirectory.resolve("staging"));
        final Path unlisted = Files.createDirectory(temporaryDirectory.resolve("unlisted"));
        final Path source = temporaryDirectory.resolve("SampleController.groovy");
        final var workerType = Class.forName("com.triumphinteractive.reload.engine.StagedGroovyWorker");
        final var eligible = workerType.getDeclaredMethod(
            "eligible", String.class, List.class, Path.class, Path.class, ClassLoader.class);
        eligible.setAccessible(true);
        final var workerCtor = workerType.getDeclaredConstructor(String.class);
        workerCtor.setAccessible(true);
        final var enabledFor = workerType.getDeclaredMethod("enabledFor", ClassLoader.class, Path.class);
        enabledFor.setAccessible(true);
        final ClassLoader systemLoader = ClassLoader.getSystemClassLoader();

        // 1. Replacement RestartClassLoader pointing at published over AppClassLoader is eligible
        //    in both enabled and auto mode on the certified Grails 8 / Groovy 5.1.3 classpath.
        //    Adding an uncertified transform descriptor into published MUST invalidate the SAME
        //    worker and SAME loader instance immediately (no stale certification cache).
        final Object autoWorker = workerCtor.newInstance("auto");
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL()), systemLoader, Set.of("com.example.app"))) {
            assertTrue((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
            assertTrue((Boolean) enabledFor.invoke(autoWorker, loader, published));

            final Path customTransform = published.resolve(
                "META-INF/services/org.codehaus.groovy.transform.ASTTransformation");
            Files.createDirectories(customTransform.getParent());
            Files.writeString(customTransform, "com.example.CustomTransform\n");
            try {
                assertFalse((Boolean) enabledFor.invoke(autoWorker, loader, published));
                assertTrue((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
            } finally {
                Files.deleteIfExists(customTransform);
            }
            assertTrue((Boolean) enabledFor.invoke(autoWorker, loader, published));
        } finally {
            ((AutoCloseable) autoWorker).close();
        }

        // 1b. Replacement loader that does not include published is rejected.
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(), systemLoader, Set.of("com.example.app"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        }

        // 2. Replacement loader adding an unlisted directory not on java.class.path is rejected.
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL(), unlisted.toUri().toURL()), systemLoader, Set.of("com.example.app"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        }

        // 3. Replacement loader with a custom non-AppClassLoader parent is rejected.
        final ClassLoader customParent = new ClassLoader(systemLoader) { };
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL()), customParent, Set.of("com.example.app"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        }

        // 4. Competing class in another directory on java.class.path in the same package rejects the loader.
        final Path competingPackage = Files.createDirectories(
            published.resolve("com/triumphinteractive/reload/grails"));
        final Path competingDirClass = competingPackage.resolve("Competing.class");
        Files.write(competingDirClass, new byte[] { 1, 2, 3 });
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL()), systemLoader, Set.of("com.triumphinteractive.reload.grails"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        } finally {
            Files.deleteIfExists(competingDirClass);
        }

        // 5. Competing class in a dependency JAR on java.class.path in the same package rejects the loader.
        final Path competingJarPackage = Files.createDirectories(
            published.resolve("org/codehaus/groovy/runtime"));
        final Path competingJarClass = competingJarPackage.resolve("Shadowed.class");
        Files.write(competingJarClass, new byte[] { 1, 2, 3 });
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL()), systemLoader, Set.of("org.codehaus.groovy.runtime"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        } finally {
            Files.deleteIfExists(competingJarClass);
        }

        // 6. Hidden package tree prefix rejects the loader when a dependency JAR defines classes in a subpackage,
        // even if published has no classes in that subpackage.
        try (GrailsReloadClassLoader loader = GrailsReloadClassLoader.forReplacement(
                List.of(published.toUri().toURL()), systemLoader, Set.of("org.codehaus.groovy"))) {
            assertFalse((Boolean) eligible.invoke(null, "enabled", List.of(source), published, staging, loader));
        }
    }

    @Test
    void enumeratesSharedApplicationDescriptorOnlyOnce(@TempDir final Path temporaryDirectory) throws Exception {
        final String descriptorName = "META-INF/grails/i18n.properties";
        final Path descriptor = temporaryDirectory.resolve(descriptorName);
        Files.createDirectories(descriptor.getParent());
        Files.writeString(descriptor, "name=grails-sample");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {temporaryDirectory.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(temporaryDirectory, parent)) {
            assertEquals(List.of(descriptor.toUri().toURL()), Collections.list(loader.getResources(descriptorName)));
        }
    }

    @Test
    void keepsDistinctParentAndReplacementResourcesVisible(@TempDir final Path temporaryDirectory) throws Exception {
        final String descriptorName = "META-INF/grails/i18n.properties";
        final Path parentOutput = temporaryDirectory.resolve("parent");
        final Path childOutput = temporaryDirectory.resolve("child");
        final Path parentDescriptor = writeResource(parentOutput, descriptorName, "name=dependency-application");
        final Path childDescriptor = writeResource(childOutput, descriptorName, "name=grails-sample");
        final Path dependencyResource = writeResource(parentOutput, "dependency.properties", "dependency=true");
        final Path replacementResource = writeResource(childOutput, "replacement.properties", "replacement=true");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {parentOutput.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(childOutput, parent)) {
            assertEquals(
                List.of(parentDescriptor.toUri().toURL(), childDescriptor.toUri().toURL()),
                Collections.list(loader.getResources(descriptorName)));
            assertEquals(dependencyResource.toUri().toURL(), loader.getResource("dependency.properties"));
            assertEquals(replacementResource.toUri().toURL(), loader.getResource("replacement.properties"));
        }
    }

    private static GrailsReloadClassLoader loader(final Path output, final ClassLoader parent) throws Exception {
        return new GrailsReloadClassLoader(
            List.of(output.toUri().toURL()), parent, Set.of("com.example.app."));
    }

    private static String message(final Class<?> type) throws Exception {
        return (String) type.getMethod("message").invoke(null);
    }

    private static Path writeResource(
        final Path output,
        final String resourceName,
        final String contents
    ) throws Exception {
        final Path resource = output.resolve(resourceName);
        Files.createDirectories(resource.getParent());
        Files.writeString(resource, contents);
        return resource;
    }

    private static void compile(final Path output, final String className, final String message) throws Exception {
        compile(output, className, message, "");
    }

    private static void compile(
        final Path output,
        final String className,
        final String message,
        final String members
    ) throws Exception {
        final Path source = output.resolve("sources/" + className.replace('.', '/') + ".java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package " + className.substring(0, className.lastIndexOf('.'))
            + "; public class " + className.substring(className.lastIndexOf('.') + 1)
            + " { " + members + " public static String message() { return \"" + message + "\"; } }");
        Files.createDirectories(output);
        try (var fileManager = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(javax.tools.StandardLocation.CLASS_OUTPUT, List.of(output));
            final boolean compiled = ToolProvider.getSystemJavaCompiler().getTask(
                null, fileManager, null, List.of("--release", "21"), null,
                fileManager.getJavaFileObjectsFromPaths(List.of(source))).call();
            assertEquals(true, compiled, "fixture compilation failed");
        }
    }
}

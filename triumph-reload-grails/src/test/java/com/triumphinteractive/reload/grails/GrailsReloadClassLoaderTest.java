package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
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
             GrailsReloadClassLoader loader = loader(childOutput, parent, parentOutput)) {
            assertThrows(ClassNotFoundException.class,
                () -> loader.loadClass("com.example.app.DeletedService"));
            assertNull(loader.getResource("com/example/app/DeletedService.class"));
        }
    }

    @Test
    void aDependencyJarMaySharePackagesWithTheApplication(@TempDir final Path temporaryDirectory) throws Exception {
        final String shared = "com.example.app.lib.Shared";
        final String resource = "com/example/app/lib/Shared.class";
        final Path output = temporaryDirectory.resolve("classes with space");
        final Path jar = jar(temporaryDirectory, shared, "jar");
        compile(output, "com.example.app.Service", "application");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL(), jar.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(output, parent)) {
            assertEquals("jar", message(loader.loadClass(shared)));
            assertSame(parent.loadClass(shared), loader.loadClass(shared), "a dependency keeps its warm class");
            assertSame(parent.loadClass(shared), loader.getParent().loadClass(shared));
            assertSame(loader, loader.loadClass("com.example.app.Service").getClassLoader());
            assertThrows(ClassNotFoundException.class, () -> loader.getParent().loadClass("com.example.app.Service"));

            assertEquals(parent.getResource(resource), loader.getResource(resource));
            assertEquals(List.of(parent.getResource(resource)), Collections.list(loader.getResources(resource)));
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.example.app.lib.Missing"));
        }
    }

    @Test
    void aDependencyDirectoryOutsideTheApplicationOutputIsVisible(@TempDir final Path temporaryDirectory)
        throws Exception {
        final Path output = Files.createDirectories(temporaryDirectory.resolve("classes"));
        // The name only starts like the output, so it must not count as a part of it.
        final Path dependency = temporaryDirectory.resolve("classes-of-another-project");
        compile(dependency, "com.example.app.lib.Shared", "directory");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {dependency.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(output, parent)) {
            assertEquals("directory", message(loader.loadClass("com.example.app.lib.Shared")));
        }
    }

    @Test
    void aDeletedClassStaysAbsentAlthoughTheParentLoadedItBefore(@TempDir final Path temporaryDirectory)
        throws Exception {
        final String deleted = "com.example.app.DeletedService";
        final Path output = temporaryDirectory.resolve("classes");
        compile(output, deleted, "application");
        // A jar with the same class must not make the parent return its cached application class.
        final Path jar = jar(temporaryDirectory, deleted, "jar");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL(), jar.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals("application", message(parent.loadClass(deleted)));
            Files.delete(output.resolve("com/example/app/DeletedService.class"));
            try (GrailsReloadClassLoader loader = loader(output, parent)) {
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass(deleted));
                assertThrows(ClassNotFoundException.class, () -> loader.getParent().loadClass(deleted));
            }
        }
    }

    /** Defines the classes of a directory like many custom loaders do, without saying where they come from. */
    private static final class AnonymousOriginLoader extends URLClassLoader {
        private final Path directory;
        private final java.security.ProtectionDomain domain;

        private AnonymousOriginLoader(
            final Path directory, final Path dependency, final java.security.ProtectionDomain domain) throws Exception {
            super(new java.net.URL[] {dependency.toUri().toURL()}, GrailsReloadClassLoaderTest.class.getClassLoader());
            this.directory = directory;
            this.domain = domain;
        }

        @Override
        protected Class<?> findClass(final String name) throws ClassNotFoundException {
            final Path file = directory.resolve(name.replace('.', '/') + ".class");
            if (!Files.exists(file)) {
                return super.findClass(name);
            }
            try {
                final byte[] bytes = Files.readAllBytes(file);
                return defineClass(name, bytes, 0, bytes.length, domain);
            } catch (final java.io.IOException failure) {
                throw new ClassNotFoundException(name, failure);
            }
        }
    }

    @Test
    void aDeletedClassStaysAbsentWhenTheParentDoesNotKnowWhereItCameFrom(@TempDir final Path temporaryDirectory)
        throws Exception {
        final String deleted = "com.example.app.DeletedService";
        final Path output = temporaryDirectory.resolve("classes");
        compile(output, deleted, "application");
        final Path jar = jar(temporaryDirectory, deleted, "jar");
        final var withoutLocation = new java.security.ProtectionDomain(
            new java.security.CodeSource(null, (java.security.cert.Certificate[]) null), null);

        for (final java.security.ProtectionDomain domain
            : new java.security.ProtectionDomain[] {null, withoutLocation}) {
            compile(output, deleted, "application");
            try (AnonymousOriginLoader parent = new AnonymousOriginLoader(output, jar, domain)) {
                assertEquals("application", message(parent.loadClass(deleted)));
                Files.delete(output.resolve("com/example/app/DeletedService.class"));
                try (GrailsReloadClassLoader loader = loader(output, parent)) {
                    // The jar still offers the class, so only the origin of the loaded one can give it away.
                    assertTrue(parent.getResource("com/example/app/DeletedService.class") != null);
                    assertThrows(ClassNotFoundException.class, () -> loader.loadClass(deleted));
                    assertThrows(ClassNotFoundException.class, () -> loader.getParent().loadClass(deleted));
                }
            }
        }
    }

    @Test
    void theApplicationClassWinsOverTheSameClassInAJar(@TempDir final Path temporaryDirectory) throws Exception {
        final String name = "com.example.app.Service";
        final Path output = temporaryDirectory.resolve("classes");
        compile(output, name, "application");
        final Path jar = jar(temporaryDirectory, name, "jar");

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {jar.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(output, parent)) {
            assertEquals("application", message(loader.loadClass(name)));
            assertEquals(output.resolve("com/example/app/Service.class").toUri().toURL(),
                loader.getResource("com/example/app/Service.class"));
        }
    }

    @Test
    void anApplicationOutputReachedThroughALinkStaysHidden(@TempDir final Path temporaryDirectory) throws Exception {
        final Path output = temporaryDirectory.resolve("classes");
        compile(output, "com.example.app.Service", "application");
        final Path empty = Files.createDirectories(temporaryDirectory.resolve("fresh"));
        final Path link = directoryLink(temporaryDirectory.resolve("linked"), output);

        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {link.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(empty, parent, output)) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.example.app.Service"));
        }
        try (URLClassLoader parent = new URLClassLoader(
                new java.net.URL[] {output.toUri().toURL()}, getClass().getClassLoader());
             GrailsReloadClassLoader loader = loader(empty, parent, link)) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.example.app.Service"));
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void classifiesLocationsByTheFileTheyComeFrom(@TempDir final Path temporaryDirectory) throws Exception {
        final Path output = Files.createDirectories(temporaryDirectory.resolve("out put"));
        final Path inside = Files.writeString(output.resolve("inside.jar"), "x");
        final Path outside = Files.writeString(temporaryDirectory.resolve("out side.jar"), "x");
        final ApplicationOutputs outputs = new ApplicationOutputs(
            List.of(output, temporaryDirectory.resolve("not-created")));

        assertFalse(outputs.isExternal(null));
        assertFalse(outputs.isExternal(output.toUri().toURL()));
        assertFalse(outputs.isExternal(url("jar:" + inside.toUri() + "!/A.class")));
        assertFalse(outputs.isExternal(temporaryDirectory.resolve("vanished/A.class").toUri().toURL()));
        assertTrue(outputs.isExternal(url("jar:" + outside.toUri() + "!/A.class")));
        assertTrue(outputs.isExternal(url(outside.toUri().toString().replace("%20", " ").replace("file:///", "file:/"))));
        assertFalse(outputs.isExternal(url(inside.toUri().toString().replace("%20", " ").replace("file:///", "file:/"))));
        assertTrue(outputs.isExternal(url("jrt:/java.base/java/lang/String.class")));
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
             GrailsReloadClassLoader loader = loader(childOutput, parent, parentOutput)) {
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

    /** A loader for an application whose old classes came from another output directory. */
    private static GrailsReloadClassLoader loader(
        final Path output,
        final ClassLoader parent,
        final Path previousOutput
    ) throws Exception {
        return GrailsReloadClassLoader.forReplacement(
            List.of(output.toUri().toURL()), parent, Set.of("com.example.app."), List.of(output, previousOutput));
    }

    /** Keeps unescaped characters, which {@code URI.toURL} would reject. */
    @SuppressWarnings("deprecation")
    private static java.net.URL url(final String text) throws Exception {
        return new java.net.URL(text);
    }

    private static Path jar(final Path directory, final String className, final String message) throws Exception {
        final Path classes = directory.resolve("jar-classes");
        compile(classes, className, message);
        final Path jar = directory.resolve("shared library.jar");
        final String entry = className.replace('.', '/') + ".class";
        try (var output = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new java.util.jar.JarEntry(entry));
            output.write(Files.readAllBytes(classes.resolve(entry)));
            output.closeEntry();
        }
        return jar;
    }

    /** Creates a junction on Windows, which needs no privilege, and a symbolic link elsewhere. */
    private static Path directoryLink(final Path link, final Path target) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            return Files.createSymbolicLink(link, target);
        }
        final Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "mklink did not finish");
        assertEquals(0, process.exitValue(), "mklink failed");
        return link;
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

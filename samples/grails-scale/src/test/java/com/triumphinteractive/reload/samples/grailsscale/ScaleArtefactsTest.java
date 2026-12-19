package com.triumphinteractive.reload.samples.grailsscale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

/** Verifies the committed scale-fixture artefact inventory. */
final class ScaleArtefactsTest {
    @Test
    void namesContainsFiftyDomains() {
        assertEquals(50, ScaleArtefacts.NAMES.size());
    }

    @Test
    void allClassNamesIncludeGeneratedGormServiceImplementations() {
        assertEquals(ScaleArtefacts.NAMES.stream()
                .map(name -> ScaleArtefacts.PACKAGE_NAME + ".$" + name + "ServiceImplementation")
                .toList(),
            ScaleArtefacts.allClassNames().stream()
                .filter(name -> name.contains(".$") && name.endsWith("ServiceImplementation"))
                .toList());
        assertEquals(50 * 4 + 6, ScaleArtefacts.allClassNames().size());
    }

    @Test
    void customerServiceIsAnAbstractGormDataService() throws Exception {
        assertFalse(CustomerService.class.isInterface());
        assertTrue(Modifier.isAbstract(CustomerService.class.getModifiers()));
        assertEquals(String.class, CustomerService.class.getMethod("evidence").getReturnType());
    }

    @Test
    void probeInjectsTheDataServiceWithoutInjectingAnotherController() throws Exception {
        assertTrue(Arrays.stream(ProbeController.class.getDeclaredFields())
            .anyMatch(field -> field.getType() == CustomerService.class));
        assertFalse(Arrays.stream(ProbeController.class.getDeclaredFields())
            .anyMatch(field -> field.getType().getSimpleName().endsWith("Controller")));
        assertTrue(Modifier.isStatic(CustomerController.class.getMethod("evidence").getModifiers()));
    }

    @Test
    void probeStatusGspContainsUniqueBodyMarker() throws Exception {
        assertNotNull(ProbeController.class.getDeclaredMethod("index"));
        assertNotNull(ProbeController.class.getDeclaredMethod("gsp"));
        final Path module = Path.of("grails-app/views/probe/status.gsp");
        final Path nested = Path.of("samples/grails-scale/grails-app/views/probe/status.gsp");
        final Path gsp = Files.exists(module) ? module : nested;
        assertTrue(Files.exists(gsp), gsp.toAbsolutePath().toString());
        assertTrue(Files.readString(gsp).contains("gsp-v1"));
    }

    @Test
    void generatorEmitsStaticControllerEvidenceAndGormImplementations() throws Exception {
        final String source = Files.readString(moduleOrNested("generate-artefacts.py"));
        assertTrue(source.contains("static String evidence()"));
        assertTrue(source.contains("static String unusedReloadHelper()"));
        assertTrue(source.contains("System.setProperty('scale.bootstrap', 'bootstrap-v1')"));
        assertTrue(source.contains(".$\" + name + \"ServiceImplementation"));
    }

    @Test
    void applicationCanDisableTriumphAttachForComparisons() throws Exception {
        final String source = Files.readString(moduleOrNested(
            "grails-app/init/com/triumphinteractive/reload/samples/grailsscale/Application.java"));
        assertTrue(source.contains("reloadDisabled()"));
        assertTrue(source.contains("\"off\""));
    }

    @Test
    void comparisonsOnlyReadPublishedMessagesWithOrWithoutDevTools(@TempDir final Path directory) throws Exception {
        final var original = new java.util.HashMap<String, String>();
        try {
            for (final String key : java.util.List.of("triumph.comparison.application",
                "triumph.reload.resource-output-directory", "spring.devtools.restart.enabled", "triumph.reload.attach")) {
                original.put(key, System.getProperty(key));
            }
            System.setProperty("triumph.comparison.application", Application.class.getName());
            System.setProperty("triumph.reload.resource-output-directory", directory.toString());
            for (final String attach : java.util.List.of("launcher", "off")) {
                System.setProperty("triumph.reload.attach", attach);
                for (final String devTools : java.util.List.of("true", "false")) {
                    System.setProperty("spring.devtools.restart.enabled", devTools);
                    final Path messages = directory.resolve("messages.properties");
                    Files.writeString(messages, "sample.greeting=published");
                    final var source = new Application().messageSource();
                    assertEquals("published", source.getMessage("sample.greeting", null, Locale.ROOT));
                    Files.writeString(messages, "sample.greeting=republished");
                    Files.setLastModifiedTime(messages, java.nio.file.attribute.FileTime.fromMillis(
                        Files.getLastModifiedTime(messages).toMillis() + 2000));
                    assertEquals("republished", source.getMessage("sample.greeting", null, Locale.ROOT));
                }
            }
        } finally {
            original.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }

    @Test
    void nonReloadLaunchReadsPackagedClasspathMessages(@TempDir final Path directory) throws Exception {
        final Path packaged = Files.createDirectories(directory.resolve("packaged"));
        Files.writeString(packaged.resolve("messages.properties"), "packaged.greeting=packaged");
        final String previous = System.getProperty("triumph.reload.attach");
        System.setProperty("triumph.reload.attach", "off");
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] {packaged.toUri().toURL()}, null)) {
            final ReloadableResourceBundleMessageSource source = Application.messageSource(
                directory.resolve("editable"), directory.resolve("missing/messages").toUri().toString(), false, false);
            source.setResourceLoader(new org.springframework.core.io.DefaultResourceLoader(loader));
            assertEquals("packaged", source.getMessage("packaged.greeting", null, Locale.ROOT));
            Files.writeString(packaged.resolve("messages.properties"), "packaged.greeting=changed");
            assertEquals("packaged", source.getMessage("packaged.greeting", null, Locale.ROOT));
        } finally {
            if (previous == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", previous);
            }
        }
    }

    @Test
    void activeReloadNeverFallsBackToPackagedMessages(@TempDir final Path directory) {
        final ReloadableResourceBundleMessageSource source = Application.messageSource(
            directory.resolve("editable"), directory.resolve("missing/messages").toUri().toString(), false, true);
        assertEquals(java.util.Set.of(directory.resolve("missing/messages").toUri().toString()), source.getBasenameSet());
    }

    @Test
    void uncachedMessagesIgnoreSourceEditWhenMixedCompilationFails(@TempDir final Path directory)
        throws Exception {
        final Path editable = Files.createDirectories(directory.resolve("grails-app/i18n"));
        final Path published = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path sourceMessages = editable.resolve("messages.properties");
        final Path publishedMessages = published.resolve("messages.properties");
        writeAt(sourceMessages, "sample.greeting=old", 1_000L);
        writeAt(publishedMessages, "sample.greeting=old", 1_000L);
        final ReloadableResourceBundleMessageSource messageSource = Application.messageSource(
            editable, published.resolve("messages").toUri().toString(), false, true);
        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));

        writeAt(sourceMessages, "sample.greeting=unpublished", 3_000L);

        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
    }

    @Test
    void uncachedMessagesReturnRolledBackOutputAfterPublicationFailure(@TempDir final Path directory)
        throws Exception {
        final Path editable = Files.createDirectories(directory.resolve("grails-app/i18n"));
        final Path published = Files.createDirectories(directory.resolve("build/resources/main"));
        final Path sourceMessages = editable.resolve("messages.properties");
        final Path publishedMessages = published.resolve("messages.properties");
        writeAt(sourceMessages, "sample.greeting=old", 1_000L);
        writeAt(publishedMessages, "sample.greeting=old", 1_000L);
        final ReloadableResourceBundleMessageSource messageSource = Application.messageSource(
            editable, published.resolve("messages").toUri().toString(), false, true);
        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));

        writeAt(sourceMessages, "sample.greeting=new", 3_000L);
        writeAt(publishedMessages, "sample.greeting=new", 3_000L);
        assertEquals("new", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
        writeAt(publishedMessages, "sample.greeting=old", 5_000L);

        assertEquals("old", messageSource.getMessage("sample.greeting", null, Locale.ROOT));
    }

    @Test
    void bootRunUsesRepositoryRootWorkingDirectory() throws Exception {
        final String source = Files.readString(moduleOrNested("build.gradle"));
        final int bootRun = source.indexOf("tasks.named('bootRun', JavaExec)");
        assertTrue(bootRun >= 0);
        final int nextTask = source.indexOf("tasks.", bootRun + 1);
        final String block = nextTask < 0 ? source.substring(bootRun) : source.substring(bootRun, nextTask);
        assertTrue(block.contains("workingDir = rootProject.projectDir"));
    }

    private static Path moduleOrNested(final String relative) {
        final Path module = Path.of(relative);
        return Files.exists(module) ? module : Path.of("samples/grails-scale").resolve(relative);
    }

    private static void writeAt(final Path path, final String contents, final long timestampMillis)
        throws Exception {
        Files.writeString(path, contents);
        Files.setLastModifiedTime(path, FileTime.fromMillis(timestampMillis));
    }
}

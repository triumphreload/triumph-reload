package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Guards the fail-upward rule for files that are not compiled bytecode.
 *
 * <p>A downward misclassification is the worst defect this project can ship: the application would
 * keep serving stale behaviour while reporting that the change was applied. These tests exist to
 * make that regression loud.</p>
 */
class ChangeClassifierFailUpwardTest {

    private final ChangeClassifier classifier = new ChangeClassifier();

    private static Path absolute(final String first, final String... more) {
        Path path = Path.of("anchor").toAbsolutePath().getRoot().resolve(first);
        for (final String segment : more) {
            path = path.resolve(segment);
        }
        return path;
    }

    private ReloadTier classifyPath(final String path) {
        return classifier.classify(new ChangeSet(List.of(
            new FileChange(Path.of(path), ChangeKind.MODIFIED, new byte[0], new byte[0]))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "app/build.gradle",
        "app/build.gradle.kts",
        "settings.gradle.kts",
        "gradle/libs.versions.toml",
        "libs/some-dependency.jar"
    })
    @DisplayName("build and classpath inputs force a JVM restart")
    void buildInputsForceRestart(final String path) {
        assertEquals(ReloadTier.JVM_RESTART, classifyPath(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "src/main/resources/application.yml",
        "src/main/resources/application-dev.properties",
        "grails-app/conf/application.groovy",
        "src/main/resources/some-unknown-file.dat",
        "grails-app/controllers/demo/BookController.groovy"
    })
    @DisplayName("configuration and unrecognised files escalate to a context rebuild")
    void unrecognisedFilesEscalate(final String path) {
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifyPath(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "grails-app/views/book/index.gsp",
        "grails-app/views/book/show.gson",
        "src/main/resources/static/site.css",
        "src/main/resources/templates/layout.html",
        "src/main/resources/public/logo.svg",
        "grails-app/i18n/messages_fr.properties",
        "src/main/resources/messages.properties"
    })
    @DisplayName("recognised presentation and localisation resources stay at the resource tier")
    void recognisedResourcesStayCheap(final String path) {
        assertEquals(ReloadTier.RESOURCE, classifyPath(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "src/main/resources/templates/mail.yml",
        "src/main/resources/static/routes.yml",
        "src/main/resources/templates/mail.yaml",
        "src/main/resources/static/site.properties",
        "src/main/resources/public/beans.xml",
        "src/main/resources/assets/settings.json",
        "src/main/resources/static/catalog.toml",
        "grails-app/views/book/Helper.groovy",
        "src/main/resources/templates/Generated.java",
        "src/main/resources/templates/Generated.kt",
        "src/main/resources/static/build.kts",
        "templates/mail.yml",
        "static/routes.yml"
    })
    @DisplayName("configuration and source in a presentation directory still rebuild the context")
    void configurationInPresentationDirectoriesEscalates(final String path) {
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifyPath(path));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifyAbsolute(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "src/main/resources/templates/layout.html",
        "src/main/resources/templates/mail/welcome.txt",
        "src/main/resources/templates/mail/welcome.thymeleaf",
        "src/main/resources/templates/home.ftl",
        "src/main/resources/templates/home.mustache",
        "src/main/resources/static/site.css",
        "src/main/resources/static/app.js",
        "src/main/resources/static/logo.svg",
        "src/main/resources/static/photo.webp",
        "src/main/resources/public/font.otf",
        "src/main/resources/assets/robots.txt",
        "grails-app/views/book/index.gsp",
        "grails-app/views/book/show.gson",
        "src/main/resources/static/messages.properties",
        "src/main/resources/templates/i18n/mail.properties",
        "src/main/resources/static/messages/app.properties",
        "grails-app/i18n/messages_fr.properties"
    })
    @DisplayName("presentation files and message bundles in a presentation directory stay resources")
    void presentationFilesInPresentationDirectoriesStayResources(final String path) {
        assertEquals(ReloadTier.RESOURCE, classifyPath(path));
        assertEquals(ReloadTier.RESOURCE, classifyAbsolute(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "static",
        "public",
        "templates",
        "views",
        "assets",
        "i18n",
        "messages"
    })
    @DisplayName("checkout ancestors named like resource directories do not downgrade configuration")
    void checkoutAncestorsDoNotDowngradeConfiguration(final String ancestor) {
        final Path path = absolute("Users", ancestor, "checkout", "src", "main", "resources", "application.yml");
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(new ChangeSet(List.of(
            new FileChange(path, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"i18n", "messages"})
    @DisplayName("checkout ancestors named like localisation directories do not downgrade properties")
    void checkoutAncestorsDoNotDowngradeProperties(final String ancestor) {
        final Path path = absolute("Users", ancestor, "checkout", "src", "main", "resources", "application.properties");
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(new ChangeSet(List.of(
            new FileChange(path, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    @Test
    @DisplayName("a checkout under a directory named gradle does not restart the JVM for ordinary sources")
    void gradleCheckoutAncestorDoesNotForceRestart() {
        final Path source = absolute("Users", "gradle", "checkout", "src", "main", "java", "App.java");
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(new ChangeSet(List.of(
            new FileChange(source, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    @Test
    @DisplayName("a project-relative gradle directory still forces a JVM restart")
    void projectRelativeGradleDirectoryStillForcesRestart() {
        final Path wrapper = absolute(
            "Users", "gradle", "checkout", "gradle", "wrapper", "gradle-wrapper.properties");
        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(new ChangeSet(List.of(
            new FileChange(wrapper, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "src/main/java/com/acme/gradle/Foo.java",
        "src/main/groovy/com/acme/gradle/Foo.groovy",
        "src/main/resources/gradle/settings.yml",
        "src/integrationTest/resources/com/acme/gradle/data.yml",
        "grails-app/services/com/acme/gradle/FooService.groovy",
        "src/main/resources/com/acme/gradle/template.gradle",
        "src/main/resources/gradle/libs.versions.toml",
        "src/test/resources/gradle/libs.versions.toml",
        "grails-app/conf/gradle/libs.versions.toml",
        "src/test/resources/gradle/catalogs/tools.versions.toml",
        "grails-app/conf/gradle/tools.versions.toml",
        "src/main/resources/gradle/catalogs/tools.toml",
        "src/main/resources/gradle/dependency-locks/runtimeClasspath.lockfile",
        "src/test/resources/gradle/dependency-locks/testCompileClasspath.lockfile",
        "grails-app/conf/gradle/catalogs/tools.toml",
        "build/classes/java/main/com/acme/gradle/Foo.class",
        "com/acme/gradle/Foo.java",
        "com/acme/gradle/Foo.class"
    })
    @DisplayName("application packages and folders named gradle do not force a JVM restart")
    void applicationGradleFoldersDoNotForceRestart(final String path) {
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifyPath(path));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifyAbsolute(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "templates/gradle/x.html",
        "src/main/resources/templates/gradle/x.html",
        "src/main/resources/static/gradle/site.css",
        "grails-app/views/gradle/index.gsp"
    })
    @DisplayName("presentation files in a folder named gradle stay at the resource tier")
    void presentationGradleFoldersStayResources(final String path) {
        assertEquals(ReloadTier.RESOURCE, classifyPath(path));
        assertEquals(ReloadTier.RESOURCE, classifyAbsolute(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "gradle/wrapper/gradle-wrapper.properties",
        "gradle/libs.versions.toml",
        "gradle/tools.versions.toml",
        "module/gradle/libs.versions.toml",
        "libs.versions.toml",
        "build-logic/libs.versions.toml",
        "gradle/publishing.gradle",
        "gradle/verification-metadata.xml",
        "module/gradle/wrapper/gradle-wrapper.properties",
        "gradle/scripts/publishing.gradle",
        "gradle/scripts/deep/publishing.gradle.kts",
        "gradle/catalogs/tools.versions.toml",
        "gradle/catalogs/tools.toml",
        "gradle/dependency-locks/testCompileClasspath.lockfile",
        "module/gradle/dependency-locks/testCompileClasspath.lockfile",
        "module/gradle/publishing.gradle",
        "module/gradle/scripts/publishing.gradle"
    })
    @DisplayName("real Gradle metadata still forces a JVM restart")
    void gradleMetadataForcesRestart(final String path) {
        assertEquals(ReloadTier.JVM_RESTART, classifyPath(path));
        assertEquals(ReloadTier.JVM_RESTART, classifyAbsolute(path));
        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(new ChangeSet(List.of(new FileChange(
            absolute("Users", "src", "checkout").resolve(path), ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    private ReloadTier classifyAbsolute(final String path) {
        return classifier.classify(new ChangeSet(List.of(new FileChange(
            absolute("Users", "gradle", "checkout").resolve(path), ChangeKind.MODIFIED, new byte[0], new byte[0]))));
    }

    @Test
    @DisplayName("presentation directories under the project root stay resources")
    void projectRelativePresentationDirectoryStaysResource() {
        final Path script = absolute("Users", "static", "checkout", "src", "main", "resources", "static", "app.js");
        final Path messages = absolute(
            "Users", "messages", "checkout", "src", "main", "resources", "messages", "app.properties");
        assertEquals(ReloadTier.RESOURCE, classifier.classify(new ChangeSet(List.of(
            new FileChange(script, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
        assertEquals(ReloadTier.RESOURCE, classifier.classify(new ChangeSet(List.of(
            new FileChange(messages, ChangeKind.MODIFIED, new byte[0], new byte[0])))));
    }

    @Test
    @DisplayName("the highest tier in a mixed batch wins")
    void highestTierWins() {
        final ReloadTier tier = classifier.classify(new ChangeSet(List.of(
            new FileChange(Path.of("grails-app/views/book/index.gsp"), ChangeKind.MODIFIED,
                new byte[0], new byte[0]),
            new FileChange(Path.of("build.gradle"), ChangeKind.MODIFIED, new byte[0], new byte[0]))));
        assertEquals(ReloadTier.JVM_RESTART, tier);
    }
}

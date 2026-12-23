package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class GormTransformCertificateTest {
    private static final String MANIFEST_PATH =
        "com/triumphinteractive/reload/engine/certified-distributions.txt";

    @Test
    void bundledManifestLoadsAllCertifiedDistributionsAndGrailsCoreHash() {
        final var manifest = GormTransformCertificate.bundledManifest();
        assertEquals(55, manifest.distributions().size());
        // Grails 9.0.0-M1 + Groovy 6.0.1
        assertEquals(Set.of("8a0c2be583d1d1e3968722c42699183bbb7c29bd"), manifest.grailsCoreHashes());
        assertTrue(manifest.distributions().contains("8a0c2be583d1d1e3968722c42699183bbb7c29bd"));
        assertTrue(manifest.distributions().contains("721a7cf16850680819e1c4fd6dc297687b390e8c"));
        // Groovy 6.0.2, which applications can select ahead of grails-bom
        assertTrue(manifest.distributions().contains("b7b181919aae133f4ec0f9654025a046e65a89a5"));
        assertTrue(manifest.distributions().contains("55a46136f48203286a3bc0b1bebacda156115feb"));
    }

    /** The 1.0.x line certifies Grails 8 and Groovy 5. This line supports neither, so it must not vouch for them. */
    @Test
    void bundledManifestCertifiesNoGrails8OrGroovy5Distribution() {
        final var manifest = GormTransformCertificate.bundledManifest();
        // grails-core 8.0.0 and 8.1.0
        assertFalse(manifest.distributions().contains("b8a5a51b6799e0a6a85988392502a9986e25efdd"));
        assertFalse(manifest.distributions().contains("e05e0921885fa22071fcd878128cca5cb1217abd"));
        // Groovy 5.1.3 and 5.1.4
        assertFalse(manifest.distributions().contains("f47a3f8947155984c8f4000d619ac9b81e03ed49"));
        assertFalse(manifest.distributions().contains("50cdd2f53814602fe7ce4ddf2584ce290a3467d0"));
    }

    /** Fails for a Groovy version, such as a -PgroovyVersion override, whose JAR was not certified yet. */
    @Test
    void theGroovyVersionUnderTestIsCertified() throws Exception {
        final Path groovy = Path.of(groovy.lang.GroovyClassLoader.class.getProtectionDomain().getCodeSource()
            .getLocation().toURI());
        assertNotNull(GormTransformCertificate.verifyCertifiedJar(groovy), groovy::toString);
    }

    @Test
    void parseManifestSupportsCommentsAndGrailsCorePrefixAndFailsClosedOnInvalidInput() {
        final var valid = GormTransformCertificate.parseManifest("""
            # Sample certified set
            grails-core:abc123def456 # grails-core 8.1.0
            0123456789abcdef0123456789abcdef01234567 # groovy 5.1.x
            """);
        assertEquals(2, valid.distributions().size());
        assertEquals(1, valid.grailsCoreHashes().size());
        assertTrue(valid.grailsCoreHashes().contains("abc123def456"));

        // Whitespace after grails-core: prefix is rejected by strict grammar.
        final var whitespacePrefix = GormTransformCertificate.parseManifest("grails-core: abc123def456\n");
        assertTrue(whitespacePrefix.distributions().isEmpty());

        // Missing grails-core marker fails closed.
        final var noCore = GormTransformCertificate.parseManifest("0123456789abcdef\n");
        assertTrue(noCore.distributions().isEmpty());
        assertTrue(noCore.grailsCoreHashes().isEmpty());

        // Malformed / non-hex / uppercase line fails closed.
        final var malformed = GormTransformCertificate.parseManifest("""
            grails-core:abc123
            NOT-A-VALID-SHA1
            """);
        assertTrue(malformed.distributions().isEmpty());
        assertFalse(malformed.grailsCoreHashes().contains("abc123"));

        // Empty or null input fails closed.
        assertTrue(GormTransformCertificate.parseManifest("").distributions().isEmpty());
        assertTrue(GormTransformCertificate.parseManifest(null).distributions().isEmpty());
    }

    @Test
    void codeSourceManifestLoadingIgnoresShadowedApplicationResources(@TempDir final Path root) throws Exception {
        final Path engineJar = root.resolve("engine.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(engineJar))) {
            out.putNextEntry(new JarEntry(MANIFEST_PATH));
            out.write("grails-core:1111111111111111111111111111111111111111\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        // Application directory ahead on a shared ClassLoader shadows the same resource path.
        final Path appResources = Files.createDirectories(root.resolve("app-resources"));
        final Path shadowed = appResources.resolve(MANIFEST_PATH);
        Files.createDirectories(shadowed.getParent());
        Files.writeString(shadowed, "grails-core:deadbeefdeadbeefdeadbeefdeadbeefdeadbeef\n");

        try (var sharedLoader = new URLClassLoader(
                new URL[] { appResources.toUri().toURL(), engineJar.toUri().toURL() }, null)) {
            // ClassLoader.getResourceAsStream would return the attacker's shadowed manifest:
            final String loaderRead = new String(
                sharedLoader.getResourceAsStream(MANIFEST_PATH).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(loaderRead.contains("deadbeef"));

            // CodeSource loading reads ONLY from engine.jar, ignoring the shadowed resource:
            final var loaded = GormTransformCertificate.loadManifestFromCodeSource(engineJar);
            assertEquals(1, loaded.distributions().size());
            assertTrue(loaded.grailsCoreHashes().contains("1111111111111111111111111111111111111111"));
            assertFalse(loaded.distributions().contains("deadbeefdeadbeefdeadbeefdeadbeefdeadbeef"));
        }

        // A JAR missing the manifest entry fails closed without falling back to any classloader.
        final Path emptyJar = root.resolve("empty.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(emptyJar))) {
            out.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        assertTrue(GormTransformCertificate.loadManifestFromCodeSource(emptyJar).distributions().isEmpty());
    }
}

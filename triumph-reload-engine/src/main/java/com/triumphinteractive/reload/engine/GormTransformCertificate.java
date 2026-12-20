package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/**
 * Verifies that every Groovy/Grails AST transform, annotation processor, extension module, and
 * Grails factory on the target classloader originates from a certified Grails 8.x/9.x or Groovy
 * 5.x/6.x distribution JAR listed in {@code certified-distributions.txt}. Any unknown,
 * loose-directory, or shadowed provider fails closed.
 */
final class GormTransformCertificate {
    private static final String MANIFEST_ENTRY =
        "com/triumphinteractive/reload/engine/certified-distributions.txt";
    private static final String GRAILS_CORE_PREFIX = "grails-core:";
    private static final Pattern HEX_SHA1 = Pattern.compile("[0-9a-f]{1,40}");

    private GormTransformCertificate() {
    }

    @FunctionalInterface
    interface Verifier {
        Certificate capture(ClassLoader loader);
    }

    record Certificate(Set<String> fingerprint, String block) {
        boolean certified() {
            return block == null;
        }
    }

    record CertifiedManifest(Set<String> distributions, Set<String> grailsCoreHashes) {
        static final CertifiedManifest EMPTY = new CertifiedManifest(Set.of(), Set.of());
    }

    // Distribution SHA-1 fingerprints loaded directly from the engine's own CodeSource (never via
    // ClassLoader.getResourceAsStream, so application resources ahead on a shared loader cannot
    // shadow the certified allowlist).
    private static final CertifiedManifest CERTIFIED_MANIFEST = loadBundledManifest();

    static CertifiedManifest bundledManifest() {
        return CERTIFIED_MANIFEST;
    }

    private static CertifiedManifest loadBundledManifest() {
        final CodeSource source = GormTransformCertificate.class.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return CertifiedManifest.EMPTY;
        }
        try {
            return loadManifestFromCodeSource(Path.of(source.getLocation().toURI()));
        } catch (final URISyntaxException | RuntimeException unavailable) {
            return CertifiedManifest.EMPTY;
        }
    }

    static CertifiedManifest loadManifestFromCodeSource(final Path codeSource) {
        if (codeSource == null) {
            return CertifiedManifest.EMPTY;
        }
        try {
            if (Files.isRegularFile(codeSource)) {
                try (JarFile jar = new JarFile(codeSource.toFile(), false)) {
                    final JarEntry entry = jar.getJarEntry(MANIFEST_ENTRY);
                    if (entry == null || entry.isDirectory()) {
                        return CertifiedManifest.EMPTY;
                    }
                    try (InputStream stream = jar.getInputStream(entry)) {
                        return parseManifest(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
            if (Files.isDirectory(codeSource)) {
                final Path direct = codeSource.resolve(MANIFEST_ENTRY);
                if (Files.isRegularFile(direct)) {
                    return parseManifest(Files.readString(direct, StandardCharsets.UTF_8));
                }
                if (codeSource.endsWith(Path.of("classes", "java", "main"))) {
                    final Path gradleResources = codeSource.resolve("../../../resources/main")
                        .normalize().resolve(MANIFEST_ENTRY);
                    if (Files.isRegularFile(gradleResources)) {
                        return parseManifest(Files.readString(gradleResources, StandardCharsets.UTF_8));
                    }
                }
            }
            return CertifiedManifest.EMPTY;
        } catch (final IOException | RuntimeException unreadable) {
            return CertifiedManifest.EMPTY;
        }
    }

    static CertifiedManifest parseManifest(final String content) {
        if (content == null) {
            return CertifiedManifest.EMPTY;
        }
        final Set<String> distributions = new LinkedHashSet<>();
        final Set<String> grailsCoreHashes = new LinkedHashSet<>();
        for (final String rawLine : content.split("\\R")) {
            final String line = rawLine.split("#", 2)[0].trim();
            if (line.isEmpty()) {
                continue;
            }
            final boolean isGrailsCore = line.startsWith(GRAILS_CORE_PREFIX);
            final String hash = isGrailsCore ? line.substring(GRAILS_CORE_PREFIX.length()) : line;
            if (!HEX_SHA1.matcher(hash).matches()) {
                return CertifiedManifest.EMPTY;
            }
            distributions.add(hash);
            if (isGrailsCore) {
                grailsCoreHashes.add(hash);
            }
        }
        if (distributions.isEmpty() || grailsCoreHashes.isEmpty()) {
            return CertifiedManifest.EMPTY;
        }
        return new CertifiedManifest(
            Collections.unmodifiableSet(distributions),
            Collections.unmodifiableSet(grailsCoreHashes));
    }

    private static final List<String> PROVIDER_RESOURCES = List.of(
        "META-INF/services/org.codehaus.groovy.transform.ASTTransformation",
        "META-INF/services/javax.annotation.processing.Processor",
        "META-INF/services/org.grails.compiler.gorm.AdditionalGormEntityTransformation",
        "META-INF/services/org.grails.datastore.gorm.services.ServiceImplementer",
        "META-INF/services/org.grails.datastore.gorm.services.ServiceImplementerAdapter",
        "META-INF/services/org.grails.compiler.injection.ClassInjector",
        "META-INF/services/org.codehaus.groovy.runtime.ExtensionModule",
        "META-INF/groovy/org.codehaus.groovy.runtime.ExtensionModule",
        "META-INF/grails.factories"
    );

    private static final List<String> REQUIRED_PROVIDERS = List.of(
        "grails.gorm.services.Service",
        "grails.gorm.transactions.Transactional",
        "grails.gorm.transactions.ReadOnly",
        "grails.gorm.transactions.NotTransactional",
        "org.grails.compiler.gorm.GormEntityTransformation",
        "org.grails.compiler.gorm.DirtyCheckingTransformer",
        "org.grails.datastore.gorm.services.transform.ServiceTransformation",
        "org.grails.datastore.gorm.transactions.transform.TransactionalTransform",
        "groovy.transform.CompileStatic",
        "grails.compiler.GrailsCompileStatic",
        "org.codehaus.groovy.control.SourceUnit",
        "org.codehaus.groovy.control.CompilerConfiguration",
        "org.codehaus.groovy.control.CompilationUnit",
        "groovy.lang.GroovyClassLoader"
    );

    private static final List<String> OPTIONAL_PROVIDERS = List.of(
        "org.grails.compiler.web.ControllerActionTransformer",
        "org.grails.compiler.web.ControllerDomainTransformer",
        "org.grails.compiler.web.converters.ConvertersDomainTransformer"
    );

    private record CertifiedJar(String hash, java.lang.ref.SoftReference<byte[]> bytes) { }

    // Retained copies of certified distribution JARs so repeated captures can verify exact byte
    // equality (stronger than SHA-1) without re-running SHA-1 over ~13 MB under C1 on every edit.
    // Soft references allow GC reclamation under memory pressure; unknown JARs are never buffered.
    private static final ConcurrentHashMap<Path, CertifiedJar> CERTIFIED_JARS = new ConcurrentHashMap<>();
    private static final Object CACHE_LOCK = new Object();

    static void clearCertifiedJarCache() {
        CERTIFIED_JARS.clear();
    }

    static String verifyCertifiedJar(final Path jar) throws IOException, NoSuchAlgorithmException {
        final Path real = jar.toRealPath();
        final CertifiedJar cached = CERTIFIED_JARS.get(real);
        if (cached != null) {
            final byte[] expected = cached.bytes().get();
            if (expected != null && matchesBytes(real, expected)) {
                return cached.hash();
            }
        }
        // Stream-hash first so an unknown or oversized JAR is never allocated into heap.
        final String hash = digest(real);
        if (!CERTIFIED_MANIFEST.distributions().contains(hash)) {
            CERTIFIED_JARS.remove(real);
            return null;
        }
        final byte[] bytes = Files.readAllBytes(real);
        // Re-hash the exact retained snapshot to rule out a concurrent modification between reads.
        if (!hash.equals(digest(bytes))) {
            CERTIFIED_JARS.remove(real);
            return null;
        }
        synchronized (CACHE_LOCK) {
            CERTIFIED_JARS.entrySet().removeIf(entry -> entry.getValue().bytes().get() == null);
            if (CERTIFIED_JARS.containsKey(real)
                || CERTIFIED_JARS.size() < CERTIFIED_MANIFEST.distributions().size()) {
                CERTIFIED_JARS.put(real, new CertifiedJar(hash, new java.lang.ref.SoftReference<>(bytes)));
            }
        }
        return hash;
    }

    static boolean matchesBytes(final Path jar, final byte[] expected) throws IOException {
        if (Files.size(jar) != expected.length) {
            return false;
        }
        final byte[] buffer = new byte[65536];
        int offset = 0;
        try (InputStream input = Files.newInputStream(jar)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (offset + count > expected.length
                    || !java.util.Arrays.equals(buffer, 0, count, expected, offset, offset + count)) {
                    return false;
                }
                offset += count;
            }
        }
        return offset == expected.length;
    }

    static String block(final ClassLoader loader) {
        return capture(loader).block();
    }

    static Certificate capture(final ClassLoader loader) {
        if (loader == null) {
            return blocked("gorm-profile-loader-unavailable");
        }
        try {
            final Map<Path, String> checked = new HashMap<>();
            final Set<String> fingerprint = new HashSet<>();
            final Set<String> providers = new HashSet<>(REQUIRED_PROVIDERS);
            boolean grailsCoreFound = false;

            for (final String resource : PROVIDER_RESOURCES) {
                final Enumeration<URL> resources = loader.getResources(resource);
                while (resources.hasMoreElements()) {
                    final URL url = resources.nextElement();
                    if (!(url.openConnection() instanceof JarURLConnection connection)) {
                        return blocked("gorm-profile-unknown-provider:" + url);
                    }
                    final Path jar = Path.of(connection.getJarFileURL().toURI());
                    if (!checked.containsKey(jar)) {
                        final String hash = verifyCertifiedJar(jar);
                        if (hash == null) {
                            return blocked("gorm-profile-unknown-provider:" + jar.getFileName());
                        }
                        checked.put(jar, hash);
                        grailsCoreFound |= CERTIFIED_MANIFEST.grailsCoreHashes().contains(hash);
                    }
                    fingerprint.add(resource + "=" + url + ":" + checked.get(jar));
                    try (InputStream input = url.openStream()) {
                        if (resource.endsWith("ExtensionModule") || resource.endsWith("grails.factories")) {
                            final Properties properties = new Properties();
                            properties.load(input);
                            for (final String key : properties.stringPropertyNames()) {
                                if (resource.endsWith("grails.factories")
                                    || Set.of("extensionClasses", "staticExtensionClasses").contains(key)) {
                                    for (final String provider : properties.getProperty(key).split(",")) {
                                        if (!provider.isBlank()) {
                                            providers.add(provider.trim());
                                        }
                                    }
                                }
                            }
                        } else {
                            final String contents = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                            for (final String line : contents.split("\\R")) {
                                final String provider = line.split("#", 2)[0].trim();
                                if (!provider.isEmpty()) {
                                    providers.add(provider);
                                }
                            }
                        }
                    }
                }
            }

            for (final String optionalProvider : OPTIONAL_PROVIDERS) {
                if (loader.getResources(optionalProvider.replace('.', '/') + ".class").hasMoreElements()) {
                    providers.add(optionalProvider);
                }
            }

            for (final String provider : providers) {
                final Class<?> type = Class.forName(provider, false, loader);
                final CodeSource origin = type.getProtectionDomain().getCodeSource();
                if (origin == null || origin.getLocation() == null) {
                    return blocked("gorm-profile-provider-origin-unavailable:" + provider);
                }
                final Path jar = Path.of(origin.getLocation().toURI());
                if (!checked.containsKey(jar)) {
                    if (!Files.isRegularFile(jar)) {
                        return blocked("gorm-profile-unknown-provider:" + provider);
                    }
                    final String hash = verifyCertifiedJar(jar);
                    if (hash == null) {
                        return blocked("gorm-profile-unknown-provider:" + provider);
                    }
                    checked.put(jar, hash);
                }
                fingerprint.add(provider + "=" + jar + ":" + checked.get(jar));
                // Groovy's compiler child may resolve classpath resources before defining the class.
                final Enumeration<URL> definitions = loader.getResources(provider.replace('.', '/') + ".class");
                boolean sawDefinition = false;
                while (definitions.hasMoreElements()) {
                    sawDefinition = true;
                    final URL definition = definitions.nextElement();
                    if (!(definition.openConnection() instanceof JarURLConnection connection)) {
                        return blocked("gorm-profile-unknown-provider:" + provider);
                    }
                    final Path definingJar = Path.of(connection.getJarFileURL().toURI());
                    if (!checked.containsKey(definingJar)) {
                        final String hash = verifyCertifiedJar(definingJar);
                        if (hash == null) {
                            return blocked("gorm-profile-unknown-provider:" + provider);
                        }
                        checked.put(definingJar, hash);
                    }
                    fingerprint.add(provider + "@" + definition + ":" + checked.get(definingJar));
                }
                if (!sawDefinition) {
                    return blocked("gorm-profile-provider-definition-unavailable:" + provider);
                }
            }
            return grailsCoreFound
                ? new Certificate(Set.copyOf(fingerprint), null)
                : blocked("gorm-profile-framework-unavailable");
        } catch (final IOException | ReflectiveOperationException | URISyntaxException
            | NoSuchAlgorithmException | LinkageError | RuntimeException failure) {
            return blocked("gorm-profile-provider-unreadable:" + failure.getMessage());
        }
    }

    private static Certificate blocked(final String reason) {
        return new Certificate(Set.of(), reason);
    }

    private static String digest(final Path jar) throws IOException, NoSuchAlgorithmException {
        final MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream input = Files.newInputStream(jar)) {
            final byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return new BigInteger(1, digest.digest()).toString(16);
    }

    private static String digest(final byte[] bytes) throws NoSuchAlgorithmException {
        final MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(bytes);
        return new BigInteger(1, digest.digest()).toString(16);
    }

    /**
     * Discovers all provider-bearing distribution JARs on {@code loader} and returns their
     * canonical paths mapped to SHA-1 digests, matching the exact discovery rules of
     * {@link #capture(ClassLoader)} so new Grails 8.x/9.x or Groovy 5.x/6.x releases can be
     * audited and appended to {@code certified-distributions.txt} after proof verification.
     */
    static Map<Path, String> discoverProviderJarHashes(final ClassLoader loader)
        throws IOException, ReflectiveOperationException, URISyntaxException, NoSuchAlgorithmException {
        final Map<Path, String> discovered = new LinkedHashMap<>();
        final Set<String> providers = new LinkedHashSet<>(REQUIRED_PROVIDERS);
        for (final String resource : PROVIDER_RESOURCES) {
            final Enumeration<URL> resources = loader.getResources(resource);
            while (resources.hasMoreElements()) {
                final URL url = resources.nextElement();
                if (!(url.openConnection() instanceof JarURLConnection connection)) {
                    throw new IOException("Non-JAR provider resource: " + url);
                }
                final Path jar = Path.of(connection.getJarFileURL().toURI()).toRealPath();
                if (!discovered.containsKey(jar)) {
                    discovered.put(jar, digest(jar));
                }
                try (InputStream input = url.openStream()) {
                    if (resource.endsWith("ExtensionModule") || resource.endsWith("grails.factories")) {
                        final Properties properties = new Properties();
                        properties.load(input);
                        for (final String key : properties.stringPropertyNames()) {
                            if (resource.endsWith("grails.factories")
                                || Set.of("extensionClasses", "staticExtensionClasses").contains(key)) {
                                for (final String provider : properties.getProperty(key).split(",")) {
                                    if (!provider.isBlank()) {
                                        providers.add(provider.trim());
                                    }
                                }
                            }
                        }
                    } else {
                        final String contents = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                        for (final String line : contents.split("\\R")) {
                            final String provider = line.split("#", 2)[0].trim();
                            if (!provider.isEmpty()) {
                                providers.add(provider);
                            }
                        }
                    }
                }
            }
        }
        for (final String optionalProvider : OPTIONAL_PROVIDERS) {
            if (loader.getResources(optionalProvider.replace('.', '/') + ".class").hasMoreElements()) {
                providers.add(optionalProvider);
            }
        }
        for (final String provider : providers) {
            final Class<?> type = Class.forName(provider, false, loader);
            final CodeSource origin = type.getProtectionDomain().getCodeSource();
            if (origin == null || origin.getLocation() == null) {
                throw new IOException("Provider origin unavailable: " + provider);
            }
            final Path originPath = Path.of(origin.getLocation().toURI());
            if (!Files.isRegularFile(originPath)) {
                throw new IOException("Non-JAR provider origin for " + provider + ": " + originPath);
            }
            final Path originJar = originPath.toRealPath();
            if (!discovered.containsKey(originJar)) {
                discovered.put(originJar, digest(originJar));
            }
            final Enumeration<URL> definitions = loader.getResources(provider.replace('.', '/') + ".class");
            boolean sawDefinition = false;
            while (definitions.hasMoreElements()) {
                sawDefinition = true;
                final URL definition = definitions.nextElement();
                if (!(definition.openConnection() instanceof JarURLConnection connection)) {
                    throw new IOException("Non-JAR provider definition for " + provider + ": " + definition);
                }
                final Path jar = Path.of(connection.getJarFileURL().toURI()).toRealPath();
                if (!discovered.containsKey(jar)) {
                    discovered.put(jar, digest(jar));
                }
            }
            if (!sawDefinition) {
                throw new IOException("Provider definition unavailable: " + provider);
            }
        }
        return Collections.unmodifiableMap(discovered);
    }
}

package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;

final class GormFinderRedefinitionTest {
    @Test
    void skipsAmbiguousAndLargeGroupsAndDoesNotFallbackAfterWorkerCloses(@TempDir final Path dir)
        throws Exception {
        final var services = dir.resolve("grails-app/services");
        final var output = dir.resolve("classes");
        final var candidates = new java.util.LinkedHashMap<Path, byte[]>();
        final Map<Path, Set<String>> ownership = new HashMap<>();
        final StringBuilder sourceText = new StringBuilder();
        for (final var name : List.of("Ambiguous", "Large", "Books")) {
            final var service = services.resolve(name + ".groovy");
            sourceText.append("class ").append(name).append(" {}\n");
            ownership.put(service, Set.of(name));
            candidates.put(service, ("abstract class " + name + " {}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (int n = 0; n < (name.equals("Large") ? 6 : 1); n++) {
                final String user = name + "Reader" + n;
                sourceText.append("class ").append(user).append(" { ").append(name).append(" value; }\n");
                if (!name.equals("Ambiguous")) {
                    ownership.put(services.resolve(user + ".groovy"), Set.of(user));
                }
            }
        }
        final var source = Files.writeString(dir.resolve("Sample.java"), sourceText);
        final var expected = List.of(services.resolve("Books.groovy"), services.resolve("BooksReader0.groovy"));
        try (var compiler = new IncrementalCompiler()) {
            assertTrue(compiler.compile(List.of(source), output).success());
            assertEquals(expected, FinderBaseline.predict(candidates, ownership, PublishedReferenceIndex.scan(output)));
            final var worker = new StagedGroovyWorker("enabled");
            worker.close();
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> worker.compileRemote(compiler, expected, dir.resolve("out"), output,
                    ClassLoader.getSystemClassLoader(), "finder-control"));
        }
    }

    @Test
    void preparedControlRequiresSameGroupSourceLoaderGenerationAndProvider(@TempDir final Path dir) throws Exception {
        final var service = dir.resolve("Books.groovy");
        final var reader = dir.resolve("Reader.groovy");
        final var paths = List.of(service, reader);
        final var original = Map.of(service, new byte[] { 1 }, reader, new byte[] { 2 });
        final var edited = Map.of(service, new byte[] { 3 }, reader, new byte[] { 2 });
        final var control = Map.of("Books", new byte[] { 4 }, "Reader", new byte[] { 5 });
        final var loader = getClass().getClassLoader();
        final var stamp = IsolatedBaselines.OutputStamp.of(dir);
        final var cached = new FinderBaseline(paths, original, loader, 1, stamp, Set.of("jar"), control);
        final var changed = proposal(paths, edited, control.keySet(), "jar", null);
        assertTrue(cached.matches(changed, original, loader, 1, stamp));
        assertFalse(cached.matches(changed, edited, loader, 1, stamp));
        assertFalse(cached.matches(changed, original, loader.getParent(), 1, stamp));
        assertFalse(cached.matches(changed, original, loader, 2, stamp));
        assertFalse(cached.matches(changed, original, loader, 1, null));
        assertFalse(cached.matches(proposal(paths.reversed(), edited, control.keySet(), "jar", null),
            original, loader, 1, stamp));
        assertFalse(cached.matches(proposal(paths, edited, Set.of("Books"), "jar", null), original, loader, 1, stamp));
        assertFalse(cached.matches(proposal(paths, edited, control.keySet(), "other", null), original, loader, 1, stamp));
        assertFalse(cached.matches(proposal(paths, edited, control.keySet(), "jar", "veto"), original, loader, 1, stamp));
        final Path disk = dir.resolve("Books.class");
        Files.write(disk, control.get("Books"));
        assertFalse(cached.matches(changed, original, loader, 1, IsolatedBaselines.OutputStamp.of(dir)));
        assertFalse(FinderBaseline.sameOutput(dir, control));
        Files.write(dir.resolve("Reader.class"), control.get("Reader"));
        assertTrue(FinderBaseline.sameOutput(dir, control));
        final var time = Files.getLastModifiedTime(disk);
        Files.write(disk, new byte[] { 6 });
        Files.setLastModifiedTime(disk, time);
        assertFalse(FinderBaseline.sameOutput(dir, control));
    }

    @Test
    void schedulesAdditionalAnalysisOnlyForPotentialAbstractServiceAdditions(@TempDir final Path directory)
        throws Exception {
        final Path source = Files.createDirectories(directory.resolve("grails-app/services")).resolve("Books.groovy");
        Files.writeString(source, "abstract class Books { String label() { 'old' } }");
        final byte[] before = Files.readAllBytes(source);
        Files.writeString(source, "abstract class Books { String label() { 'longer label' } }");
        assertFalse(GormFinderRedefinition.mayAddFinder(source, before));
        Files.writeString(source, "abstract class Books { abstract Book findByName(String n) }");
        assertTrue(GormFinderRedefinition.mayAddFinder(source, before));
        assertFalse(GormFinderRedefinition.mayAddFinder(source, null));
        assertFalse(GormFinderRedefinition.mayAddFinder(directory.resolve("Books.groovy"), before));
        Files.delete(source);
        assertFalse(GormFinderRedefinition.mayAddFinder(source, before));
    }

    @Test
    void projectsOnlyServiceAndRejectsSpeculationAfterDriftOrVeto(@TempDir final Path directory) {
        final Path service = directory.resolve("Books.groovy");
        final Path caller = directory.resolve("Reader.groovy");
        final Path other = directory.resolve("Unused.groovy");
        final Map<Path, byte[]> frozen = Map.of(service, new byte[]{1}, caller, new byte[]{2}, other, new byte[]{3});
        final List<Path> sources = List.of(service, caller);
        final var old = Map.of("Books", new byte[]{4}, "Reader", new byte[]{5}, "Books$Old", new byte[]{6});
        final var current = Map.of("Books", new byte[]{7}, "Reader", new byte[]{5}, "Books$New", new byte[]{8});
        final var owners = Map.of(service, Set.of("Books", "Books$New"), caller, Set.of("Reader"));
        final var result = new CompilationResult(true, current, owners, List.of(), Duration.ofMillis(35));
        final var inputs = Map.of(service, new byte[]{1}, caller, new byte[]{2});
        final var captured = new ReloadEngine.CapturedCompilation(result, inputs);
        final var predicted = proposal(sources, frozen, old.keySet(), "jar", null);
        final var pair = GormFinderRedefinition.pair(predicted, old, captured);
        assertNotNull(pair);
        assertEquals(Set.of(service), pair.preview().sourceSnapshot().keySet());
        assertEquals(owners.get(service), pair.preview().result().classBytes().keySet());
        assertArrayEquals(current.get("Books$New"), pair.preview().result().classBytes().get("Books$New"));
        assertEquals(current.keySet(), pair.edited().result().classBytes().keySet());
        assertEquals(old.keySet(), pair.control().keySet());
        assertTrue(pair.confirmedBy(proposal(sources, frozen, current.keySet(), "jar", null)));
        assertFalse(pair.confirmedBy(null));
        assertFalse(pair.confirmedBy(proposal(sources, frozen, current.keySet(), "jar", "rejected")));
        assertFalse(pair.confirmedBy(proposal(sources, frozen, current.keySet(), "other-jar", null)));
        assertFalse(pair.confirmedBy(proposal(List.of(service, caller, other), frozen, current.keySet(), "jar", null)));
        final var drift = new HashMap<>(frozen);
        drift.put(other, new byte[]{9});
        assertFalse(pair.confirmedBy(proposal(sources, drift, current.keySet(), "jar", null)));

        assertNull(GormFinderRedefinition.pair(predicted, Map.of("Books", new byte[]{4}), captured));
        assertNull(GormFinderRedefinition.pair(predicted, old, new ReloadEngine.CapturedCompilation(
            result, Map.of(service, new byte[]{9}, caller, new byte[]{2}))));
        assertNull(GormFinderRedefinition.pair(predicted, old, new ReloadEngine.CapturedCompilation(
            new CompilationResult(false, current, owners, List.of("failed"), Duration.ZERO), inputs)));
        assertNull(GormFinderRedefinition.pair(predicted, old, new ReloadEngine.CapturedCompilation(
            new CompilationResult(true, Map.of("Books", new byte[]{7}), owners, List.of(), Duration.ZERO), inputs)));
    }

    private static GormCompileScope.Selection proposal(final List<Path> sources, final Map<Path, byte[]> frozen,
        final Set<String> family, final String fingerprint, final String block) {
        return new GormCompileScope.Selection(sources.getFirst(), GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD,
            sources, frozen, family, Set.of(fingerprint), block, true);
    }

    private static boolean initialized;

    private static final class RetiredClosure {
        static {
            initialized = true;
        }
    }

    @Test
    void resolvesRetiredClosureWithoutInitializationAndRequiresHostAndRollbackProof() throws Exception {
        final var host = getClass();
        final String name = host.getName() + "$RetiredClosure";
        final var loader = host.getClassLoader();
        final byte[] bytes;
        try (var stream = loader.getResourceAsStream(name.replace('.', '/') + ".class")) {
            bytes = stream.readAllBytes();
        }
        final var disk = Map.of(name, bytes);
        final var retired = closureRequest(host, name, bytes, false);
        assertTrue(GormFinderRedefinition.prepareClosures(retired, loader, disk, type -> bytes));
        assertFalse(initialized);
        assertFalse(GormFinderRedefinition.prepareClosures(retired, loader, disk, type -> null));
        assertFalse(GormFinderRedefinition.prepareClosures(retired, loader, disk, type -> new byte[]{1}));
        assertFalse(GormFinderRedefinition.prepareClosures(
            closureRequest(String.class, name, bytes, false), loader, disk, type -> bytes));
        assertFalse(GormFinderRedefinition.prepareClosures(
            closureRequest(host, name, bytes, true), loader, Map.of(), type -> null));
        assertTrue(GormFinderRedefinition.prepareClosures(
            closureRequest(host, name + "New", bytes, true), loader, Map.of(), type -> null));
    }

    private static EnhancedRedefinitionRequest closureRequest(
        final Class<?> host, final String name, final byte[] bytes, final boolean created
    ) {
        final var shape = ClassShapeReader.read(bytes);
        final var owner = new EnhancedRedefinitionRequest.ClassChange(host.getName(), SERVICE, true,
            Optional.of(host), shape, shape, ShapeComparator.compare(shape, shape));
        final var output = new EnhancedRedefinitionRequest.GeneratedOutputChange(name, SERVICE,
            created ? Optional.empty() : Optional.of(shape), created ? Optional.of(shape) : Optional.empty());
        return new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD, List.of(SERVICE),
            List.of(owner), List.of(output), true);
    }

    private static final Path SERVICE = Path.of("BookService.groovy");
    private static final Path CALLER = Path.of("BookController.groovy");
    private static final Path OTHER = Path.of("Book.groovy");
    private static final Set<String> FAMILY = Set.of("BookService", "$BookServiceImplementation", "newClosure");
    private static final Map<Path, Set<String>> PREVIOUS = Map.of(
        SERVICE, Set.of("BookService", "$BookServiceImplementation", "oldClosure"),
        CALLER, Set.of("BookController"), OTHER, Set.of("Book"));
    private static final Map<Path, Set<String>> EMITTED = Map.of(SERVICE, FAMILY, CALLER, Set.of("BookController"));
    private static final Map<String, byte[]> PUBLISHED = Map.of("BookService", new byte[]{1},
        "$BookServiceImplementation", new byte[]{2}, "oldClosure", new byte[]{3},
        "BookController", new byte[]{4}, "Book", new byte[]{5});

    @Test
    void verifiesWholeFrozenApplicationAndReplacesOnlyTheRecompiledFamily() {
        assertEquals(Map.of(SERVICE, FAMILY, CALLER, Set.of("BookController"), OTHER, Set.of("Book")),
            verify(EMITTED, PUBLISHED, List.of(SERVICE)).orElseThrow());
        assertTrue(verify(EMITTED, PUBLISHED, List.of(SERVICE, CALLER)).isEmpty());
        assertTrue(verify(Map.of(SERVICE, FAMILY), PUBLISHED, List.of(SERVICE)).isEmpty());
        assertTrue(verify(Map.of(SERVICE, FAMILY, CALLER, Set.of("renamed")), PUBLISHED, List.of(SERVICE)).isEmpty());
        assertTrue(verify(Map.of(SERVICE, Set.of("Book"), CALLER, Set.of("BookController")),
            PUBLISHED, List.of(SERVICE)).isEmpty());
    }

    @Test
    void unknownMissingOrExternallyChangedOutputOutsideTheCompileScopeVetoesRedefinition() {
        final var disk = new HashMap<>(PUBLISHED);
        disk.put("Unknown", new byte[]{6});
        assertTrue(verify(EMITTED, disk, List.of(SERVICE)).isEmpty());
        disk.remove("Unknown");
        disk.remove("Book");
        assertTrue(verify(EMITTED, disk, List.of(SERVICE)).isEmpty());
        disk.put("Book", new byte[]{7});
        assertTrue(verify(EMITTED, disk, List.of(SERVICE)).isEmpty());
    }

    @Test
    void rejectsUntrustedBaselinesAndEveryDomainProfile() {
        for (final var kind : GormCompileScope.EditKind.values()) {
            final var scope = scope(kind);
            final Set<String> trusted = kind == GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
                ? Set.of("BookService") : PUBLISHED.keySet();
            assertTrue(GormFinderRedefinition.verifiedOwnership(scope, List.of(SERVICE), PREVIOUS,
                EMITTED, PUBLISHED, PUBLISHED, trusted).isEmpty());
        }
    }

    @Test
    void containsIdentifierMatchesLookbehindRegexAcrossBoundaryCases() {
        final List<String> names = List.of("CustomerService", "Foo$Bar", "A", "Item_1");
        final List<String> samples = List.of(
            "",
            "CustomerService",
            "CustomerService2",
            "MyCustomerService",
            "$CustomerService",
            "CustomerService$",
            "_CustomerService",
            "CustomerService_",
            "CustomerService.findByName(x)",
            "CustomerService2 and CustomerService!",
            "class X { Foo$Bar f; }",
            "Foo$BarBaz Foo$Bar",
            "x = A + 1",
            "AA BB A_B A$B",
            "Item_10 Item_1"
        );
        for (final String name : names) {
            final var regex = java.util.regex.Pattern.compile(
                "(?<![\\w$])" + java.util.regex.Pattern.quote(name) + "(?![\\w$])");
            for (final String sample : samples) {
                assertEquals(regex.matcher(sample).find(),
                    GormCompileScope.containsIdentifier(sample, name),
                    () -> "mismatch for name=" + name + " sample=" + sample);
            }
        }
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
            () -> GormCompileScope.containsIdentifier(null, "A"));
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
            () -> GormCompileScope.containsIdentifier("A", null));
        assertFalse(GormCompileScope.containsIdentifier("A", ""));
    }

    @Test
    void parallelClassPreloadAndSinglePassOutputStampMatchDirectScan(@TempDir final Path dir) throws Exception {
        final Path pkg = Files.createDirectories(dir.resolve("com/example"));
        final Map<String, byte[]> expected = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 80; i++) {
            final byte[] bytes = ("class-bytes-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(pkg.resolve("C" + i + ".class"), bytes);
            expected.put("com.example.C" + i, bytes);
        }
        final PublishedClassBytes scanned = PublishedClassBytes.scan(dir, Files::readAllBytes);
        assertEquals(IsolatedBaselines.OutputStamp.of(dir), scanned.outputStamp());
        assertTrue(FinderBaseline.sameOutput(scanned, expected));
        for (final var entry : expected.entrySet()) {
            assertArrayEquals(entry.getValue(), scanned.get(entry.getKey()));
        }
        // Modifying an unrelated file on disk changes the live OutputStamp and fails a fresh scan.
        Files.write(pkg.resolve("C42.class"), new byte[] { 9, 9, 9 });
        assertFalse(scanned.outputStamp().equals(IsolatedBaselines.OutputStamp.of(dir)));
        final PublishedClassBytes rescanned = PublishedClassBytes.scan(dir, Files::readAllBytes);
        assertFalse(FinderBaseline.sameOutput(rescanned, expected));
    }

    @Test
    void certifiedJarByteCheckAndVerifyCacheRejectUnknownAndTamperedJars(@TempDir final Path dir) throws Exception {
        GormTransformCertificate.clearCertifiedJarCache();
        final Path jar = dir.resolve("test.jar");
        final byte[] original = new byte[128 * 1024 + 17];
        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) (i * 31);
        }
        Files.write(jar, original);
        assertTrue(GormTransformCertificate.matchesBytes(jar, original));
        assertNull(GormTransformCertificate.verifyCertifiedJar(jar));
        final byte[] tampered = original.clone();
        tampered[original.length - 1] ^= 1;
        Files.write(jar, tampered);
        assertFalse(GormTransformCertificate.matchesBytes(jar, original));
        assertNull(GormTransformCertificate.verifyCertifiedJar(jar));
        Files.write(jar, new byte[] { 1, 2, 3 });
        assertFalse(GormTransformCertificate.matchesBytes(jar, original));
    }

    private static Optional<Map<Path, Set<String>>> verify(final Map<Path, Set<String>> emitted,
        final Map<String, byte[]> disk, final List<Path> presented) {
        return GormFinderRedefinition.verifiedOwnership(scope(GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD),
            presented, PREVIOUS, emitted, PUBLISHED, disk, PUBLISHED.keySet());
    }

    private static GormCompileScope.Selection scope(final GormCompileScope.EditKind kind) {
        return new GormCompileScope.Selection(SERVICE, kind, List.of(SERVICE, CALLER),
            Map.of(SERVICE, new byte[]{1}, CALLER, new byte[]{2}, OTHER, new byte[]{3}), FAMILY, Set.of(), null);
    }
}

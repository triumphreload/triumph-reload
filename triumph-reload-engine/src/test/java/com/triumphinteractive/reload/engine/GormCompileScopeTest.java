package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.core.ReloadListener;
import com.triumphinteractive.reload.core.ReloadTier;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class GormCompileScopeTest {
    private static final GormTransformCertificate.Verifier CERTIFIED_FOR_TEST =
        loader -> new GormTransformCertificate.Certificate(Set.of("test-gorm-cert-v1"), null);

    @TempDir
    Path temporary;

    @Test
    void cachedModelsMatchContentParserAndActualLookupsAcrossRebuiltContexts() throws Exception {
        final Path path = temporary.resolve("grails-app/domain/example/Invoice.groovy");
        final byte[] source = "package example; class Invoice { String code }".getBytes(StandardCharsets.UTF_8);
        final var cache = new GormCompileScope.SourceCache();
        final ClassLoader loader = getClass().getClassLoader();
        final var environment = new GormSourceModel.Environment(loader, Set.of("example.Invoice"));
        final var original = cache.read(path, source, environment);
        assertEquals("java.lang.String", original.fields().get("code").type().resolvedName());
        assertSame(original, cache.read(path, source.clone(), new GormSourceModel.Environment(loader,
            Set.of("example.Invoice", "example.$GeneratedImplementation$_closure2"))));
        final var shadow = cache.read(path, source,
            new GormSourceModel.Environment(loader, Set.of("example.Invoice", "example.String")));
        assertEquals("example.String", shadow.fields().get("code").type().resolvedName());
        final var restored = cache.read(path, source, environment);
        assertEquals(original, restored);
        try (URLClassLoader other = new URLClassLoader(new URL[0], loader)) {
            final var second = new GormSourceModel.Environment(other, Set.of("example.Invoice"));
            assertSame(restored, cache.read(path, source, second));
            Files.write(Files.createDirectories(temporary.resolve("example")).resolve("String.class"), new byte[0]);
            try (var replacement = new URLClassLoader(new URL[]{temporary.toUri().toURL()}, loader)) {
                final var shadowed = cache.read(path, source,
                    new GormSourceModel.Environment(replacement, Set.of("example.Invoice")));
                assertNotSame(restored, shadowed);
                assertEquals("example.String", shadowed.fields().get("code").type().resolvedName());
            }
            assertEquals(restored, cache.read(path, source, second));
            source[new String(source, StandardCharsets.UTF_8).indexOf("code")] = 'm';
            final var edited = cache.read(path, source, second);
            assertTrue(edited.fields().containsKey("mode"));
            cache.clear();
            assertNotSame(edited, cache.read(path, source, second));
        }
    }

    @Test
    void cachedModelsCannotHideAClassAddedToTheSameLoaderOrAnApplicationAnnotationShadow() throws Exception {
        final Path path = temporary.resolve("grails-app/domain/example/Invoice.groovy");
        final byte[] source = "package example; @Deprecated class Invoice { String code }".getBytes(StandardCharsets.UTF_8);
        final var cache = new GormCompileScope.SourceCache();
        try (URLClassLoader loader = new URLClassLoader(
            new URL[]{temporary.toUri().toURL()}, getClass().getClassLoader())) {
            cache.warm(Map.of(path, source), Map.of(path, Set.of("example.Invoice")), loader);
            final var initial = cache.read(path, source, new GormSourceModel.Environment(loader, Set.of()));
            assertSame(initial, cache.read(path, source, new GormSourceModel.Environment(loader, Set.of())));
            assertThrows(IllegalArgumentException.class, () -> cache.read(path, source,
                new GormSourceModel.Environment(loader, Set.of("java.lang.Deprecated"))));
            final Path resource = Files.createDirectories(temporary.resolve("example")).resolve("Deprecated.class");
            Files.write(resource, new byte[0]);
            assertThrows(IllegalArgumentException.class, () -> cache.read(path, source,
                new GormSourceModel.Environment(loader, Set.of())));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "scalar-bigdecimal",
        "scalar-with-import-and-constraint",
        "basic-collection",
        "basic-collection-additive",
        "constraint-modify",
        "constraint-reorder"
    })
    void certifiesGeneralDomainEditsWithoutLiteralBenchmarkMatching(final String scenario) throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("domain-" + scenario));
        final Path output = temporary.resolve("classes-" + scenario);
        final Path domain = root.resolve("grails-app/domain/example/Invoice.groovy");
        final Path service = root.resolve("grails-app/services/example/InvoiceService.groovy");
        final Path caller = root.resolve("example/InvoiceCaller.groovy");
        final Path unrelated = root.resolve("example/UnrelatedReport.java");
        Files.createDirectories(domain.getParent());
        Files.createDirectories(service.getParent());
        Files.createDirectories(caller.getParent());

        final String baseDomain = """
            package example
            class Invoice {
                String code
                String status
                static hasMany = [tags: String]
                static constraints = {
                    code blank: false
                    status inList: ['DRAFT', 'SENT']
                }
            }
            """;
        final String originalDomain = "basic-collection".equals(scenario)
            ? baseDomain.replace("    static hasMany = [tags: String]\n", "")
            : baseDomain;
        Files.writeString(domain, originalDomain);
        Files.writeString(service, """
            package example
            import grails.gorm.services.Service
            import example.Invoice as BillingRecord
            @Service(BillingRecord)
            abstract class InvoiceService {
                abstract BillingRecord get(Serializable id)
            }
            """);
        Files.writeString(caller, """
            package example
            class InvoiceCaller {
                InvoiceService service
            }
            """);
        Files.writeString(unrelated, """
            package example;
            public class UnrelatedReport {
                public static final String LITERAL = "Invoice InvoiceService InvoiceCaller";
            }
            """);

        final List<Path> universe = List.of(domain, service, caller, unrelated);
        final Map<Path, byte[]> committed = readAll(universe);
        try (URLClassLoader loader = GormSourceModelTest.stubGormAnnotationsLoader(temporary.resolve("stubs-" + scenario));
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, loader);
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);

            // Match ReloadEngine's two baselines. The published application is joint-compiled,
            // while the compiler comparison is a fresh compile of only the edited source.
            final CompilationResult previous = compiler.compile(
                List.of(domain), temporary.resolve("previous-" + scenario), output, loader);
            assertTrue(previous.success(), () -> previous.diagnostics().toString());

            final String editedDomain = switch (scenario) {
                case "scalar-bigdecimal" -> originalDomain.replace(
                    "    String status\n", "    String status\n    BigDecimal taxAmount\n");
                case "scalar-with-import-and-constraint" -> originalDomain
                    .replace("package example\n", "package example\nimport java.time.LocalDate\n")
                    .replace("    String status\n", "    String status\n    LocalDate dueDate\n")
                    .replace("        code blank: false\n",
                        "        code blank: false\n        dueDate nullable: true\n");
                case "basic-collection" -> originalDomain.replace(
                    "    static constraints = {",
                    "    static hasMany = [notes: String]\n    static constraints = {");
                case "basic-collection-additive" -> originalDomain.replace(
                    "static hasMany = [tags: String]",
                    "static hasMany = [tags: String, codes: Integer]");
                case "constraint-modify" -> originalDomain.replace(
                    "status inList: ['DRAFT', 'SENT']",
                    "status inList: ['DRAFT', 'SENT', 'PAID']");
                case "constraint-reorder" -> originalDomain.replace(
                    "        code blank: false\n        status inList: ['DRAFT', 'SENT']",
                    "        status inList: ['DRAFT', 'SENT']\n        code blank: false");
                default -> throw new AssertionError(scenario);
            };
            Files.writeString(domain, editedDomain);
            final CompilationResult preview = compiler.compile(
                List.of(domain), temporary.resolve("preview-" + scenario), output, loader);
            assertTrue(preview.success(), () -> preview.diagnostics().toString());

            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                universe, List.of(domain), committed, baseline.sourceOwnership(), preview.sourceOwnership(),
                previous.classBytes(), baseline.classBytes(), index, loader, CERTIFIED_FOR_TEST);

            assertTrue(selection.certified(), () -> scenario + " blocked: " + selection.block());
            if ("scalar-bigdecimal".equals(scenario)) {
                final var cache = new GormCompileScope.SourceCache();
                cache.warm(committed, baseline.sourceOwnership(), loader);
                final var inputs = new GormCompileScope.Inputs(universe, List.of(domain), committed,
                    baseline.sourceOwnership(), preview.sourceOwnership(), previous.classBytes(),
                    baseline.classBytes(), index, loader, null);
                final var indexed = new AtomicBoolean();
                final var warmed = GormCompileScope.select(inputs, CERTIFIED_FOR_TEST, cache, snapshot -> {
                    assertFalse(indexed.getAndSet(true), "one import index for the entire snapshot");
                    assertEquals(Set.copyOf(universe), snapshot.keySet());
                    assertArrayEquals(editedDomain.getBytes(StandardCharsets.UTF_8), snapshot.get(domain));
                    return names -> Set.of();
                });
                assertTrue(indexed.get());
                assertTrue(warmed.certified(), warmed.block());
                assertEquals(selection.sources(), warmed.sources());
                Files.writeString(unrelated, "class UnrelatedReport {}");
                assertEquals("gorm-profile-unfrozen-source",
                    GormCompileScope.select(inputs, CERTIFIED_FOR_TEST, cache, snapshot -> names -> Set.of()).block());
                Files.write(unrelated, committed.get(unrelated));
            }
            final GormCompileScope.EditKind expectedKind = switch (scenario) {
                case "scalar-bigdecimal", "scalar-with-import-and-constraint" ->
                    GormCompileScope.EditKind.DOMAIN_SCALAR_PROPERTY_ADD;
                case "basic-collection", "basic-collection-additive" ->
                    GormCompileScope.EditKind.DOMAIN_BASIC_COLLECTION_ADD;
                default -> GormCompileScope.EditKind.DOMAIN_CONSTRAINT_EDIT;
            };
            assertEquals(expectedKind, selection.editKind());
            assertTrue(selection.sources().containsAll(List.of(
                domain.toAbsolutePath().normalize(),
                service.toAbsolutePath().normalize(),
                caller.toAbsolutePath().normalize())), () -> selection.sources().toString());
            assertFalse(selection.sources().contains(unrelated.toAbsolutePath().normalize()),
                () -> "Unrelated Java source should not be selected: " + selection.sources());

            final CompilationResult candidate = compiler.compile(
                selection.sources(), temporary.resolve("candidate-" + scenario), output, loader);
            assertTrue(candidate.success(), () -> candidate.diagnostics().toString());
            assertDoesNotThrow(() -> GormCompileScope.validate(
                selection, candidate.sourceOwnership(), candidate.classBytes(),
                baseline.sourceOwnership(), previous.classBytes(), baseline.classBytes(), loader));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "abstract-findBy",
        "abstract-findAllBy-inList-map",
        "abstract-countBy-readOnly",
        "interface-findBy",
        "interface-existsBy"
    })
    void certifiesAbstractAndInterfaceGeneratedFindersAndExcludesUnrelatedSources(final String scenario)
        throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("service-" + scenario));
        final Path output = temporary.resolve("service-classes-" + scenario);
        final Path domain = root.resolve("grails-app/domain/example/LedgerEntry.groovy");
        final Path service = root.resolve("grails-app/services/example/LedgerEntryService.groovy");
        final Path caller = root.resolve("example/LedgerCaller.groovy");
        final Path unrelated = root.resolve("example/Unrelated.java");
        Files.createDirectories(domain.getParent());
        Files.createDirectories(service.getParent());
        Files.createDirectories(caller.getParent());

        Files.writeString(domain, """
            package example
            class LedgerEntry {
                String reference
                String status
            }
            """);
        final boolean asInterface = scenario.startsWith("interface-");
        final String originalService = asInterface ? """
            package example
            import grails.gorm.services.Service
            @Service(LedgerEntry)
            interface LedgerEntryService {
                LedgerEntry get(Serializable id)
            }
            """ : """
            package example
            import grails.gorm.services.Service
            import grails.gorm.transactions.ReadOnly
            @Service(LedgerEntry)
            abstract class LedgerEntryService {
                abstract LedgerEntry get(Serializable id)
                String marker() { 'v1' }
            }
            """;
        Files.writeString(service, originalService);
        Files.writeString(caller, """
            package example
            class LedgerCaller {
                LedgerEntryService ledgerEntryService
            }
            """);
        Files.writeString(unrelated, """
            package example;
            public class Unrelated {
                public static final String INFO = "LedgerEntryService LedgerCaller";
            }
            """);

        final List<Path> universe = List.of(domain, service, caller, unrelated);
        final Map<Path, byte[]> committed = readAll(universe);
        try (URLClassLoader loader = GormSourceModelTest.stubGormAnnotationsLoader(temporary.resolve("svc-stubs-" + scenario));
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, loader);
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);

            final String addedMethod = switch (scenario) {
                case "abstract-findBy" -> "    abstract LedgerEntry findByReference(String reference)\n";
                case "abstract-findAllBy-inList-map" ->
                    "    abstract List<LedgerEntry> findAllByStatusInList(List<String> statuses, Map args)\n";
                case "abstract-countBy-readOnly" ->
                    "    @ReadOnly\n    abstract Number countByStatus(String status)\n";
                case "interface-findBy" -> "    LedgerEntry findByReference(String reference)\n";
                case "interface-existsBy" -> "    boolean existsByReference(String reference)\n";
                default -> throw new AssertionError(scenario);
            };
            final String editedService = originalService.replace(
                asInterface ? "    LedgerEntry get(Serializable id)\n"
                    : "    abstract LedgerEntry get(Serializable id)\n",
                addedMethod + (asInterface ? "    LedgerEntry get(Serializable id)\n"
                    : "    abstract LedgerEntry get(Serializable id)\n"));
            Files.writeString(service, editedService);
            final CompilationResult preview = compiler.compile(
                List.of(service), temporary.resolve("svc-preview-" + scenario), output, loader);
            assertTrue(preview.success(), () -> preview.diagnostics().toString());

            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                universe, List.of(service), committed, baseline.sourceOwnership(), preview.sourceOwnership(),
                baseline.classBytes(), baseline.classBytes(), index, loader, CERTIFIED_FOR_TEST);

            assertTrue(selection.certified(), () -> scenario + " blocked: " + selection.block());
            assertEquals(GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD, selection.editKind());
            assertTrue(selection.sources().containsAll(List.of(
                service.toAbsolutePath().normalize(),
                caller.toAbsolutePath().normalize())), () -> selection.sources().toString());
            assertFalse(selection.sources().contains(unrelated.toAbsolutePath().normalize()));
            assertFalse(selection.sources().contains(domain.toAbsolutePath().normalize()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "delete-scalar",
        "change-field-type",
        "private-field-add",
        "two-domain-hasMany",
        "belongsTo-add",
        "domain-typed-property",
        "remove-constraints",
        "remove-hasMany-entry",
        "validator-closure",
        "reserved-id-property",
        "reserved-dirty-property",
        "superclass-change",
        "added-method",
        "static-constant-add"
    })
    void rejectsUnsupportedOrRevertedDomainEditsToRetainFullCompileGuard(final String scenario) throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("neg-dom-" + scenario));
        final Path output = temporary.resolve("neg-dom-classes-" + scenario);
        final Path domain = root.resolve("grails-app/domain/example/Account.groovy");
        final Path otherDomain = root.resolve("grails-app/domain/example/Contact.groovy");
        Files.createDirectories(domain.getParent());

        final String original = """
            package example
            class Account {
                String title
                String status
                static hasMany = [tags: String]
                static constraints = {
                    title blank: false
                    status inList: ['OPEN', 'CLOSED']
                }
            }
            """;
        Files.writeString(domain, original);
        Files.writeString(otherDomain, "package example\nclass Contact {\n    String name\n}\n");
        final List<Path> universe = List.of(domain, otherDomain);
        final Map<Path, byte[]> committed = readAll(universe);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, getClass().getClassLoader());
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);

            final String edited = switch (scenario) {
                case "delete-scalar" -> original.replace("    String status\n", "")
                    .replace("        status inList: ['OPEN', 'CLOSED']\n", "");
                case "change-field-type" -> original.replace("    String status\n", "    Integer status\n");
                case "private-field-add" -> original.replace("    String status\n",
                    "    String status\n    private String secret\n");
                case "two-domain-hasMany" -> original.replace("static hasMany = [tags: String]",
                    "static hasMany = [tags: String, contacts: Contact]");
                case "belongsTo-add" -> original.replace("static hasMany = [tags: String]",
                    "static hasMany = [tags: String]\n    static belongsTo = [contact: Contact]");
                case "domain-typed-property" -> original.replace("    String status\n",
                    "    String status\n    Contact primaryContact\n");
                case "remove-constraints" -> """
                    package example
                    class Account {
                        String title
                        String status
                        static hasMany = [tags: String]
                    }
                    """;
                case "remove-hasMany-entry" -> original.replace("    static hasMany = [tags: String]\n", "");
                case "validator-closure" -> original.replace("title blank: false",
                    "title blank: false, validator: { val -> val != 'bad' }");
                case "reserved-id-property" -> original.replace("    String status\n",
                    "    String status\n    Long id\n");
                case "reserved-dirty-property" -> original.replace("    String status\n",
                    "    String status\n    boolean dirty\n");
                case "superclass-change" -> original.replace("class Account {", "class Account extends Contact {");
                case "added-method" -> original.replace("    static constraints = {",
                    "    String helper() { 'x' }\n    static constraints = {");
                case "static-constant-add" -> original.replace("    String status\n",
                    "    String status\n    static final String KIND = 'A'\n");
                default -> throw new AssertionError(scenario);
            };
            Files.writeString(domain, edited);
            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                universe, List.of(domain), committed, baseline.sourceOwnership(), Map.of(),
                baseline.classBytes(), baseline.classBytes(), index, getClass().getClassLoader(),
                CERTIFIED_FOR_TEST);
            assertFalse(selection.certified(), () -> scenario + " must not certify");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "delete-finder",
        "overload-existing",
        "mutating-deleteBy",
        "concrete-method-add",
        "edit-existing-body",
        "wrong-return-type",
        "foreign-domain-param"
    })
    void rejectsUnsupportedOrRevertedServiceEdits(final String scenario) throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("neg-svc-" + scenario));
        final Path output = temporary.resolve("neg-svc-classes-" + scenario);
        final Path domain = root.resolve("grails-app/domain/example/Invoice.groovy");
        final Path foreignDomain = root.resolve("grails-app/domain/example/Vendor.groovy");
        final Path service = root.resolve("grails-app/services/example/InvoiceService.groovy");
        Files.createDirectories(domain.getParent());
        Files.createDirectories(service.getParent());

        Files.writeString(domain, "package example\nclass Invoice {\n    String code\n    String status\n}\n");
        Files.writeString(foreignDomain, "package example\nclass Vendor {\n    String name\n}\n");
        final String original = """
            package example
            import grails.gorm.services.Service
            @Service(Invoice)
            abstract class InvoiceService {
                abstract Invoice get(Serializable id)
                abstract List<Invoice> findAllByStatus(String status)
                String marker() { 'v1' }
            }
            """;
        Files.writeString(service, original);
        final List<Path> universe = List.of(domain, foreignDomain, service);
        final Map<Path, byte[]> committed = readAll(universe);
        try (URLClassLoader loader = GormSourceModelTest.stubGormAnnotationsLoader(temporary.resolve("neg-svc-stubs-" + scenario));
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, loader);
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);

            final String edited = switch (scenario) {
                case "delete-finder" -> original.replace("    abstract List<Invoice> findAllByStatus(String status)\n", "");
                case "overload-existing" -> original.replace("    String marker() { 'v1' }\n",
                    "    abstract List<Invoice> findAllByStatus(String status, Map args)\n    String marker() { 'v1' }\n");
                case "mutating-deleteBy" -> original.replace("    String marker() { 'v1' }\n",
                    "    abstract void deleteByStatus(String status)\n    String marker() { 'v1' }\n");
                case "concrete-method-add" -> original.replace("    String marker() { 'v1' }\n",
                    "    String extra() { 'v2' }\n    String marker() { 'v1' }\n");
                case "edit-existing-body" -> original.replace("    String marker() { 'v1' }\n",
                    "    abstract Invoice findByCode(String code)\n    String marker() { 'v2' }\n");
                case "wrong-return-type" -> original.replace("    String marker() { 'v1' }\n",
                    "    abstract Vendor findByCode(String code)\n    String marker() { 'v1' }\n");
                case "foreign-domain-param" -> original.replace("    String marker() { 'v1' }\n",
                    "    abstract Invoice findByVendor(Vendor vendor)\n    String marker() { 'v1' }\n");
                default -> throw new AssertionError(scenario);
            };
            Files.writeString(service, edited);
            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                universe, List.of(service), committed, baseline.sourceOwnership(), Map.of(),
                baseline.classBytes(), baseline.classBytes(), index, loader, CERTIFIED_FOR_TEST);
            assertFalse(selection.certified(), () -> scenario + " must not certify");
        }
    }

    @Test
    void externalSubclassOfEditedDomainOrServiceDisablesNarrowProfileWhileInternalImplementationPasses()
        throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("subclass-test"));
        final Path output = temporary.resolve("subclass-classes");
        final Path domain = root.resolve("grails-app/domain/example/Invoice.groovy");
        final Path subDomain = root.resolve("grails-app/domain/example/SpecialInvoice.groovy");
        Files.createDirectories(domain.getParent());
        final String original = "package example\nclass Invoice {\n    String code\n}\n";
        Files.writeString(domain, original);
        Files.writeString(subDomain, "package example\nclass SpecialInvoice extends Invoice {}\n");
        final List<Path> universe = List.of(domain, subDomain);
        final Map<Path, byte[]> committed = readAll(universe);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, getClass().getClassLoader());
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
            Files.writeString(domain, original.replace("    String code\n", "    String code\n    String note\n"));
            final GormCompileScope.Selection blocked = ReloadEngine.selectGormStructuralScope(
                universe, List.of(domain), committed, baseline.sourceOwnership(), Map.of(),
                baseline.classBytes(), baseline.classBytes(), index, getClass().getClassLoader(),
                CERTIFIED_FOR_TEST);
            assertFalse(blocked.certified());
            assertEquals("gorm-profile-external-subclass:example.SpecialInvoice", blocked.block());
        }

        // Now verify internal $InvoiceServiceImplementation owned by the same service source IS allowed.
        final Path svcRoot = Files.createDirectories(temporary.resolve("internal-impl-src"));
        final Path svcOutput = temporary.resolve("internal-impl-classes");
        final Path inv = svcRoot.resolve("grails-app/domain/example/Invoice.groovy");
        final Path svc = svcRoot.resolve("grails-app/services/example/InvoiceService.groovy");
        Files.createDirectories(inv.getParent());
        Files.createDirectories(svc.getParent());
        Files.writeString(inv, "package example\nclass Invoice {\n    String code\n}\n");
        final String svcOrig = """
            package example
            import grails.gorm.services.Service
            @Service(Invoice)
            abstract class InvoiceService {
                abstract Invoice get(Serializable id)
            }
            """;
        Files.writeString(svc, svcOrig);
        final List<Path> svcUniverse = List.of(inv, svc);
        final Map<Path, byte[]> svcCommitted = readAll(svcUniverse);
        try (URLClassLoader loader = GormSourceModelTest.stubGormAnnotationsLoader(temporary.resolve("internal-stubs"));
             IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(svcUniverse, svcOutput, svcOutput, loader);
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            // Write a synthetic $InvoiceServiceImplementation extending InvoiceService owned by svc.
            final byte[] implBytes = subclassBytes("example/$InvoiceServiceImplementation", "example/InvoiceService");
            final Path implFile = svcOutput.resolve("example/$InvoiceServiceImplementation.class");
            Files.write(implFile, implBytes);
            final Map<Path, Set<String>> oldOwnership = new LinkedHashMap<>(baseline.sourceOwnership());
            final Set<String> svcOwned = new LinkedHashSet<>(oldOwnership.get(svc.toAbsolutePath().normalize()));
            svcOwned.add("example.$InvoiceServiceImplementation");
            oldOwnership.put(svc.toAbsolutePath().normalize(), Set.copyOf(svcOwned));
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(svcOutput);

            Files.writeString(svc, svcOrig.replace(
                "    abstract Invoice get(Serializable id)\n",
                "    abstract Invoice findByCode(String code)\n    abstract Invoice get(Serializable id)\n"));
            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                svcUniverse, List.of(svc), svcCommitted, oldOwnership, Map.of(),
                baseline.classBytes(), baseline.classBytes(), index, loader, CERTIFIED_FOR_TEST);
            assertTrue(selection.certified(), () -> "Internal implementation subclass should pass: " + selection.block());
            assertEquals(GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD, selection.editKind());
        }
    }

    @Test
    void wildcardStaticImportOfEditedDomainDisablesNarrowProfile() throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("static-import-src"));
        final Path output = temporary.resolve("static-import-classes");
        final Path domain = root.resolve("grails-app/domain/example/Invoice.groovy");
        final Path importer = root.resolve("example/WildcardImporter.groovy");
        Files.createDirectories(domain.getParent());
        Files.createDirectories(importer.getParent());
        final String original = "package example\nclass Invoice {\n    String code\n}\n";
        Files.writeString(domain, original);
        Files.writeString(importer, "package example\nimport static example.Invoice.*\nclass WildcardImporter {}\n");
        final List<Path> universe = List.of(domain, importer);
        final Map<Path, byte[]> committed = readAll(universe);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(universe, output, output, getClass().getClassLoader());
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
            final PublishedReferenceIndex index = PublishedReferenceIndex.scan(output);
            Files.writeString(domain, original.replace("    String code\n", "    String code\n    String note\n"));
            final GormCompileScope.Selection selection = ReloadEngine.selectGormStructuralScope(
                universe, List.of(domain), committed, baseline.sourceOwnership(), Map.of(),
                baseline.classBytes(), baseline.classBytes(), index, getClass().getClassLoader(),
                CERTIFIED_FOR_TEST);
            assertFalse(selection.certified());
            assertEquals("gorm-profile-static-import", selection.block());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "instanceConvertersApi:Lorg/grails/plugins/converters/api/ConvertersApi;",
        "instanceControllersDomainBindingApi:Lorg/grails/plugins/web/controllers/api/ControllersDomainBindingApi;"
    })
    void missingLegacyGrailsApiFieldsAreNeverWaivedAgainstCompilerOrPublishedBaseline(final String fieldSpec) {
        final String[] parts = fieldSpec.split(":", 2);
        final Path source = temporary.resolve("grails-app/domain/example/Invoice.groovy");
        final GormCompileScope.Selection selection = new GormCompileScope.Selection(
            source, GormCompileScope.EditKind.DOMAIN_SCALAR_PROPERTY_ADD,
            List.of(source), Map.of(), Set.of("example.Invoice"), Set.of("fp"), null);
        final byte[] withApiField = domainWithPrivateStaticField("example/Invoice", parts[0], parts[1]);
        final byte[] missingApiField = plainClassBytes("example/Invoice", false);

        // Must fail when missing relative to same-compiler previous bytes (even with zero surviving references).
        final IOException compilerFailure = assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection,
            Map.of(source, Set.of("example.Invoice")),
            Map.of("example.Invoice", missingApiField),
            Map.of(source, Set.of("example.Invoice")),
            Map.of("example.Invoice", withApiField),
            Map.of(),
            getClass().getClassLoader()));
        assertTrue(compilerFailure.getMessage().contains(parts[0]), compilerFailure::getMessage);

        // Must ALSO fail when missing relative to published previous bytes (even if same-compiler baseline also lost it).
        final IOException publishedFailure = assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection,
            Map.of(source, Set.of("example.Invoice")),
            Map.of("example.Invoice", missingApiField),
            Map.of(source, Set.of("example.Invoice")),
            Map.of("example.Invoice", missingApiField),
            Map.of("example.Invoice", withApiField),
            getClass().getClassLoader()));
        assertTrue(publishedFailure.getMessage().contains(parts[0]), publishedFailure::getMessage);
    }

    @Test
    void validationAcceptsRenumberedGeneratedClosuresAndVetoesRemovedReferenceOrDuplicateOutput() throws Exception {
        final Path source = temporary.resolve("grails-app/services/example/InvoiceService.groovy");
        final GormCompileScope.Selection selection = new GormCompileScope.Selection(
            source, GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD,
            List.of(source), Map.of(),
            Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation",
                "example.$InvoiceServiceImplementation$_get_closure4"),
            Set.of("fp"), null);
        final byte[] serviceBytes = plainClassBytes("example/InvoiceService", false);
        final byte[] implBytes = subclassBytes("example/$InvoiceServiceImplementation", "example/InvoiceService");
        final byte[] newClosureBytes = generatedClosureBytes("example/$InvoiceServiceImplementation$_get_closure5");

        // Clean renumbering passes validation.
        assertDoesNotThrow(() -> GormCompileScope.validate(
            selection,
            Map.of(source, Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation",
                "example.$InvoiceServiceImplementation$_get_closure5")),
            Map.of("example.InvoiceService", serviceBytes,
                "example.$InvoiceServiceImplementation", implBytes,
                "example.$InvoiceServiceImplementation$_get_closure5", newClosureBytes),
            Map.of(source, Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation",
                "example.$InvoiceServiceImplementation$_get_closure4")),
            Map.of("example.InvoiceService", serviceBytes, "example.$InvoiceServiceImplementation", implBytes),
            Map.of("example.InvoiceService", serviceBytes, "example.$InvoiceServiceImplementation", implBytes),
            getClass().getClassLoader()));

        // Retaining a bytecode reference to the deleted old-only closure vetoes publication.
        final byte[] staleReferencer = classReferencing("example/InvoiceService",
            "example/$InvoiceServiceImplementation$_get_closure4");
        assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection,
            Map.of(source, Set.of("example.InvoiceService")),
            Map.of("example.InvoiceService", staleReferencer),
            Map.of(source, Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation$_get_closure4")),
            Map.of("example.InvoiceService", serviceBytes),
            Map.of(),
            getClass().getClassLoader()));

        // Duplicate obsolete class output across two classpath roots vetoes publication.
        final Path rootA = Files.createDirectories(temporary.resolve("dup-a/example"));
        final Path rootB = Files.createDirectories(temporary.resolve("dup-b/example"));
        final byte[] oldClosure = generatedClosureBytes("example/$InvoiceServiceImplementation$_get_closure4");
        Files.write(rootA.resolve("$InvoiceServiceImplementation$_get_closure4.class"), oldClosure);
        Files.write(rootB.resolve("$InvoiceServiceImplementation$_get_closure4.class"), oldClosure);
        try (URLClassLoader dupLoader = new URLClassLoader(
            new URL[] {temporary.resolve("dup-a").toUri().toURL(), temporary.resolve("dup-b").toUri().toURL()},
            getClass().getClassLoader())) {
            final IOException dupError = assertThrows(IOException.class, () -> GormCompileScope.validate(
                selection,
                Map.of(source, Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation",
                    "example.$InvoiceServiceImplementation$_get_closure5")),
                Map.of("example.InvoiceService", serviceBytes,
                    "example.$InvoiceServiceImplementation", implBytes,
                    "example.$InvoiceServiceImplementation$_get_closure5", newClosureBytes),
                Map.of(source, Set.of("example.InvoiceService", "example.$InvoiceServiceImplementation",
                    "example.$InvoiceServiceImplementation$_get_closure4")),
                Map.of("example.InvoiceService", serviceBytes, "example.$InvoiceServiceImplementation", implBytes),
                Map.of(),
                dupLoader));
            assertTrue(dupError.getMessage().contains("Duplicate obsolete GORM output"), dupError::getMessage);
        }
    }

    @Test
    void validationRejectsActualFieldRemovalHierarchyChangeAndMissingBaseline() {
        final Path source = temporary.resolve("grails-app/domain/example/Invoice.groovy");
        final GormCompileScope.Selection selection = new GormCompileScope.Selection(
            source, GormCompileScope.EditKind.DOMAIN_SCALAR_PROPERTY_ADD,
            List.of(source), Map.of(), Set.of("example.Invoice"), Set.of("fp"), null);
        final byte[] withField = plainClassBytes("example/Invoice", true);
        final byte[] withoutField = plainClassBytes("example/Invoice", false);

        assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection, Map.of(source, Set.of("example.Invoice")), Map.of("example.Invoice", withoutField),
            Map.of(source, Set.of("example.Invoice")), Map.of("example.Invoice", withField), Map.of(),
            getClass().getClassLoader()));

        final byte[] changedSuper = subclassBytes("example/Invoice", "java/lang/Number");
        assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection, Map.of(source, Set.of("example.Invoice")), Map.of("example.Invoice", changedSuper),
            Map.of(source, Set.of("example.Invoice")), Map.of("example.Invoice", withoutField), Map.of(),
            getClass().getClassLoader()));

        assertThrows(IOException.class, () -> GormCompileScope.validate(
            selection, Map.of(source, Set.of("example.Invoice")), Map.of("example.Invoice", withoutField),
            Map.of(source, Set.of("example.Invoice")), Map.of(), Map.of(),
            getClass().getClassLoader()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "META-INF/services/org.codehaus.groovy.transform.ASTTransformation",
        "META-INF/services/org.grails.compiler.gorm.AdditionalGormEntityTransformation",
        "META-INF/services/org.grails.datastore.gorm.services.ServiceImplementer",
        "META-INF/services/org.grails.datastore.gorm.services.ServiceImplementerAdapter",
        "META-INF/services/org.grails.compiler.injection.ClassInjector",
        "META-INF/groovy/org.codehaus.groovy.runtime.ExtensionModule",
        "META-INF/grails.factories"
    })
    void unrecognizedTransformOrExtensionProviderFailsClosed(final String descriptorPath) throws Exception {
        final Path dir = Files.createDirectories(temporary.resolve("provider-" + Math.abs(descriptorPath.hashCode())));
        final Path descriptor = dir.resolve(descriptorPath);
        Files.createDirectories(descriptor.getParent());
        Files.writeString(descriptor, "example.CrossOwnerTransform");
        try (URLClassLoader isolated = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
            final String block = GormTransformCertificate.block(isolated);
            assertTrue(block != null && block.startsWith("gorm-profile-unknown-provider:")
                && block.contains(descriptorPath), () -> String.valueOf(block));
        }
    }

    @Test
    void prePublicationGuardVetoesDiskDriftSnapshotMismatchAndCertificateDrift() throws Exception {
        final Path source = Files.writeString(temporary.resolve("Invoice.groovy"), "class Invoice { String a }");
        final Path normalized = source.toAbsolutePath().normalize();
        final byte[] initialBytes = Files.readAllBytes(normalized);
        final GormCompileScope.Selection selection = new GormCompileScope.Selection(
            normalized, GormCompileScope.EditKind.DOMAIN_SCALAR_PROPERTY_ADD,
            List.of(normalized), Map.of(normalized, initialBytes),
            Set.of("Invoice"), Set.of("fp-1"), null);

        // Matching inputs and fingerprint pass.
        assertDoesNotThrow(() -> ReloadEngine.verifyGormPrePublication(
            selection, Map.of(normalized, initialBytes), List.of(temporary), getClass().getClassLoader(),
            loader -> new GormTransformCertificate.Certificate(Set.of("fp-1"), null)));

        // Fingerprint drift vetoes.
        assertThrows(IOException.class, () -> ReloadEngine.verifyGormPrePublication(
            selection, Map.of(normalized, initialBytes), List.of(temporary), getClass().getClassLoader(),
            loader -> new GormTransformCertificate.Certificate(Set.of("fp-2"), null)));

        // Compiled snapshot mismatch vetoes.
        assertThrows(IOException.class, () -> ReloadEngine.verifyGormPrePublication(
            selection, Map.of(normalized, "class Invoice { String b }".getBytes(StandardCharsets.UTF_8)),
            List.of(temporary), getClass().getClassLoader(),
            loader -> new GormTransformCertificate.Certificate(Set.of("fp-1"), null)));

        // Concurrent disk edit before publication vetoes.
        Files.writeString(normalized, "class Invoice { String c }");
        assertThrows(IOException.class, () -> ReloadEngine.verifyGormPrePublication(
            selection, Map.of(normalized, initialBytes), List.of(temporary), getClass().getClassLoader(),
            loader -> new GormTransformCertificate.Certificate(Set.of("fp-1"), null)));
    }

    @Test
    void reloadEngineFailsClosedOnUncertifiedEnvironmentAndRollsBackThenRecoversCleanly() throws Exception {
        final Path root = Files.createDirectories(temporary.resolve("engine-rollback-src"));
        final Path output = temporary.resolve("engine-rollback-classes");
        final Path domain = root.resolve("grails-app/domain/example/Invoice.groovy");
        final Path other = root.resolve("example/Unrelated.groovy");
        Files.createDirectories(domain.getParent());
        Files.createDirectories(other.getParent());

        final String original = """
            package example
            class Invoice {
                String code
                static constraints = {
                    code blank: false
                }
            }
            """;
        Files.writeString(domain, original);
        Files.writeString(other, "package example\nclass Unrelated { String label() { 'ok' } }\n");

        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult baseline = compiler.compile(
                List.of(domain, other), output, output, getClass().getClassLoader());
            assertTrue(baseline.success(), () -> baseline.diagnostics().toString());
        }
        final byte[] initialInvoiceBytes = Files.readAllBytes(output.resolve("example/Invoice.class"));
        final byte[] initialOtherBytes = Files.readAllBytes(output.resolve("example/Unrelated.class"));

        final AtomicBoolean failRebuild = new AtomicBoolean(true);
        final AtomicReference<String> lastRebuildDetail = new AtomicReference<>();
        final ContextRebuildHandler handler = new ContextRebuildHandler() {
            @Override
            public boolean requiresRebuild(final List<Path> sources) {
                return true;
            }

            @Override
            public RebuildOutcome rebuild(final List<Path> sources) {
                if (failRebuild.get()) {
                    lastRebuildDetail.set("injected-rebuild-failure");
                    return RebuildOutcome.failure(Duration.ZERO, "Injected GORM rebuild failure");
                }
                lastRebuildDetail.set("rebuilt");
                return RebuildOutcome.success(Duration.ZERO, "Rebuilt");
            }
        };

        try (ReloadEngine engine = new ReloadEngine(
            new EngineConfig(List.of(root), output, Duration.ofMillis(10), Duration.ofMillis(10),
                getClass().getClassLoader()),
            new ReloadListener() { },
            Optional.of(handler),
            Optional.empty(),
            Optional.empty(),
            () -> false,
            replacements -> {
                throw new AssertionError("Rebuild-only domain edit must not attempt in-place redefinition");
            },
            (name, loader) -> Optional.empty(),
            ReloadEngine.defaultFileOperations())) {

            // Step 1: Structural edit under uncertified Groovy 4 classpath keeps full compilation,
            // and rebuild failure must roll back published class bytes cleanly.
            final String edited = original.replace("    String code\n", "    String code\n    String note\n");
            Files.writeString(domain, edited);
            final ReloadOutcome failed = engine.reloadNow(List.of(domain));
            assertFalse(failed.applied(), failed::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, failed.tier());
            assertTrue(failed.detail().contains("compiled 2 of 2 sources"), failed::detail);
            assertArrayEquals(initialInvoiceBytes, Files.readAllBytes(output.resolve("example/Invoice.class")));
            assertArrayEquals(initialOtherBytes, Files.readAllBytes(output.resolve("example/Unrelated.class")));

            // Step 2: Repair / allow rebuild to succeed and verify clean recovery.
            failRebuild.set(false);
            final ReloadOutcome recovered = engine.reloadNow(List.of(domain));
            assertTrue(recovered.applied(), recovered::detail);
            assertEquals(ReloadTier.CONTEXT_REBUILD, recovered.tier());
            assertEquals("rebuilt", lastRebuildDetail.get());
            try (URLClassLoader verifyLoader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
                final Class<?> invoice = Class.forName("example.Invoice", false, verifyLoader);
                assertDoesNotThrow(() -> invoice.getMethod("getNote"));
            }
        }
    }

    private static Map<Path, byte[]> readAll(final List<Path> paths) throws IOException {
        final Map<Path, byte[]> map = new LinkedHashMap<>();
        for (final Path path : paths) {
            map.put(path.toAbsolutePath().normalize(), Files.readAllBytes(path));
        }
        return map;
    }

    private static byte[] plainClassBytes(final String internalName, final boolean withNameField) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        if (withNameField) {
            writer.visitField(Opcodes.ACC_PRIVATE, "code", "Ljava/lang/String;", null, null).visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] domainWithPrivateStaticField(
        final String internalName, final String fieldName, final String descriptor
    ) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, fieldName, descriptor, null, null).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] subclassBytes(final String internalName, final String superInternalName) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, superInternalName, null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] generatedClosureBytes(final String internalName) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null,
            "java/lang/Object", new String[] {"org/codehaus/groovy/runtime/GeneratedClosure"});
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] classReferencing(final String internalName, final String referencedInternalName) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        final MethodVisitor method = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "staleRef", "()L" + referencedInternalName + ";", null, null);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}

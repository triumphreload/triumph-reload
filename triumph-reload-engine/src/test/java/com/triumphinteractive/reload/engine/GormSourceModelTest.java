package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class GormSourceModelTest {

    @Test
    void onlyGeneratedServiceInitializationQualifiesForInPlaceFinders() throws Exception {
        final String source = "package example\nimport grails.gorm.services.Service\n"
            + "@Service(Invoice) abstract class InvoiceService {\n"
            + "    abstract Invoice findByName(String name)\n";
        try (var loader = stubGormAnnotationsLoader(temporary.resolve("service-stubs"))) {
            final var names = Set.of("example.Invoice", "example.InvoiceService");
            assertTrue(GormCompileScope.statelessService(GormSourceModel.read(
                source + "String label() { 'value' }\n}", loader, false, names)));
            for (final String state : List.of("String label = 'cached'", "InvoiceService() {}",
                "static { println 'initialization' }", "void afterPropertiesSet() {}")) {
                assertFalse(GormCompileScope.statelessService(GormSourceModel.read(
                    source + state + "\n}", loader, false, names)), state);
            }
        }
    }

    @TempDir
    Path temporary;

    @ParameterizedTest
    @CsvSource(value = {
        "''|Override|true|false",
        "import java.lang.Override|Override|true|true",
        "import java.lang.Override as Approved|Approved|true|true",
        "''|java.lang.Override|true|true",
        "import example.Override as Approved|Approved|true|false",
        "import example.Override as Service|Service|true|false",
        "import java.util.*|Override|false|false",
        "import example.Other as java|java.lang.Override|false|false"
    }, delimiter = '|')
    void annotationResolutionHonorsExplicitImportsAndRejectsUnprovenNames(
        final String imports,
        final String annotation,
        final boolean packageShadow,
        final boolean approved
    ) throws Exception {
        final String text = "package example\n" + imports + "\nclass Reader {\n    @" + annotation
            + "\n    String toString() { 'reader' }\n}\n";
        final Set<String> names = packageShadow ? Set.of("example.Override") : Set.of();
        if (approved) {
            assertEquals("example.Reader",
                GormSourceModel.read(text, getClass().getClassLoader(), false, names).name());
        } else {
            assertThrows(IllegalArgumentException.class,
                () -> GormSourceModel.read(text, getClass().getClassLoader(), false, names));
        }
    }

    @Test
    void approvedServiceAliasResolvesBeforeSamePackageOverrideShadow() throws Exception {
        try (URLClassLoader loader = stubGormAnnotationsLoader(temporary)) {
            final String source = """
                package example
                import grails.gorm.services.Service as Override
                @Override(Invoice)
                abstract class InvoiceService {}
                """;
            final GormSourceModel.Facts facts = GormSourceModel.read(
                source, loader, false, Set.of("example.Override", "example.Invoice"));
            assertEquals("example.InvoiceService", facts.name());
            assertEquals("example.Invoice", facts.serviceTarget());
        }
    }

    @Test
    void descriptorFreeLocalOverrideAnnotationIsRejectedWhenPresentOnLoader() throws Exception {
        final Path pluginSources = Files.createDirectories(temporary.resolve("local-ann-src"));
        final Path pluginClasses = temporary.resolve("local-ann-classes");
        final Path overrideAnn = Files.writeString(pluginSources.resolve("Override.java"), """
            package example;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.SOURCE)
            @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE, java.lang.annotation.ElementType.METHOD})
            public @interface Override {}
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compiled = compiler.compile(
                List.of(overrideAnn), pluginClasses, getClass().getClassLoader());
            assertTrue(compiled.success(), () -> compiled.diagnostics().toString());
        }
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] {pluginClasses.toUri().toURL()}, getClass().getClassLoader())) {
            final String domainText = """
                package example
                @Override
                class Invoice {
                    String code
                }
                """;
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> GormSourceModel.read(domainText, loader, true, Set.of()));
            assertEquals("uncertified-source-annotation:example.Override", failure.getMessage());
        }
    }

    @Test
    void commentsPlainStringsAndDirectFieldAccessDoNotTriggerFalseAnnotationRejections() throws Exception {
        final String source = """
            package example
            /** @author dev */
            class ContactHelper {
                // @CustomIgnored
                String email = 'alice@example.com'
                String other = "bob@example.com"
                String direct() { this.@email }
            }
            """;
        final GormSourceModel.Facts facts = GormSourceModel.read(
            source, getClass().getClassLoader(), false, Set.of("example.ContactHelper"));
        assertEquals("example.ContactHelper", facts.name());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "package example\nclass Reader { void m() { @CustomLocal def x = 1 } }\n",
        "package example\nclass Reader { String s = \"don't ${@CustomLocal def x = 1}\" }\n",
        "package example\nclass Reader { String s = \"\"\"don't ${@CustomLocal def x = 1}\"\"\" }\n"
    })
    void localAndInterpolatedUncertifiedAnnotationsAreRejected(final String source) {
        assertThrows(IllegalArgumentException.class,
            () -> GormSourceModel.read(source, getClass().getClassLoader(), false, Set.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"implementers", "adapters"})
    void rejectsNonEmptyServiceImplementersOrAdapters(final String member) throws Exception {
        try (URLClassLoader loader = stubGormAnnotationsLoader(temporary)) {
            final String source = "package example\nimport grails.gorm.services.Service\n"
                + "@Service(value = Invoice, " + member + " = [example.CustomProvider])\n"
                + "abstract class InvoiceService {}\n";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> GormSourceModel.read(source, loader, false, Set.of("example.Invoice")));
            assertEquals("uncertified-service-provider:" + member, failure.getMessage());
        }
    }

    @Test
    void rejectsCompileStaticCustomExtensions() {
        final String source = """
            package example
            import groovy.transform.CompileStatic
            @CompileStatic(extensions = ['example/CustomExtension.groovy'])
            class Reader {}
            """;
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
            () -> GormSourceModel.read(source, getClass().getClassLoader(), false, Set.of()));
        assertEquals("uncertified-compile-static-extensions", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "package example\nclass Invoice { static hasMany = dynamicAssociations() }\n",
        "package example\nclass Invoice { static mapping = { table 'invoices' } }\n",
        "package example\nclass Invoice { static mappedBy = [lines: 'invoice'] }\n",
        "package example\nclass Invoice { static embedded = ['address'] }\n",
        "package example\nclass Invoice { private static Object instanceConvertersApi }\n",
        "package example\nclass Invoice { private static Object instanceControllersDomainBindingApi }\n",
        "package example\nimport static java.lang.Math.PI\nclass Invoice { String code }\n",
        "package example\nclass Invoice {}\nclass Extra {}\n",
        "package example\nclass Invoice { static class Inner {} }\n"
    })
    void rejectsUnsupportedDomainDeclarationsWithoutExecutingTransforms(final String source) {
        assertThrows(IllegalArgumentException.class,
            () -> GormSourceModel.read(source, getClass().getClassLoader(), true, Set.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "import example.Contact as String\n",
        "import example.String\n",
        "import example.*\n",
        ""
    })
    void rejectsShadowedStringInBasicCollectionDeclaration(final String imports) {
        final String source = "package example\n" + imports
            + "class Invoice {\n    static hasMany = [tags: String]\n    java.lang.String code\n}\n";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
            () -> GormSourceModel.read(source, getClass().getClassLoader(), true, Set.of("example.String")));
        assertEquals("association-type-shadowed:String", failure.getMessage());
    }

    @Test
    void parsesQualifiedBasicCollectionAndPureDeclarativeConstraints() throws Exception {
        final String source = """
            package example
            class Invoice {
                String code
                String status
                Integer quantity
                static hasMany = [tags: java.lang.String, scores: Integer]
                static constraints = {
                    code blank: false, size: 2..40
                    status inList: ['DRAFT', 'SENT', 'PAID']
                    quantity min: -10, max: 1000
                }
            }
            """;
        final GormSourceModel.Facts facts = GormSourceModel.read(
            source, getClass().getClassLoader(), true, Set.of("example.Invoice"));
        assertTrue(facts.flat());
        assertEquals("java.lang.String", facts.hasMany().get("tags"));
        assertEquals("java.lang.Integer", facts.hasMany().get("scores"));
        assertTrue(facts.constraints().present());
        assertTrue(facts.constraints().valid());
        assertEquals(Set.of("code", "status", "quantity"), facts.constraints().constrainedProperties());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "status validator: { val -> val != 'BAD' }",
        "importFrom(OtherDomain)",
        "status inList: StatusHelper.values()",
        "code shared: 'commonCode'"
    })
    void marksNonDeclarativeConstraintsAsInvalid(final String constraintLine) throws Exception {
        final String source = "package example\nclass Invoice {\n    String code\n    String status\n"
            + "    static constraints = {\n        " + constraintLine + "\n    }\n}\n";
        final GormSourceModel.Facts facts = GormSourceModel.read(
            source, getClass().getClassLoader(), true, Set.of("example.Invoice"));
        assertTrue(facts.constraints().present());
        assertFalse(facts.constraints().valid(), constraintLine);
    }

    static URLClassLoader stubGormAnnotationsLoader(final Path workDir) throws Exception {
        final Path stubSrc = Files.createDirectories(workDir.resolve("gorm-stubs-src"));
        final Path stubClasses = workDir.resolve("gorm-stubs-classes");
        final Path serviceAnn = Files.writeString(stubSrc.resolve("Service.java"), """
            package grails.gorm.services;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface Service {
                Class<?> value() default Object.class;
                Class<?>[] implementers() default {};
                Class<?>[] adapters() default {};
            }
            """);
        final Path readOnlyAnn = Files.writeString(stubSrc.resolve("ReadOnly.java"), """
            package grails.gorm.transactions;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.TYPE, ElementType.METHOD})
            public @interface ReadOnly {}
            """);
        try (IncrementalCompiler compiler = new IncrementalCompiler()) {
            final CompilationResult compiled = compiler.compile(
                List.of(serviceAnn, readOnlyAnn), stubClasses, GormSourceModelTest.class.getClassLoader());
            assertTrue(compiled.success(), () -> compiled.diagnostics().toString());
        }
        return new URLClassLoader(
            new URL[] {stubClasses.toUri().toURL()}, GormSourceModelTest.class.getClassLoader());
    }
}

package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.ModuleVisitor;
import org.objectweb.asm.Opcodes;

class ChangeClassifierTest {
    private final ChangeClassifier classifier = new ChangeClassifier();

    @Test
    void classifiesEmptyAndResourceChanges() {
        assertEquals(ReloadTier.RESOURCE, classifier.classify(new ChangeSet(List.of())));
        assertEquals(ReloadTier.RESOURCE, classifier.classify(changeSet(
            change("src/main/webapp/index.gsp", ChangeKind.MODIFIED, null, null),
            change("src/main/webapp/data.gson", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/messages/app.properties", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/i18n/app.properties", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/static/app.js", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/assets/app.css", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/templates/index.html", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/templates/home.ftlh", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/mail/notice.ftl", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/mail/notice.mustache", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/mail/notice.peb", ChangeKind.MODIFIED, null, null)
        )));
    }

    @Test
    void keepsApplicationConfigAndLoggingFilesOnTheRebuildTierUntilAHandlerProvesOtherwise() {
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("src/main/resources/application.yml", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/logback-spring.xml", ChangeKind.MODIFIED, null, null),
            change("src/main/resources/log4j2-spring.xml", ChangeKind.MODIFIED, null, null)
        )));
    }

    @Test
    void classifiesBuildInputsAndUsesTheHighestTier() {
        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(changeSet(
            change("build.gradle", ChangeKind.MODIFIED, null, null),
            change("settings.gradle", ChangeKind.MODIFIED, null, null),
            change("gradle.properties", ChangeKind.MODIFIED, null, null),
            change("pom.xml", ChangeKind.MODIFIED, null, null),
            change("gradle/wrapper/gradle-wrapper.properties", ChangeKind.MODIFIED, null, null),
            change("views/index.gsp", ChangeKind.MODIFIED, null, null)
        )));
    }

    @Test
    void classifiesCreatedDeletedAndModifiedClasses() {
        final byte[] before = classBytes(1, false);
        final byte[] bodyOnly = classBytes(2, false);
        final byte[] structural = classBytes(2, true);

        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("build/classes/example/Sample.class", ChangeKind.CREATED, null, bodyOnly)
        )));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("build/classes/example/Sample.class", ChangeKind.DELETED, before, null)
        )));
        assertEquals(ReloadTier.IN_PLACE, classifier.classify(changeSet(
            change("build/classes/example/Sample.class", ChangeKind.MODIFIED, before, bodyOnly)
        )));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("build/classes/example/Sample.class", ChangeKind.MODIFIED, before, structural)
        )));
    }

    @Test
    void requiresJvmRestartWhenModuleDescriptorDirectivesChange() {
        final byte[] baseline = moduleInfoBytes("java.base", "example.api", "example.internal");
        final byte[] changedRequires = moduleInfoBytes("java.sql", "example.api", "example.internal");
        final byte[] changedExports = moduleInfoBytes("java.base", "example.spi", "example.internal");
        final byte[] changedOpens = moduleInfoBytes("java.base", "example.api", "example.reflective");

        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(changeSet(
            change("build/classes/java/main/module-info.class", ChangeKind.MODIFIED, baseline, changedRequires)
        )));
        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(changeSet(
            change("build/classes/java/main/module-info.class", ChangeKind.MODIFIED, baseline, changedExports)
        )));
        assertEquals(ReloadTier.JVM_RESTART, classifier.classify(changeSet(
            change("build/classes/java/main/module-info.class", ChangeKind.MODIFIED, baseline, changedOpens)
        )));
    }

    @Test
    void classifiesAModifiedClassUnderAGradleNamedCheckoutAsInPlace() {
        final Path classFile = Path.of("anchor").toAbsolutePath().getRoot().resolve(
            "Users/gradle/checkout/build/classes/java/main/example/Sample.class");
        final byte[] before = classBytes(1, false);
        final byte[] bodyOnly = classBytes(2, false);

        assertEquals(ReloadTier.IN_PLACE, classifier.classify(changeSet(
            new FileChange(classFile, ChangeKind.MODIFIED, before, bodyOnly)
        )));
    }

    @Test
    void failsUpwardForMissingOrCorruptModifiedClassBytes() {
        final byte[] valid = classBytes(1, false);

        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("Sample.class", ChangeKind.MODIFIED, null, valid)
        )));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("Sample.class", ChangeKind.MODIFIED, valid, null)
        )));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(changeSet(
            change("Sample.class", ChangeKind.MODIFIED, valid, new byte[] {0, 1, 2})
        )));
    }

    @Test
    void preservesReloadTierOrdering() {
        assertEquals(ReloadTier.RESOURCE, ReloadTier.RESOURCE.atLeast(ReloadTier.RESOURCE) ? ReloadTier.RESOURCE : ReloadTier.IN_PLACE);
        assertTrue(ReloadTier.IN_PLACE_ENHANCED.atLeast(ReloadTier.IN_PLACE));
        assertFalse(ReloadTier.IN_PLACE_ENHANCED.atLeast(ReloadTier.CONTEXT_REBUILD));
        assertEquals(ReloadTier.JVM_RESTART, highest(
            ReloadTier.RESOURCE,
            ReloadTier.IN_PLACE,
            ReloadTier.IN_PLACE_ENHANCED,
            ReloadTier.CONTEXT_REBUILD,
            ReloadTier.JVM_RESTART));
    }

    private static ReloadTier highest(final ReloadTier... tiers) {
        ReloadTier highest = ReloadTier.RESOURCE;
        for (final ReloadTier tier : tiers) {
            if (tier.atLeast(highest)) {
                highest = tier;
            }
        }
        return highest;
    }

    private static ChangeSet changeSet(final FileChange... changes) {
        return new ChangeSet(List.of(changes));
    }

    private static FileChange change(final String path, final ChangeKind kind, final byte[] previous, final byte[] current) {
        return new FileChange(Path.of(path), kind, previous, current);
    }

    private static byte[] classBytes(final int bodyValue, final boolean includeField) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Sample", null, "java/lang/Object", null);
        if (includeField) {
            writer.visitField(Opcodes.ACC_PRIVATE, "value", "I", null, null).visitEnd();
        }
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
        method.visitCode();
        method.visitLdcInsn(bodyValue);
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] moduleInfoBytes(final String requiredModule, final String exportedPackage, final String openedPackage) {
        final ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_MODULE, "module-info", null, null, null);
        final ModuleVisitor module = writer.visitModule("example.module", 0, null);
        module.visitRequire(requiredModule, 0, null);
        module.visitExport(exportedPackage, 0);
        module.visitOpen(openedPackage, 0);
        module.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}

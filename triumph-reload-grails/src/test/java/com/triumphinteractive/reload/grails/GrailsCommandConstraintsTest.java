package com.triumphinteractive.reload.grails;

import groovy.lang.GroovyClassLoader;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.Phases;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GrailsCommandConstraintsTest {
    private static final Path SOURCE = Path.of("grails-app/controllers/sample/SignupCommand.groovy");
    private static final String ROOT = "sample.SignupCommand";
    private static final String CLOSURE = ROOT + "$__clinit__closure1";

    @Test
    void onlyOneExistingDeclarativeLimitCanChange() throws Exception {
        final var initial = compile("name maxSize: 3");
        final byte[] old = initial.get(CLOSURE);
        final byte[] next = compile("name maxSize: 128").get(CLOSURE);
        try (var loader = new GroovyClassLoader(getClass().getClassLoader())) {
            final Class<?> root = loader.defineClass(ROOT, initial.get(ROOT));
            final Class<?> closure = loader.defineClass(CLOSURE, old);
            final var change = GrailsCommandConstraints.detect(SOURCE, closure, old, next);
            assertNotNull(change);
            assertFalse(change.eligible(true), "unobserved calls cannot authorize the shortcut");
            assertTrue(change.eligible(false));
            assertTrue(change.refresh(new GrailsRefreshSequencer.ChangedArtefact(
                SOURCE, GrailsArtefactType.OTHER, root, false, false)));
            assertFalse(change.refresh(new GrailsRefreshSequencer.ChangedArtefact(
                SOURCE, GrailsArtefactType.DOMAIN, root, false, false)));
            assertNotNull(GrailsCommandConstraints.detect(SOURCE, closure, next, old));
            assertNull(GrailsCommandConstraints.detect(SOURCE, closure, old, old));
            assertNull(GrailsCommandConstraints.detect(Path.of("grails-app/domain/SignupCommand.groovy"),
                closure, old, next));
            for (final String rule : new String[]{"name minSize: 4", "other maxSize: 4", "name maxSize: 4, blank: false",
                "name maxSize: calculate()", "name validator: { val -> val.size() > 4 }"}) {
                assertNull(GrailsCommandConstraints.detect(SOURCE, closure, old, compile(rule).get(CLOSURE)), rule);
            }
            loader.parseClass("package sample; class ChildCommand extends SignupCommand {}");
            assertFalse(change.eligible(false), "a subclass can retain inherited constraints");
        }
    }

    @Test
    void rejectsUserAuthoredStaticWhitelistFields() throws Exception {
        for (final String extraField : new String[] {
            "static final java.util.List $defaultDatabindingWhiteList = ['name']",
            "public static final java.util.ArrayList $defaultDatabindingWhiteList = new java.util.ArrayList()",
            "public static final java.util.List $defaultDatabindingWhiteList = java.util.List.of('name')",
            "public static final java.util.List $defaultDatabindingWhiteList = ['name']",
            "public static final java.util.List $defaultDatabindingWhiteList = ['name']; public static final java.util.List $legacyDatabindingWhiteList = new java.util.ArrayList()",
            "public static final java.util.List $defaultDatabindingWhiteList = ['name', 'other']; public static final java.util.List $legacyDatabindingWhiteList = new java.util.ArrayList()",
            "public static final java.util.List $defaultDatabindingWhiteList = ['name']; public static final java.util.List $legacyDatabindingWhiteList = ['name']",
            "public static final java.util.List $defaultDatabindingWhiteList = ['name']; public static final java.util.List $legacyDatabindingWhiteList = ['name', 'other']",
            "public static final java.util.List $defaultDatabindingWhiteList = ['$_NO_BINDABLE_PROPERTIES_$'].collect(); public static final java.util.List $legacyDatabindingWhiteList = ['name', 'other']"
        }) {
            final var initial = compileWithExtra(extraField, "name maxSize: 3");
            final byte[] old = initial.get(CLOSURE);
            final byte[] next = compileWithExtra(extraField, "name maxSize: 128").get(CLOSURE);
            try (var loader = new GroovyClassLoader(getClass().getClassLoader())) {
                loader.defineClass(ROOT, initial.get(ROOT));
                final Class<?> closure = loader.defineClass(CLOSURE, old);
                assertNull(GrailsCommandConstraints.detect(SOURCE, closure, old, next), extraField);
            }
        }
        // Even an exact-value user declaration placed AFTER constraints (with or without debug metadata)
        // is rejected by field-order and <clinit> provenance.
        final var afterConstraints = compileCustomSource(
            "package sample\nclass SignupCommand implements grails.validation.Validateable {\n"
                + "  String name\n  String other\n  static constraints = { name maxSize: 3 }\n"
                + "  public static final java.util.List $defaultDatabindingWhiteList = ['$_NO_BINDABLE_PROPERTIES_$']\n"
                + "  public static final java.util.List $legacyDatabindingWhiteList = ['name', 'other']\n}");
        final byte[] old = afterConstraints.get(CLOSURE);
        final byte[] next = compileCustomSource(
            "package sample\nclass SignupCommand implements grails.validation.Validateable {\n"
                + "  String name\n  String other\n  static constraints = { name maxSize: 128 }\n"
                + "  public static final java.util.List $defaultDatabindingWhiteList = ['$_NO_BINDABLE_PROPERTIES_$']\n"
                + "  public static final java.util.List $legacyDatabindingWhiteList = ['name', 'other']\n}").get(CLOSURE);
        for (final boolean stripDebug : new boolean[] { false, true }) {
            final byte[] rootBytes = stripDebug ? stripDebug(afterConstraints.get(ROOT)) : afterConstraints.get(ROOT);
            final byte[] oldBytes = stripDebug ? stripDebug(old) : old;
            final byte[] nextBytes = stripDebug ? stripDebug(next) : next;
            try (var loader = new GroovyClassLoader(getClass().getClassLoader())) {
                loader.defineClass(ROOT, rootBytes);
                final Class<?> closure = loader.defineClass(CLOSURE, oldBytes);
                assertNull(GrailsCommandConstraints.detect(SOURCE, closure, oldBytes, nextBytes),
                    "user-authored whitelist fields after constraints (stripDebug=" + stripDebug + ") must fail closed");
            }
        }
    }

    private static byte[] stripDebug(final byte[] bytes) {
        final var writer = new org.objectweb.asm.ClassWriter(0);
        new org.objectweb.asm.ClassReader(bytes).accept(writer, org.objectweb.asm.ClassReader.SKIP_DEBUG);
        return writer.toByteArray();
    }

    private static Map<String, byte[]> compile(final String constraint) {
        return compileWithExtra("", constraint);
    }

    private static Map<String, byte[]> compileWithExtra(final String extraMember, final String constraint) {
        return compileCustomSource("package sample\nclass SignupCommand implements grails.validation.Validateable {"
            + " String name; String other; " + extraMember + "; static constraints = { " + constraint + " } }");
    }

    private static Map<String, byte[]> compileCustomSource(final String source) {
        final var config = new CompilerConfiguration();
        config.setOptimizationOptions(Map.of("indy", false));
        final var unit = new CompilationUnit(config);
        unit.addSource("SignupCommand.groovy", source);
        unit.compile(Phases.CLASS_GENERATION);
        final Map<String, byte[]> result = new HashMap<>();
        unit.getClasses().forEach(type -> result.put(type.getName(), type.getBytes()));
        return result;
    }
}

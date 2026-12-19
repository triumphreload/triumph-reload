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

    private static Map<String, byte[]> compile(final String constraint) {
        final var config = new CompilerConfiguration();
        config.setOptimizationOptions(Map.of("indy", false));
        final var unit = new CompilationUnit(config);
        unit.addSource("SignupCommand.groovy", "package sample\nclass SignupCommand implements grails.validation.Validateable {"
            + " String name; String other; static constraints = { " + constraint + " } }");
        unit.compile(Phases.CLASS_GENERATION);
        final Map<String, byte[]> result = new HashMap<>();
        unit.getClasses().forEach(type -> result.put(type.getName(), type.getBytes()));
        return result;
    }
}

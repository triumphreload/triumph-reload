package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.triumphinteractive.reload.core.ChangeClassifier;
import com.triumphinteractive.reload.core.ChangeKind;
import com.triumphinteractive.reload.core.ChangeSet;
import com.triumphinteractive.reload.core.FileChange;
import com.triumphinteractive.reload.core.ReloadTier;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.tools.GroovyClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proves that generated Groovy initializer code does not turn body edits into rebuilds. */
class InitializerComparatorGroovyTest {
    private static final String BASE = """
        trait Named { String label = 'named'; String describe() { label } }
        trait Counted { static int total = 3; int count() { total } }
        class Page implements Named, Counted {
            static int limit = Integer.valueOf(5)
            static allowed = [save: 'POST']
            static constraints = { title nullable: true }
            String title = 'draft'.toUpperCase()
            Page() { title = title.trim() }
            def index() { println title; [title: title, limit: limit] }
            def show(id) { id.toString() }
        }
        """;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void methodBodyEditsStayInPlace(final boolean indy) {
        assertEdit(ReloadTier.IN_PLACE, BASE, "\n// moved\n\n" + BASE, indy);
        assertEdit(ReloadTier.IN_PLACE, BASE, BASE.replace("id.toString()", "id.hashCode()"), indy);
        // Extra call sites early in the class renumber every later classic call site.
        assertEdit(ReloadTier.IN_PLACE, BASE,
            BASE.replace("println title;", "title.trim(); title.reverse(); title.size(); println title;"), indy);
        assertEdit(ReloadTier.IN_PLACE, BASE, BASE.replace("nullable: true", "nullable: false"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initializerEditsRequireRebuild(final boolean indy) {
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("valueOf(5)", "valueOf(6)"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("valueOf(5)", "parseInt(5)"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("save: 'POST'", "save: 'PUT'"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("'draft'.toUpperCase()", "'draft'.toLowerCase()"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("title = title.trim()", "title = title.reverse()"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groovyEnumOrderRequiresRebuild(final boolean indy) {
        assertEdit(ReloadTier.CONTEXT_REBUILD, "enum Page { FIRST, SECOND }", "enum Page { SECOND, FIRST }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constantsKeptOutsideTheInitializerRequireRebuild(final boolean indy) {
        final String decimal = "class Page { BigDecimal value = 1.25; static rate = 7.5; def index() { value.abs() } }";
        assertEdit(ReloadTier.CONTEXT_REBUILD, decimal, decimal.replace("1.25", "2.25"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, decimal, decimal.replace("7.5", "8.5"), indy);
        assertEdit(ReloadTier.IN_PLACE, decimal, decimal.replace("value.abs()", "value.negate()"), indy);
        // Groovy never runs its constant setup again, so a decimal literal in a body is stale as well.
        final String body = "class Page { def price() { 1.25 } }";
        assertEdit(ReloadTier.CONTEXT_REBUILD, body, body.replace("1.25", "2.25"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void traitFieldEditsRequireRebuild(final boolean indy) {
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("'named'", "'renamed'"), indy);
        assertEdit(ReloadTier.CONTEXT_REBUILD, BASE, BASE.replace("total = 3", "total = 4"), indy);
        assertEdit(ReloadTier.IN_PLACE, BASE, BASE.replace("{ label }", "{ label.trim() }"), indy);
        for (final String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
            final String closures = annotation + "trait Named { def later = { 'later' }; def now = { 'now' }()\n"
                + "static shared = { 'shared' }; static ready = { 'ready' }() }\nclass Page implements Named { }";
            for (final String now : List.of("'now'", "'ready'")) {
                assertEdit(ReloadTier.CONTEXT_REBUILD, closures, closures.replace(now, "'changed'"), indy);
            }
            for (final String later : List.of("'later'", "'shared'")) {
                assertEdit(ReloadTier.IN_PLACE, closures, closures.replace(later, "'changed'"), indy);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyClosuresThatRunDuringInitializationRequireRebuild(final boolean indy) {
        assertClosures("", indy);
        assertClosures("@groovy.transform.CompileStatic\n", indy);
    }

    private static void assertClosures(final String annotation, final boolean indy) {
        final String source = annotation + """
            class Page {
                final x = { 'instance' }()
                static final Y = { -> 'static' }.call()
                final Object nested = { def inner = { 'inner' }; inner() }()
                final List sizes = ['a', 'b'].collect { it + 'mapped' }
                static constraints = { 'constraint' }
                static Closure typed = { 'typed' }
                Closure action = { [1].each { 'deferred' } }
                Runnable task = { 'task' } as Runnable
                static handlers = [first: { 'first' }, second: { 'second' }]
                def index() { [1].collect { 'body' } }
            }
            """;
        for (final String now : List.of("'instance'", "'static'", "'inner'", "'mapped'")) {
            assertEdit(ReloadTier.CONTEXT_REBUILD, source, source.replace(now, "'changed'"), indy);
        }
        for (final String later : List.of(
            "'constraint'", "'typed'", "'deferred'", "'task'", "'first'", "'second'", "'body'")) {
            assertEdit(ReloadTier.IN_PLACE, source, source.replace(later, "'changed'"), indy);
        }
        assertEdit(ReloadTier.IN_PLACE, source, "\n// moved\n\n" + source, indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closureReadBackAndInvokedRequiresRebuild(final boolean indy) {
        assertRunsNow("class Page { static fn = { 'old' }; static x = fn() }", indy);
        for (final String use : List.of("fn()", "fn.call()", "this.fn()", "Page.fn()", "getFn().call()")) {
            assertRunsNow("class Page { static fn = { 'old' }; static x = " + use + " }", indy);
        }
        for (final String use : List.of("fn()", "fn.call()", "this.fn()", "getFn()()")) {
            assertRunsNow("class Page { def fn = { 'old' }; def x = " + use + " }", indy);
        }
        assertRunsNow("class Page { static fn = { 'old' }; static alias = fn; static x = alias() }", indy);
        assertRunsNow("class Page { static all = [{ 'old' }]; static x = all.collect { it() } }", indy);
        assertRunsNow("class Page { static fn = { 'old' }; static x = { fn() }() }", indy);
        assertRunsNow("class Page { def x; Page() { def fn = { 'old' }; x = fn() } }", indy);
        assertRunsNow("trait Page { def fn = { 'old' }; def x = fn() }", indy);
        assertRunsNow("trait Page { static fn = { 'old' }; static x = fn() }", indy);
        assertRunsNow("@groovy.transform.CompileStatic class Page { static Closure fn = { 'old' }; "
            + "static Object x = fn.call() }", indy);
        assertRunsNow("@groovy.transform.CompileStatic trait Page { Closure fn = { 'old' }; "
            + "Object x = fn.call() }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void helperMethodCalledByAnInitializerRequiresRebuild(final boolean indy) {
        for (final String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
            assertRunsNow(annotation + "class Page { def x = init(); private String init() { 'old' } }", indy);
            assertRunsNow(annotation + "class Page { def x = this.init(); String init() { 'old' } }", indy);
            assertRunsNow(annotation + "class Page { static x = init(); private static String init() { 'old' } }", indy);
            assertRunsNow(annotation + "class Page { static x = Page.init(); static String init() { 'old' } }", indy);
            assertRunsNow(annotation + "class Page { def x; Page() { x = first(3) }; "
                + "String first(int n) { n == 0 ? 'end' : second(n - 1) }; String second(int n) { 'old' + first(n) } }", indy);
            assertRunsNow(annotation + "class Page { static x = ['a'].collect { String it -> norm(it) }; "
                + "private static String norm(String v) { v + 'old' } }", indy);
            assertRunsNow(annotation + "class Page { static x = ['a'].collect { [it].collect { String v -> norm(v) } }; "
                + "private static String norm(String v) { v + 'old' } }", indy);
            assertRunsNow(annotation + "class Page { static x = make().call(); static Closure make() { return { 'old' } } }", indy);
            assertRunsNow(annotation + "class Page { def x = ['a'].collect(this.&norm); String norm(v) { 'old' } }", indy);
            assertRunsNow(annotation + "trait Page { def x = init(); String init() { 'old' } }", indy);
        }
        assertRunsNow("class Page { def x = title; def getTitle() { 'old' } }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deferredClosuresAndUnrelatedMethodsStayInPlace(final boolean indy) {
        for (final String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
            for (final String members : List.of(
                "static Closure fn = { 'old' }; static x = 'a'.trim()",
                "static Closure fn = { 'old' }; static Closure alias = fn",
                "static Closure alias = make(); static Closure make() { return { 'old' } }",
                "static Closure fn = { 'old' }; def index() { fn.call() }",
                "Closure action; Page() { Closure f = { 'old' }; action = f }",
                "Closure action = this.&norm; String norm(v) { 'old' }",
                "static Closure fn = { norm() }; static String norm() { 'old' }",
                "static x = 'a'.trim(); String trim() { 'old' }",
                "static x = init(); static String init() { 'a' }; String other() { 'old' }")) {
                final String source = annotation + "class Page { " + members + " }";
                assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aliasedReceiverDuringInitializationRequiresRebuild(final boolean indy) {
        for (final String use : List.of(
            "def me = this; x = me.init()",
            "def me = this; def other = me; x = other.init()",
            "def me = (this as Page); x = me.init()",
            "def me; me = this; x = me.init()",
            "def me = this; def later = { me }; x = me.init()",
            "def me = this; x = me?.init()",
            "def me = x ? null : this; x = me.init()",
            "x = [this].first().init()",
            "def me = this.with { it }; x = me.init()",
            "x = helper(this)",
            "def me = this; x = me.helper(this)",
            "x = { helper(this) }()",
            "def me = self(); x = me.init()",
            "def me = this; x = me.\"init\"()",
            "def name = 'init'; x = this.\"$name\"()",
            "x = this.invokeMethod('init', null)",
            "def me = this; x = me.fn()",
            "def me = this; x = me.fn.call()",
            "def me = this; x = me.title",
            "def me = this; x = me.getTitle()")) {
            final String source = "class Page { def x; def fn = { 'fn' }; Page() { " + use + " }; def init() { 'init' }; "
                + "def self() { this }; def helper(it) { it.init() }; def getTitle() { 'title' }; def other() { 'other' } }";
            final String reached = use.contains("fn") ? "'fn'" : use.toLowerCase().contains("title") ? "'title'" : "'init'";
            assertEdit(ReloadTier.CONTEXT_REBUILD, source, source.replace(reached + " }", "'changed' }"), indy);
            // A computed name can reach every member, any other use reaches only the one it names.
            assertEdit(use.contains("$name") ? ReloadTier.CONTEXT_REBUILD : ReloadTier.IN_PLACE,
                source, source.replace("'other'", "'changed'"), indy);
        }
        for (final String use : List.of("static me = this; static x = me.init()", "static x = { def me = Page; me.init() }()",
            "static x; static { def me = this; x = me.init() }", "static x = this.class.init()",
            "static x; static { def me = new Page(); x = me.shown() }")) {
            assertRunsNow("class Page { " + use + "; static init() { 'old' }; def shown() { 'old' } }", indy);
        }
        assertRunsNow("trait Page { def x = start(); def start() { def me = this; me.init() }; def init() { 'old' } }", indy);
        assertRunsNow("@groovy.transform.CompileStatic class Page { def x; Page() { def me = this; x = me.init() }; "
            + "def init() { 'old' } }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closureReadByPropertyNameAndInvokedRequiresRebuild(final boolean indy) {
        for (final String use : List.of("this.getProperty('fn')()", "getProperty('fn')()", "this['fn']()",
            "this['fn'].call()", "this.getAt('fn')()", "this.@fn()", "this.\"${'f' + 'n'}\"()", "this['f' + 'n']()",
            "this.getProperty('f' + 'n')()", "{ -> this['fn']() }()")) {
            assertRunsNow("class Page { def fn = { 'old' }; def x; Page() { x = " + use + " } }", indy);
            assertRunsNow("class Page { def fn = { 'old' }; def x; Page() { def me = this; x = "
                + use.replace("this", "me") + " } }", indy);
        }
        for (final String use : List.of("this['fn']()", "this.getProperty('fn')()", "Page.getProperty('fn')()")) {
            assertRunsNow("class Page { static fn = { 'old' }; static x = " + use + " }", indy);
        }
        assertRunsNow("trait Page { def fn = { 'old' }; def x = this.getProperty('fn')() }", indy);
        for (final String use : List.of("this.getProperty('fn')", "this['fn']")) {
            assertRunsNow("@groovy.transform.CompileStatic class Page { Closure fn = { 'old' }; Object x; Page() { x = (("
                + "Closure) " + use + ").call() } }", indy);
            assertRunsNow("class Page { def x; Page() { x = " + use + " }; def getFn() { 'old' } }", indy);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void accessorCalledDuringInitializationRequiresRebuild(final boolean indy) {
        for (final String use : List.of("value = 1", "this.value = 1", "def me = this; me.value = 1", "setValue(1)",
            "this['value'] = 1", "this.setProperty('value', 1)", "this.\"${'val' + 'ue'}\" = 1", "{ value = 1 }()",
            "this.with { value = 1 }", "def me = this; me.value += 1", "this['val' + 'ue'] = 1")) {
            final String source = "class Page { def x; Page() { " + use + " }; def getValue() { 1 }; "
                + "void setValue(v) { x = 'old' }; void other(v) { x = 'other' } }";
            assertRunsNow(source, indy);
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
        }
        assertRunsNow("class Page { static x; static { value = 1 }; static void setValue(v) { x = 'old' } }", indy);
        assertRunsNow("class Page { def x; static main = new Page(value: 1); void setValue(v) { x = 'old' } }", indy);
        assertRunsNow("trait Page { def x; def y = start(); def start() { value = 1 }; void setValue(v) { x = 'old' } }", indy);
        for (final String use : List.of("value = 1", "this['value'] = 1", "this.setProperty('value', 1)")) {
            assertRunsNow("@groovy.transform.CompileStatic class Page { def x; Page() { " + use + " }; "
                + "void setValue(Object v) { x = 'old' } }", indy);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void receiversThatAreNotTheClassStayInPlace(final boolean indy) {
        for (final String use : List.of(
            "def me = this; x = 'a'",
            "def text = 'a'; x = text.init()",
            "def other = new StringBuilder(); x = other.init()",
            "def me = this; x = me.title.init()",
            "def map = [:]; map['value'] = 1; x = map['init']",
            "def map = [:]; def key = 'value'; map[key] = map[key]",
            "def me = this; action = { me.init() }",
            "action = { this['fn']() }",
            "action = { value = 1 }",
            "x = this['title']",
            "x = this.getProperty('title')",
            "this.title = 'b'")) {
            final String source = "class Page { def x; def action; def title = 'a'; def fn = { 'old' }; Page() { " + use
                + " }; def init() { 'old' }; void setValue(v) { x = 'old' }; def index() { init() } }";
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
        }
    }

    private static void assertRunsNow(final String source, final boolean indy) {
        assertEdit(ReloadTier.CONTEXT_REBUILD, source, source.replace("'old'", "'new'"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void staticallyCompiledLambdasFollowTheSameRule(final boolean indy) {
        final String source = """
            @groovy.transform.CompileStatic
            class Page {
                final String now = ((java.util.function.Supplier<String>) () -> 'now').get()
                final java.util.function.Supplier<String> later = () -> 'later'
            }
            """;
        assertEdit(ReloadTier.CONTEXT_REBUILD, source, source.replace("'now'", "'changed'"), indy);
        assertEdit(ReloadTier.IN_PLACE, source, source.replace("'later'", "'changed'"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changedClosureAloneUsesItsEnclosingClassAndFailsUpwardWithoutIt(final boolean indy) {
        final String source = "class Page { final x = { 'now' }(); static later = { 'later' } }";
        for (final boolean runsNow : new boolean[] {true, false}) {
            final Map<String, byte[]> previous = compile(source, indy);
            final Map<String, byte[]> current = compile(
                source.replace(runsNow ? "'now'" : "'later'", "'changed'"), indy);
            final List<FileChange> closure = current.entrySet().stream()
                .filter(entry -> !java.util.Arrays.equals(entry.getValue(), previous.get(entry.getKey())))
                .map(entry -> new FileChange(Path.of(entry.getKey() + ".class"), ChangeKind.MODIFIED,
                    previous.get(entry.getKey()), entry.getValue())).toList();
            assertEquals(1, closure.size());
            final ChangeClassifier classifier = new ChangeClassifier();
            assertEquals(runsNow ? ReloadTier.CONTEXT_REBUILD : ReloadTier.IN_PLACE,
                classifier.classify(new ChangeSet(closure), ignored -> false, current::get));
            assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(new ChangeSet(closure)));
        }
    }

    private static void assertEdit(final ReloadTier expected, final String before, final String after, final boolean indy) {
        assertTrue(!before.equals(after), "the edit must change the source");
        final Map<String, byte[]> previous = compile(before, indy);
        final Map<String, byte[]> current = compile(after, indy);
        assertEquals(previous.keySet(), current.keySet());
        final List<FileChange> changes = current.entrySet().stream().map(entry -> new FileChange(
            Path.of(entry.getKey() + ".class"), ChangeKind.MODIFIED, previous.get(entry.getKey()), entry.getValue()))
            .toList();
        // The classifier turns an analysis failure into a rebuild, which would hide it from this test.
        changes.forEach(change -> com.triumphinteractive.reload.core.InitializerComparator.changed(change, current::get));
        assertEquals(expected, new ChangeClassifier().classify(new ChangeSet(changes)), after);
    }

    private static Map<String, byte[]> compile(final String source, final boolean indy) {
        final CompilerConfiguration configuration = new CompilerConfiguration();
        configuration.getOptimizationOptions().put(CompilerConfiguration.INVOKEDYNAMIC, indy);
        final CompilationUnit unit = new CompilationUnit(configuration);
        unit.addSource("Page.groovy", source);
        unit.compile(Phases.CLASS_GENERATION);
        return unit.getClasses().stream().collect(
            java.util.stream.Collectors.toMap(GroovyClass::getName, GroovyClass::getBytes));
    }
}

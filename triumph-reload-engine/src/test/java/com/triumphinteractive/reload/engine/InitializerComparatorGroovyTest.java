package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /** Groovy 6 passes both operator methods of a compound assignment to one call. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void compoundAssignmentDuringInitializationRequiresRebuild(final boolean indy) {
        final List<String> operators = packedClosuresSupported()
            ? List.of("Object plus(o) { x = 'old'; this }", "void plusAssign(o) { x = 'old' }")
            : List.of("Object plus(o) { x = 'old'; this }");
        for (final String operator : operators) {
            for (final String use : List.of("def me = this; me += 1", "def me = this; { -> me += 1 }()")) {
                final String source = "class Page { def x; Page() { " + use + " }; " + operator + "; def minus(o) { 'other' } }";
                assertRunsNow(source, indy);
                assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
            }
            // The result can be the receiver, so a later call on it still reaches this class.
            assertRunsNow("class Page { def x; Page() { def me = this; me += 1; me.init() }; "
                + operator.replace("'old'", "'a'") + "; def init() { 'old' } }", indy);
            assertRunsNow("class Page { def x; static main = new Page(); static { main += 1 }; " + operator + " }", indy);
        }
        assertRunsNow("@groovy.transform.CompileStatic class Page { Object x; Page() { Page me = this; me += 1 }; "
            + "Page plus(Object o) { x = 'old'; this } }", indy);
        for (final String use : List.of("def n = 1; n += 1", "def text = 'a'; text += 'b'", "x = 1; x -= 1")) {
            final String source = "class Page { def x; Page() { " + use + " }; def plus(o) { 'old' }; def minus(o) { 'old' } }";
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
        }
    }

    /** Groovy 6 can move the body of a closure into a method of the enclosing class. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void packedClosuresFollowTheSameRule(final boolean indy) {
        org.junit.jupiter.api.Assumptions.assumeTrue(packedClosuresSupported(), "PackedClosures requires Groovy 6");
        for (final String annotation : List.of("@groovy.transform.PackedClosures ",
            "@groovy.transform.CompileStatic @groovy.transform.PackedClosures ")) {
            final String body = annotation + "class Page { Object x; Page() { x = [1].collect { Object it -> it.toString() + 'now' } }; "
                + "def index() { [1].collect { Object it -> it.toString() + 'later' } } }";
            assertTrue(compile(body, indy).size() == 1, "the closures must be packed");
            assertEdit(ReloadTier.CONTEXT_REBUILD, body, body.replace("'now'", "'changed'"), indy);
            assertEdit(ReloadTier.IN_PLACE, body, body.replace("'later'", "'changed'"), indy);
            assertRunsNow(annotation + "class Page { Object x; Page() { Page me = this; x = [1].collect { Object it -> me.init() } }; "
                + "Object init() { 'old' }; Object other() { 'other' } }", indy);
        }
        for (final String use : List.of("[this].each { it.init() }", "def me = this; [1].each { me.value = 1 }",
            "def me = this; [1].each { me += 1 }")) {
            final String source = "@groovy.transform.PackedClosures class Page { def x; Page() { " + use
                + " }; def init() { 'old' }; void setValue(v) { x = 'old' }; def plus(o) { 'old' }; def other() { 'other' } }";
            assertTrue(compile(source, indy).size() == 1, "the closure must be packed");
            assertRunsNow(source, indy);
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
        }
    }

    /** A callback gets its arguments from the object or method that runs it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void instancePassedThroughACallbackArgumentRequiresRebuild(final boolean indy) {
        final String helper = "; def helper(p) { p.init() }; def self() { this }; def init() { 'old' }; def other() { 'other' } }";
        final List<String> annotations = packedClosuresSupported()
            ? List.of("", "@groovy.transform.PackedClosures ") : List.of("");
        for (final String annotation : annotations) {
            for (final String use : List.of(
                "[this].collect { helper(it) }",
                "[1].collect { helper(self()) }",
                "[me: this].me.init()",
                "[this][0].init()",
                "[[this]].collect { it.collect { p -> helper(p) } }",
                "[a: this].collect { k, v -> helper(v) }",
                "[1].inject(this) { p, v -> helper(p) }",
                "this.with { helper(it) }",
                "[this].collect(this.&helper)")) {
                final String source = annotation + "class Page { def x = " + use + helper;
                assertRunsNow(source, indy);
                assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
            }
            for (final String use : List.of(
                "def c = { helper(it) }; c(this)",
                "def c = { helper(it) }; c.call(this)",
                "run { helper(it) }",
                "def l = []; l << this; l.each { helper(it) }",
                "def l = []; l.add(this); l.each { helper(it) }")) {
                assertRunsNow(annotation + "class Page { def x; Page() { " + use + " }; def run(c) { c(this) }" + helper, indy);
            }
        }
        assertRunsNow("@groovy.transform.CompileStatic class Page { Object x; Page() { x = [this].collect { Object it -> helper(it) } }; "
            + "@groovy.transform.CompileDynamic def helper(p) { p.init() }; def init() { 'old' } }", indy);
        // The exact report, whose closure must really be packed.
        if (packedClosuresSupported()) {
            final String packed = "@groovy.transform.PackedClosures class Page { def x = [this].collect { helper(it) }; "
                + "def helper(p) { p.init() }; def init() { 'old' } }";
            assertTrue(compile(packed, indy).size() == 1, "the closure must be packed");
            assertRunsNow(packed, indy);
        }
    }

    /** Every closure class has generated code that asks for its own class, which says nothing about its receivers. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void operatorsOnOtherValuesInAClosureStayInPlace(final boolean indy) {
        final String source = "class Page { def x = [1, 2].findAll { it == 1 && it }.collect { -it }; def negative() { 'old' }; "
            + "boolean asBoolean() { 'old' }; boolean equals(o) { 'old' } }";
        assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void packedClosureReceiversThatAreNotTheClassStayInPlace(final boolean indy) {
        org.junit.jupiter.api.Assumptions.assumeTrue(packedClosuresSupported(), "PackedClosures requires Groovy 6");
        final String source = "@groovy.transform.PackedClosures class Page { def x = [1].collect { 'later'.trim() }; "
            + "String trim() { 'old' } }";
        assertTrue(compile(source, indy).size() == 1, "the closure must be packed");
        assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
        for (final String use : List.of("['a'].collect { it.trim() }", "['a'].each { def n = 1; n += 1 }",
            "[3].findAll { it == 2 }", "['a'].collect { it.size }", "[1].each { title.trim() }",
            "[1].collect { helper('a') }")) {
            final String other = "@groovy.transform.PackedClosures class Page { def title = 'a'; def x; Page() { x = " + use
                + " }; String trim() { 'old' }; def plus(o) { 'old' }; boolean equals(o) { 'old' }; def getSize() { 'old' }; "
                + "def helper(p) { p.trim() } }";
            assertTrue(compile(other, indy).size() == 1, "the closure must be packed");
            assertEdit(ReloadTier.IN_PLACE, other, other.replace("'old'", "'new'"), indy);
        }
        assertRunsNow("@groovy.transform.PackedClosures class Page { def x = [1].collect { trim() }; String trim() { 'old' } }", indy);
    }

    /** Groovy gives these methods a name that a class doesn't have, or every property access. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dynamicDispatchHooksRequireRebuild(final boolean indy) {
        final String write = "me.value = 1";
        final String read = "x = me.value";
        final String call = "x = me.value(1)";
        for (final String[] hook : new String[][] {
            {write, "void setProperty(String name, Object value) { x = 'old' }"},
            {read, "Object getProperty(String name) { 'old' }"},
            {write, "void propertyMissing(String name, Object value) { x = 'old' }"},
            {read, "def propertyMissing(String name) { 'old' }"},
            {call, "def methodMissing(String name, args) { 'old' }"},
            {call, "Object invokeMethod(String name, Object args) { 'old' }"},
            {write, "void set(String name, Object value) { x = 'old' }"},
            {read, "def get(String name) { 'old' }"}}) {
            final String source = "class Page { def x; Page() { def me = this; " + hook[0] + " }; " + hook[1]
                + "; def other() { 'other' } }";
            assertRunsNow(source, indy);
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
            assertRunsNow(source.replace("def me = this; ", "").replace("me.", "this."), indy);
            assertRunsNow(source.replace("Page() { def me = this; " + hook[0], "Page() { def me = this; { -> " + hook[0] + " }()"), indy);
            if (packedClosuresSupported()) {
                assertRunsNow("@groovy.transform.PackedClosures " + source.replace(hook[0], "[1].each { " + hook[0] + " }"), indy);
            }
        }
        for (final String[] hook : new String[][] {
            {"static { Page.value = 1 }", "static void propertyMissing(String name, Object value) { println 'old' }"},
            {"static x = Page.value", "static propertyMissing(String name) { 'old' }"},
            {"static x = Page.value(1)", "static methodMissing(String name, args) { 'old' }"}}) {
            assertRunsNow("class Page { " + hook[0] + "; " + hook[1] + " }", indy);
        }
        assertRunsNow("class Page implements GroovyInterceptable { def x; Page() { def me = this; x = me.known(1) }; "
            + "def known(a) { 1 }; Object invokeMethod(String name, Object args) { 'old' } }", indy);
        assertRunsNow("class Page { def x; static main = new Page(value: 1); void propertyMissing(String n, v) { x = 'old' } }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void hooksThatAnInitializerCannotReachStayInPlace(final boolean indy) {
        for (final String use : List.of("def me = this; x = me.known(1)", "def me = this; x = me.title",
            "def me = this; me.title = 'b'", "x = 'a'.missing(1)", "def text = 'a'; x = text.missing",
            "x = Integer.valueOf(5)", "action = { missing(1); missing }", "def me = this; me.println('a')")) {
            final String source = "class Page { def x; def action; def title = 'a'; Page() { " + use
                + " }; def known(a) { 1 }; def propertyMissing(String n) { 'old' }; void propertyMissing(String n, v) { x = 'old' }; "
                + "def methodMissing(String n, a) { 'old' }; Object invokeMethod(String n, Object a) { 'old' } }";
            assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
        }
        // A property read calls neither the write hook nor the call hook.
        final String source = "class Page { def x; Page() { def me = this; x = me.value }; def getProperty(String n) { 1 }; "
            + "void setProperty(String n, Object v) { x = 'old' }; def methodMissing(String n, a) { 'old' } }";
        assertEdit(ReloadTier.IN_PLACE, source, source.replace("'old'", "'new'"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void traitInitializerThatCallsTheImplementingClassRequiresRebuild(final boolean indy) {
        assertRunsNow("trait Named { def x = init(); abstract String init() }\n"
            + "class Page implements Named { String init() { 'old' } }", indy);
        for (final String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
            for (final String use : List.of("Object x = this.init()", "Object x = [1].collect { init() }",
                "Object x = start(); Object start() { init() }", "Object x = start(); private Object start() { init() }",
                "Object x = [1].collect { [2].collect { init() } }")) {
                final String source = annotation + "trait Named { " + use + "; abstract Object init() }\n" + annotation
                    + "class Page implements Named { Object init() { 'old' }; Object other() { 'other' } }";
                assertRunsNow(source, indy);
                assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
            }
        }
        for (final String[] members : new String[][] {
            {"def x = foo; abstract getFoo()", "def getFoo() { 'old' }"},
            {"def x = start(); def start() { 'a' }", "def start() { 'old' }"},
            {"def x = make().call(); abstract make()", "def make() { return { 'old' } }"},
            {"def x = missing", "def propertyMissing(String n) { 'old' }"},
            {"def x = me().init(); def me() { this }", "def init() { 'old' }"},
            {"static x = this.init()", "static init() { 'old' }"}}) {
            assertRunsNow("trait Named { " + members[0] + " }\nclass Page implements Named { " + members[1] + " }", indy);
        }
        // The class can call a trait method, which calls back.
        assertRunsNow("trait Named { def describe() { init() }; abstract init() }\n"
            + "class Page implements Named { def x = describe(); def init() { 'old' } }", indy);
        assertRunsNow("trait Base { abstract init() }\ntrait Named extends Base { def x = init() }\n"
            + "class Page implements Named { def init() { 'old' } }", indy);
        assertRunsNow("trait Base { def x = init(); def init() { 'a' } }\ntrait Named extends Base { def init() { 'old' } }\n"
            + "class Page implements Named { }", indy);
        final String deferred = "trait Named { def x = 'a'.init(); def later = { init() }; def index() { init() }; abstract init() }\n"
            + "class Page implements Named { def init() { 'old' } }";
        assertEdit(ReloadTier.IN_PLACE, deferred, deferred.replace("'old'", "'new'"), indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unknownTraitInitializerRequiresRebuild(final boolean indy) {
        final String source = "trait Named { def x = 1 }\nclass Page implements Named { def index() { 'old' } }";
        final Map<String, byte[]> previous = compile(source, indy);
        final Map<String, byte[]> current = compile(source.replace("'old'", "'new'"), indy);
        final ChangeSet page = new ChangeSet(List.of(new FileChange(Path.of("Page.class"), ChangeKind.MODIFIED,
            previous.get("Page"), current.get("Page"))));
        final ChangeClassifier classifier = new ChangeClassifier();
        assertEquals(ReloadTier.IN_PLACE, classifier.classify(page, ignored -> false, current::get));
        assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(page, ignored -> false, name -> null));
        // The engine reads a trait that comes from a library through the class loader of the application.
        final ClassLoader library = new ClassLoader(null) {
            @Override
            public java.io.InputStream getResourceAsStream(final String name) {
                final byte[] bytes = current.get(name.replace(".class", "").replace('/', '.'));
                return bytes == null ? null : new java.io.ByteArrayInputStream(bytes);
            }
        };
        assertEquals(ReloadTier.IN_PLACE, classifier.classify(
            page, ignored -> false, name -> ReloadEngine.libraryTrait(name, library)));
        assertEquals(ReloadTier.IN_PLACE, classifier.classify(
            page, ignored -> false, ReloadEngine.withTraits(name -> null, Map.of(), library)));
        assertNull(ReloadEngine.libraryTrait("Page", library));
        assertNull(ReloadEngine.libraryTrait("Other$Trait$Helper", library));
    }

    /** Only the edited trait is compiled again, but the initializer that calls it is in the first of three. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initializerOfATraitThatIsNotCompiledAgainIsFollowed(final boolean indy) {
        final String source = "trait Base { def x = init(); def init() { 'a' } }\ntrait Middle extends Base { }\n"
            + "trait Named extends Middle { def init() { 'old' }; def other() { 'other' } }";
        final Map<String, byte[]> published = compile(source, indy);
        for (final String edited : List.of("'old'", "'other'")) {
            final Map<String, byte[]> current = compile(source.replace(edited, "'new'"), indy);
            current.keySet().removeIf(name -> !name.startsWith("Named"));
            final String helper = "Named$Trait$Helper";
            assertEquals(edited.equals("'old'"), com.triumphinteractive.reload.core.InitializerComparator.possiblyChanged(
                published.get(helper), ReloadEngine.withTraits(name -> null, published, null),
                current.get(helper), ReloadEngine.withTraits(current::get, published, null)));
        }
    }

    /** Groovy compiles these operators to runtime methods that call the operand by name. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void operatorsOnTheInstanceRequireRebuild(final boolean indy) {
        for (final String[] operator : new String[][] {
            {"-this", "def negative() { 'old' }"},
            {"+this", "def positive() { 'old' }"},
            {"~this", "def bitwiseNegate() { 'old' }"},
            {"this ? 1 : 2", "boolean asBoolean() { 'old' }"},
            {"!this", "boolean asBoolean() { 'old' }"},
            {"(Boolean) this", "boolean asBoolean() { 'old' }"},
            {"this == 3", "boolean equals(Object o) { 'old' }"},
            {"this != 3", "boolean equals(Object o) { 'old' }"},
            {"this < 3", "int compareTo(Object o) { 'old'.size() }"},
            {"this == 3", "int compareTo(Object o) { 'old'.size() }"},
            {"3 in this", "boolean isCase(Object o) { 'old' }"},
            {"this as String", "def asType(Class type) { 'old' }"}}) {
            for (final String use : List.of(operator[0], "{ -> " + operator[0] + " }()",
                "[this].collect { " + operator[0].replace("this", "it") + " }")) {
                final String source = "class Page implements Comparable { def x = " + use + "; " + operator[1]
                    + "; def other() { 'other' }" + (operator[1].contains("compareTo") ? " }" : "; int compareTo(Object o) { 1 } }");
                assertRunsNow(source, indy);
                if (packedClosuresSupported()) {
                    assertRunsNow("@groovy.transform.PackedClosures " + source, indy);
                }
                assertEdit(ReloadTier.IN_PLACE, source, source.replace("'other'", "'changed'"), indy);
            }
            assertRunsNow("class Page { def x; Page() { def me = this; x = " + operator[0].replace("this", "me") + " }; "
                + operator[1] + " }", indy);
            final String unrelated = "class Page { def x; Page() { def n = 1; x = " + operator[0].replace("this", "n") + " }; "
                + operator[1] + " }";
            assertEdit(ReloadTier.IN_PLACE, unrelated, unrelated.replace("'old'", "'changed'"), indy);
        }
        assertRunsNow("class Page { def x; Page() { if (this) x = 1 }; boolean asBoolean() { 'old' } }", indy);
        assertRunsNow("@groovy.transform.CompileStatic class Page { Object x; Page() { Page me = this; x = -me; "
            + "if (me) x = 1 }; Object negative() { 'a' }; boolean asBoolean() { 'old' } }", indy);
        // The result can be the operand, so a later call on it still reaches this class.
        assertRunsNow("class Page { def x; Page() { x = (-this).init() }; def negative() { this }; def init() { 'old' } }", indy);
    }

    /** Only a static call of the script bytecode adapter is a compound assignment. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ordinaryMethodNamedLikeTheCompoundAssignmentRequiresRebuild(final boolean indy) {
        assertRunsNow("class Page { def x; Page() { def me = this; me.compoundAssign(1, 2, 'aAssign', 'b') }; "
            + "def compoundAssign(a, b, c, d) { x = 'old' } }", indy);
        assertRunsNow("class Page { static x = compoundAssign(1, 2, 'aAssign', 'b'); "
            + "static compoundAssign(a, b, c, d) { 'old' } }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void compoundAssignmentUsesTheAssignmentOperatorFirst(final boolean indy) {
        org.junit.jupiter.api.Assumptions.assumeTrue(packedClosuresSupported(), "plusAssign requires Groovy 6");
        final String both = "class Page { def x; Page() { def me = this; me += 1 }; void plusAssign(Object o) { x = 'old' }; "
            + "def plus(Object o) { x = 'plus'; this } }";
        assertRunsNow(both, indy);
        assertEdit(ReloadTier.IN_PLACE, both, both.replace("'plus'", "'changed'"), indy);
        // Another parameter type may not accept the value, and then the plain operator runs.
        for (final String ambiguous : List.of(both.replace("plusAssign(Object o)", "plusAssign(String o)"),
            both.replace("void plusAssign(Object o)", "void plusAssign(Object o, Object p)"))) {
            assertEdit(ReloadTier.CONTEXT_REBUILD, ambiguous, ambiguous.replace("'plus'", "'changed'"), indy);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commonMethodNameWithWrongArityStillTriggersDynamicHooks(final boolean indy) {
        assertRunsNow("class Page { def x = this.toString(42); def methodMissing(String name, args) { 'old' } }", indy);
        assertRunsNow("class Page { def x = this.toString(42); def invokeMethod(String name, args) { 'old' } }", indy);
        assertEdit(ReloadTier.IN_PLACE,
            "class Page { def x = this.toString(); def methodMissing(String name, args) { 'old' } }",
            "class Page { def x = this.toString(); def methodMissing(String name, args) { 'new' } }", indy);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transitiveLibraryTraitInitializersAreTraversedAndFailUpwardWhenUnreadable(final boolean indy)
        throws Exception {
        final String librarySource = """
            trait Base {
                def x = init()
                def init() { 'a' }
            }
            trait Middle extends Base {}
            """;
        final Map<String, byte[]> libraryClasses = compile(librarySource, indy);
        final Path libDir = java.nio.file.Files.createTempDirectory("triumph-trait-lib");
        try {
            for (final Map.Entry<String, byte[]> entry : libraryClasses.entrySet()) {
                final Path target = libDir.resolve(entry.getKey().replace('.', '/') + ".class");
                java.nio.file.Files.createDirectories(target.getParent());
                java.nio.file.Files.write(target, entry.getValue());
            }
            final String appBefore = """
                trait Named extends Middle {
                    def init() { 'old' }
                    def other() { 'keep' }
                }
                class Page implements Named {}
                """;
            final String appAfterInit = appBefore.replace("'old'", "'new'");
            final String appAfterOther = appBefore.replace("'keep'", "'changed'");
            try (var libLoader = new java.net.URLClassLoader(
                new java.net.URL[] {libDir.toUri().toURL()},
                InitializerComparatorGroovyTest.class.getClassLoader())) {
                final Map<String, byte[]> before = compileWithLoader(appBefore, indy, libLoader);
                final Map<String, byte[]> afterInit = compileWithLoader(appAfterInit, indy, libLoader);
                final Map<String, byte[]> afterOther = compileWithLoader(appAfterOther, indy, libLoader);

                final List<FileChange> initChanges = modifiedOnly(before, afterInit);
                final List<FileChange> otherChanges = modifiedOnly(before, afterOther);
                final ChangeClassifier classifier = new ChangeClassifier();

                // With library lookup via ReloadEngine.withTraits, editing Named.init() rebuilds and Named.other() stays in place.
                assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(
                    new ChangeSet(initChanges), ignored -> false,
                    ReloadEngine.withTraits(afterInit::get, Map.of(), libLoader)));
                assertEquals(ReloadTier.IN_PLACE, classifier.classify(
                    new ChangeSet(otherChanges), ignored -> false,
                    ReloadEngine.withTraits(afterOther::get, Map.of(), libLoader)));

                // Without library lookup (Middle unreadable), trait ancestry is incomplete so editing Named fails upward.
                assertEquals(ReloadTier.CONTEXT_REBUILD, classifier.classify(
                    new ChangeSet(initChanges), ignored -> false, afterInit::get));
            }
        } finally {
            try (var walk = java.nio.file.Files.walk(libDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        java.nio.file.Files.deleteIfExists(path);
                    } catch (final java.io.IOException ignored) {
                    }
                });
            }
        }
    }

    private static List<FileChange> modifiedOnly(final Map<String, byte[]> previous, final Map<String, byte[]> current) {
        return current.entrySet().stream()
            .filter(entry -> !java.util.Arrays.equals(entry.getValue(), previous.get(entry.getKey())))
            .map(entry -> new FileChange(Path.of(entry.getKey() + ".class"), ChangeKind.MODIFIED,
                previous.get(entry.getKey()), entry.getValue()))
            .toList();
    }

    private static Map<String, byte[]> compileWithLoader(
        final String source, final boolean indy, final ClassLoader parent
    ) {
        final CompilerConfiguration configuration = new CompilerConfiguration();
        configuration.getOptimizationOptions().put(CompilerConfiguration.INVOKEDYNAMIC, indy);
        final groovy.lang.GroovyClassLoader loader = new groovy.lang.GroovyClassLoader(parent, configuration);
        final CompilationUnit unit = new CompilationUnit(configuration, null, loader);
        unit.addSource("Page.groovy", source);
        unit.compile(Phases.CLASS_GENERATION);
        return unit.getClasses().stream().collect(
            java.util.stream.Collectors.toMap(GroovyClass::getName, GroovyClass::getBytes));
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

    private static boolean packedClosuresSupported() {
        try {
            Class.forName("groovy.transform.PackedClosures");
            return true;
        } catch (final ClassNotFoundException unavailable) {
            return false;
        }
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

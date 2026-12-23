package com.triumphinteractive.reload.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Guards against reporting an edit as applied when the JVM never reruns the changed initializer. */
class InitializerChangeClassificationTest {
    private static final String BASE = """
        public class Sample {
            static int limit = 1;
            private String greeting = "old";
            public Sample() { }
            public Sample(int seed) { limit = seed; }
            public String run() { return greeting + limit; }
        }
        """;

    @TempDir
    private Path directory;
    private int compilations;

    @Test
    void staticFieldInitializerRequiresRebuild() throws Exception {
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(BASE, BASE.replace("limit = 1", "limit = 2")));
    }

    @Test
    void instanceFieldInitializerRequiresRebuild() throws Exception {
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(BASE, BASE.replace("\"old\"", "\"new\"")));
    }

    @Test
    void constructorBodyRequiresRebuild() throws Exception {
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(BASE, BASE.replace("limit = seed", "limit = seed + 1")));
    }

    @Test
    void constructorBranchTargetRequiresRebuild() throws Exception {
        final String before = BASE.replace("limit = seed;", "if (seed > 0) { limit = seed; } limit++;");
        final String after = BASE.replace("limit = seed;", "if (seed > 0) { limit = seed; limit++; }");
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, after));
    }

    @Test
    void enumConstantOrderRequiresRebuild() throws Exception {
        assertEquals(ReloadTier.CONTEXT_REBUILD,
            edit("public enum Sample { FIRST, SECOND }", "public enum Sample { SECOND, FIRST }"));
    }

    @Test
    void methodBodyEditStaysInPlace() throws Exception {
        assertEquals(ReloadTier.IN_PLACE, edit(BASE, BASE.replace("greeting + limit", "limit + greeting")));
    }

    @Test
    void commentsBlankLinesAndMemberOrderStayInPlace() throws Exception {
        final String moved = """
            // A comment that moves every line.

            public class Sample {

                static int limit = 1; // one
                private String greeting = "old";
                public String run() { return greeting + limit; }
                public Sample(int number) { limit = number; }
                public Sample() { }
            }
            """;
        assertEquals(ReloadTier.IN_PLACE, edit(BASE, moved));
    }

    @Test
    void staticLambdaBodyStaysInPlace() throws Exception {
        final String before = """
            public class Sample {
                static final java.util.function.Supplier<String> TEXT = () -> "old";
            }
            """;
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("old", "new")));
    }

    @Test
    void immediatelyInvokedLambdaRequiresRebuild() throws Exception {
        final String before = """
            import java.util.function.*;
            public class Sample {
                static final String TEXT = ((Supplier<String>) () -> "old").get();
                final int size = java.util.stream.Stream.of(1).map(i -> i + 10).findFirst().get();
                static final Supplier<String>[] LATER = new Supplier[] {() -> "array", null};
                final java.util.List<Supplier<String>> listed = java.util.List.of(() -> "listed", () -> "second");
            }
            """;
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, before.replace("old", "new")));
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, before.replace("i + 10", "i + 11")));
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("\"array\"", "\"changed\"")));
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("\"listed\"", "\"changed\"")));
    }

    @Test
    void lambdaReadBackFromAFieldOrVariableRequiresRebuild() throws Exception {
        final String before = """
            import java.util.function.*;
            public class Sample {
                static final Supplier<String> SOURCE = () -> "field";
                static final String TEXT = SOURCE.get();
                static final Supplier<String> KEPT = () -> "kept";
                static final Supplier<String> ALIAS = KEPT;
                private Supplier<String> handler;
                private final String size;
                public Sample() {
                    Supplier<String> now = () -> "variable";
                    Supplier<String> later = () -> "later";
                    size = now.get();
                    handler = later;
                }
                public String run() { return ALIAS.get() + handler.get(); }
            }
            """;
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, before.replace("\"field\"", "\"changed\"")));
        assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, before.replace("\"variable\"", "\"changed\"")));
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("\"kept\"", "\"changed\"")));
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("\"later\"", "\"changed\"")));
        assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace("ALIAS.get() + ", "\"x\" + ALIAS.get() + ")));
    }

    @Test
    void helperMethodCalledByAnInitializerRequiresRebuild() throws Exception {
        final String before = """
            import java.util.function.*;
            public class Sample {
                static final String FIRST = first(3);
                static final int REFERENCED = Stream.of("a").map(Sample::reference).findFirst().get();
                static final Function<String, Integer> STORED = Sample::storedReference;
                static final Supplier<String> PROVIDED = provide();
                private final String text;
                public Sample() { text = ordinary(); }
                private static String first(int depth) { return depth == 0 ? "end" : second(depth - 1); }
                private static String second(int depth) { return "second" + first(depth); }
                static Integer reference(String value) { return value.length() + 10; }
                static Integer storedReference(String value) { return value.length() + 20; }
                static Supplier<String> provide() { return () -> "provided"; }
                String ordinary() { return "ordinary"; }
                String unrelated() { return "unrelated"; }
            }
            """.replace("Stream.of", "java.util.stream.Stream.of");
        for (final String now : List.of("\"end\"", "\"second\"", "10", "\"ordinary\"")) {
            assertEquals(ReloadTier.CONTEXT_REBUILD, edit(before, before.replace(now, now + " + 1")
                .replace("\"end\" + 1", "\"END\"")), now);
        }
        for (final String later : List.of("20", "\"provided\"", "\"unrelated\"")) {
            assertEquals(ReloadTier.IN_PLACE, edit(before, before.replace(later, later + ".hashCode() + \"x\"")
                .replace("20.hashCode() + \"x\"", "21")), later);
        }
    }

    @Test
    void callerProofOverridesOnlyTheInitializerComparison() throws Exception {
        final FileChange initializer = change(BASE, BASE.replace("limit = 1", "limit = 2"));
        final FileChange structural = change(BASE, BASE.replace("public String run()", "public int extra; public String run()"));
        final ChangeClassifier classifier = new ChangeClassifier();

        assertEquals(ReloadTier.IN_PLACE, classifier.classify(new ChangeSet(List.of(initializer)), ignored -> true));
        assertEquals(ReloadTier.CONTEXT_REBUILD,
            classifier.classify(new ChangeSet(List.of(structural)), ignored -> true));
    }

    @Test
    void comparesConstantsByValueAndType() throws Exception {
        final byte[] before = compile("public class Sample { static double value = Math.abs(0.0d); }");
        assertFalse(InitializerComparator.changed(before, before.clone()));
        assertTrue(InitializerComparator.changed(before,
            compile("public class Sample { static double value = Math.abs(-0.0d); }")));
    }

    private ReloadTier edit(final String before, final String after) throws Exception {
        return new ChangeClassifier().classify(new ChangeSet(List.of(change(before, after))));
    }

    private FileChange change(final String before, final String after) throws Exception {
        return new FileChange(Path.of("build/classes/java/main/Sample.class"), ChangeKind.MODIFIED,
            compile(before), compile(after));
    }

    private byte[] compile(final String source) throws Exception {
        final Path root = Files.createDirectory(directory.resolve("compilation-" + compilations++));
        final Path file = Files.writeString(root.resolve("Sample.java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-g", "-d", root.toString(), file.toString()));
        return Files.readAllBytes(root.resolve("Sample.class"));
    }
}

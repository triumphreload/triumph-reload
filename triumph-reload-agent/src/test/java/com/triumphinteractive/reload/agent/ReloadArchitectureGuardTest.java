package com.triumphinteractive.reload.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

class ReloadArchitectureGuardTest {
    private static final List<String> PRODUCT_MODULES = List.of(
        "triumph-reload-core",
        "triumph-reload-browser",
        "triumph-reload-agent",
        "triumph-reload-watch",
        "triumph-reload-engine",
        "triumph-reload-gradle",
        "triumph-reload-spring",
        "triumph-reload-grails");

    private static final String ISOLATED_COMPILER_WORKER = "StagedGroovyWorker.java";

    @Test
    void productSourcesContainNoForbiddenMechanismSignals() throws IOException {
        final Map<Path, Set<ForbiddenMechanism>> violations = new LinkedHashMap<>();
        for (final Path source : productSources()) {
            final Set<ForbiddenMechanism> signals = signalsIn(source);
            if (ISOLATED_COMPILER_WORKER.equals(source.getFileName().toString())
                && signals.remove(ForbiddenMechanism.PROCESS_RELAUNCH)) {
                final String content = Files.readString(source);
                assertFalse(content.contains("bootclasspath") || content.contains("appendToBootstrapClassLoaderSearch"),
                    "Isolated compiler worker must never modify bootstrap classpath");
                assertTrue(content.contains("StagedGroovyWorker.class.getName()"),
                    "Isolated compiler worker must only launch StagedGroovyWorker, not relaunch the application");
            }
            if (!signals.isEmpty()) {
                violations.put(source, signals);
            }
        }

        assertTrue(violations.isEmpty(), () -> "Forbidden reload-architecture signals: " + violations);
    }

    @Test
    void preciseStaticRulesRecognizeEachForbiddenMechanism() throws IOException {
        final Map<ForbiddenMechanism, String> probes = Map.of(
            ForbiddenMechanism.STATE_BEHAVIOR_SPLITTING,
            "class Probe extends ClassLoader { Class<?> run(byte[] bytes) { "
                + "return defineClass(null, bytes, 0, bytes.length); } }",
            ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING,
            "import java.lang.invoke.MutableCallSite; class Probe { MutableCallSite route; }",
            ForbiddenMechanism.FORWARDING_SURROGATES,
            "class Probe { void run() { java.lang.reflect.Proxy.newProxyInstance(null, null, null); } }",
            ForbiddenMechanism.PROCESS_RELAUNCH,
            "class Probe { void run() throws Exception { new ProcessBuilder(\"java\").start(); } }",
            ForbiddenMechanism.INSERTED_SUPERCLASS_INITIALIZATION,
            "class Probe { void run(Class<?> type) throws Exception { "
                + "type.getSuperclass().getDeclaredConstructor().newInstance(); } }",
            ForbiddenMechanism.SYNTHETIC_NAME_REMAP,
            "class Probe { String run(String name) { return name.replace('$', '.'); } }");

        for (final Map.Entry<ForbiddenMechanism, String> probe : probes.entrySet()) {
            assertTrue(signalsIn(source("Probe", probe.getValue())).contains(probe.getKey()),
                () -> "Rule did not recognize " + probe.getKey());
        }
        assertTrue(signalsIn(source("RuntimeExec",
            "class RuntimeExec { void run() throws Exception { Runtime.getRuntime().exec(\"java\"); } }"))
            .contains(ForbiddenMechanism.PROCESS_RELAUNCH));
        assertTrue(signalsIn(source("QualifiedDispatch",
            "class QualifiedDispatch { java.lang.invoke.MutableCallSite route; }"))
            .contains(ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING));
        assertTrue(signalsIn(source("WildcardDispatch",
            "import java.lang.invoke.*; class WildcardDispatch { SwitchPoint route; }"))
            .contains(ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING));
        assertTrue(signalsIn(source("QualifiedRuntimeExec",
            "class QualifiedRuntimeExec { void run() throws Exception { "
                + "java.lang.Runtime.getRuntime().exec(\"java\"); } }"))
            .contains(ForbiddenMechanism.PROCESS_RELAUNCH));
        assertTrue(signalsIn(source("ProxyTypeTest",
            "class ProxyTypeTest { boolean run(Object value) { "
                + "return java.lang.reflect.Proxy.isProxyClass(value.getClass()); } }")).isEmpty());
        assertTrue(signalsIn(source("ProxyMetadata",
            "class ProxyMetadata { Object run(Object value) { "
                + "return java.lang.reflect.Proxy.getInvocationHandler(value); } }")).isEmpty());
        assertTrue(signalsIn(source("NestedProxyCreation",
            "class NestedProxyCreation { Object run() { return java.lang.reflect.Proxy.getInvocationHandler("
                + "java.lang.reflect.Proxy.newProxyInstance(null, null, null)); } }"))
            .contains(ForbiddenMechanism.FORWARDING_SURROGATES));
        assertTrue(signalsIn(source("ImportedProxyTypeTest",
            "import java.lang.reflect.Proxy; class ImportedProxyTypeTest { boolean run(Object value) { "
                + "return Proxy.isProxyClass(value.getClass()); } }"))
            .contains(ForbiddenMechanism.FORWARDING_SURROGATES));
        assertTrue(signalsIn(source("QualifiedProxyCreation",
            "class QualifiedProxyCreation { Object run() { "
                + "return java.lang.reflect.Proxy.newProxyInstance(null, null, null); } }"))
            .contains(ForbiddenMechanism.FORWARDING_SURROGATES));
        assertTrue(signalsIn(source("StaticProxy",
            "import static java.lang.reflect.Proxy.newProxyInstance; "
                + "class StaticProxy { void run() { newProxyInstance(null, null, null); } }"))
            .contains(ForbiddenMechanism.FORWARDING_SURROGATES));
        assertTrue(signalsIn(source("RuntimeAlias",
            "class RuntimeAlias { void run() throws Exception { Runtime runtime = Runtime.getRuntime(); "
                + "runtime.exec(\"java\"); } }"))
            .contains(ForbiddenMechanism.PROCESS_RELAUNCH));
        assertTrue(signalsIn(source("ProcessBuilderAlias",
            "class ProcessBuilderAlias { ProcessBuilder factory() { return null; } "
                + "void run() throws Exception { ProcessBuilder builder = factory(); builder.start(); "
                + "ProcessBuilder.startPipeline(java.util.List.of()); } }"))
            .contains(ForbiddenMechanism.PROCESS_RELAUNCH));
        assertTrue(signalsIn(source("SplitSuperclass",
            "class SplitSuperclass { void run(Class<?> type) throws Exception { "
                + "Class<?> parent = type.getSuperclass(); var constructor = parent.getDeclaredConstructor(); "
                + "constructor.newInstance(); } }"))
            .contains(ForbiddenMechanism.INSERTED_SUPERCLASS_INITIALIZATION));
        assertTrue(signalsIn(source("MemberReferences",
            "import java.util.function.*; class MemberReferences extends ClassLoader { "
                + "Function<String[], ProcessBuilder> process = ProcessBuilder::new; "
                + "Function<byte[], Class<?>> definition = this::defineClass; "
                + "Class<?> defineClass(byte[] bytes) { return null; } }"))
            .containsAll(Set.of(ForbiddenMechanism.PROCESS_RELAUNCH,
                ForbiddenMechanism.STATE_BEHAVIOR_SPLITTING)));
        assertTrue(signalsIn(source("ConstantMarker",
            "class ConstantMarker { static final String DOLLAR = \"$\"; "
                + "static final String MARKER = DOLLAR; String run(String binaryName) { "
                + "return binaryName.replace((String) (MARKER + \"\"), \".\"); } }"))
            .contains(ForbiddenMechanism.SYNTHETIC_NAME_REMAP));
        assertTrue(signalsIn(source("NegativeControls",
            "import java.net.Proxy; class NegativeControls { Proxy proxy; Executor executor; "
                + "static class Executor { void exec() { } } "
                + "String regex(String text) { return text.replaceAll(\"(x)\", \"$1\"); } "
                + "String currency(String text) { return text.replace(\"$\", \"USD\"); } "
                + "Class<?> parent(Class<?> type) throws Exception { executor.exec(); "
                + "var constructor = String.class.getDeclaredConstructor(); constructor.newInstance(); "
                + "return type.getSuperclass(); } }"))
            .isEmpty());
    }

    @Test
    void passiveTransformerNeverRewritesMainBootstrapOrIncompleteDefinitions() throws Exception {
        final ClassBytesCache cache = new ClassBytesCache(4);
        final var transformer = cache.transformer();

        assertNull(transformer.transform(null, null, null, null, null));
        assertTrue(cache.get(null, "example.Incomplete").isEmpty());

        final byte[] bootstrapBytes = {1, 2, 3};
        assertNull(transformer.transform(null, "example/Bootstrap", null, null, bootstrapBytes));
        assertArrayEquals(bootstrapBytes, cache.get(null, "example.Bootstrap").orElseThrow());

        final byte[] mainBytes = {4, 5, 6};
        assertNull(transformer.transform(getClass().getClassLoader(), "example/Main", null, null, mainBytes));
        assertArrayEquals(mainBytes, cache.get(getClass().getClassLoader(), "example.Main").orElseThrow());

        final byte[] moduleBytes = {7, 8, 9};
        assertNull(transformer.transform(getClass().getModule(), getClass().getClassLoader(),
            "example/ModuleAware", null, null, moduleBytes));
        assertArrayEquals(moduleBytes,
            cache.get(getClass().getClassLoader(), "example.ModuleAware").orElseThrow());
    }

    private static List<Path> productSources() throws IOException {
        final Path repositoryRoot = repositoryRoot();
        try (Stream<Path> directories = Files.list(repositoryRoot)) {
            final Set<String> discovered = directories
                .filter(Files::isDirectory)
                .filter(path -> path.getFileName().toString().startsWith("triumph-reload-"))
                .filter(path -> Files.isDirectory(path.resolve("src/main/java")))
                .map(path -> path.getFileName().toString())
                .collect(java.util.stream.Collectors.toSet());
            assertEquals(Set.copyOf(PRODUCT_MODULES), discovered,
                "PRODUCT_MODULES must include every product main-source module");
        }
        final List<Path> sources = new java.util.ArrayList<>();
        for (final String module : PRODUCT_MODULES) {
            final Path sourceRoot = repositoryRoot.resolve(module).resolve("src/main/java");
            assertTrue(Files.isDirectory(sourceRoot), () -> "Missing product source root: " + sourceRoot);
            try (Stream<Path> paths = Files.walk(sourceRoot)) {
                paths.filter(path -> path.toString().endsWith(".java")).forEach(sources::add);
            }
        }
        assertFalse(sources.isEmpty(), "No product sources found");
        return sources;
    }

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("settings.gradle"))
                && Files.isDirectory(candidate.resolve("triumph-reload-agent"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Could not locate repository root from the test working directory");
    }

    private static Set<ForbiddenMechanism> signalsIn(final Path source) throws IOException {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "The policy gate requires a JDK compiler");
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, null)) {
            return signalsIn(compiler, files.getJavaFileObjects(source.toFile()));
        }
    }

    private static Set<ForbiddenMechanism> signalsIn(final JavaFileObject source) throws IOException {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "The policy gate requires a JDK compiler");
        return signalsIn(compiler, List.of(source));
    }

    private static Set<ForbiddenMechanism> signalsIn(final JavaCompiler compiler,
                                                       final Iterable<? extends JavaFileObject> sources) throws IOException {
        final JavacTask task = (JavacTask) compiler.getTask(
            null, null, null, List.of("-proc:none"), null, sources);
        final Set<ForbiddenMechanism> signals = EnumSet.noneOf(ForbiddenMechanism.class);
        for (final CompilationUnitTree unit : task.parse()) {
            final ForbiddenMechanismScanner scanner = new ForbiddenMechanismScanner();
            scanner.scan(unit, signals);
        }
        return signals;
    }

    private static JavaFileObject source(final String className, final String content) {
        return new SimpleJavaFileObject(URI.create("string:///" + className + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(final boolean ignoreEncodingErrors) {
                return content;
            }
        };
    }

    private enum ForbiddenMechanism {
        STATE_BEHAVIOR_SPLITTING,
        MUTABLE_DISPATCH_ROUTING,
        FORWARDING_SURROGATES,
        PROCESS_RELAUNCH,
        INSERTED_SUPERCLASS_INITIALIZATION,
        SYNTHETIC_NAME_REMAP
    }

    private static final class ForbiddenMechanismScanner extends TreeScanner<Void, Set<ForbiddenMechanism>> {
        private final Set<String> syntheticMarkerIdentifiers = new HashSet<>();
        private final Set<String> runtimeIdentifiers = new HashSet<>();
        private final Set<String> superclassIdentifiers = new HashSet<>();
        private final Set<String> superclassConstructorIdentifiers = new HashSet<>();
        private boolean mutableDispatchWildcard;
        private boolean reflectionWildcard;

        @Override
        public Void visitIdentifier(final IdentifierTree node, final Set<ForbiddenMechanism> signals) {
            final String name = node.getName().toString();
            if (mutableDispatchWildcard && isMutableDispatchType(name)) {
                signals.add(ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING);
            }
            if (reflectionWildcard && isReflectionProxyType(name)) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            if (name.equals("ProcessBuilder")) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            return super.visitIdentifier(node, signals);
        }

        @Override
        public Void visitMemberSelect(final MemberSelectTree node, final Set<ForbiddenMechanism> signals) {
            final String selected = node.toString();
            if (selected.equals("java.lang.reflect.Proxy.isProxyClass")
                || selected.equals("java.lang.reflect.Proxy.getInvocationHandler")) {
                // Inspecting existing proxy metadata creates no proxy and forwards no call.
                return null;
            }
            if (selected.startsWith("java.lang.invoke.") && isMutableDispatchType(selected)) {
                signals.add(ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING);
            }
            if (selected.startsWith("java.lang.reflect.") && isReflectionProxyType(selected)) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            if (selected.equals("java.lang.ProcessBuilder")) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            return super.visitMemberSelect(node, signals);
        }

        @Override
        public Void visitMemberReference(final MemberReferenceTree node,
                                         final Set<ForbiddenMechanism> signals) {
            final String name = node.getName().toString();
            final String qualifier = node.getQualifierExpression().toString();
            if (name.equals("exec") && isRuntimeReceiver(node.getQualifierExpression())
                || node.getMode() == MemberReferenceTree.ReferenceMode.NEW
                && (qualifier.equals("ProcessBuilder") || qualifier.equals("java.lang.ProcessBuilder"))) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            if (name.equals("defineClass") || name.equals("defineHiddenClass")
                || name.equals("defineHiddenClassWithClassData")) {
                signals.add(ForbiddenMechanism.STATE_BEHAVIOR_SPLITTING);
            }
            if (name.equals("newProxyInstance")) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            return super.visitMemberReference(node, signals);
        }

        @Override
        public Void visitVariable(final VariableTree node, final Set<ForbiddenMechanism> signals) {
            if (containsSyntheticMarker(node.getInitializer())) {
                syntheticMarkerIdentifiers.add(node.getName().toString());
            }
            final String type = node.getType() == null ? "" : node.getType().toString();
            if (type.equals("Runtime") || type.equals("java.lang.Runtime")
                || invokesMethod(node.getInitializer(), "getRuntime")) {
                runtimeIdentifiers.add(node.getName().toString());
            }
            if (invokesMethod(node.getInitializer(), "getSuperclass")) {
                superclassIdentifiers.add(node.getName().toString());
            }
            if (isConstructorLookupOnSuperclass(node.getInitializer())) {
                superclassConstructorIdentifiers.add(node.getName().toString());
            }
            return super.visitVariable(node, signals);
        }

        @Override
        public Void visitImport(final ImportTree node, final Set<ForbiddenMechanism> signals) {
            final String imported = node.getQualifiedIdentifier().toString();
            if (imported.equals("java.lang.invoke.*")) {
                mutableDispatchWildcard = true;
            }
            if (imported.equals("java.lang.reflect.*")) {
                reflectionWildcard = true;
            }
            if (imported.startsWith("java.lang.invoke.") && isMutableDispatchType(imported)) {
                signals.add(ForbiddenMechanism.MUTABLE_DISPATCH_ROUTING);
            }
            if (imported.startsWith("java.lang.reflect.") && isReflectionProxyType(imported)) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            if (node.isStatic() && imported.endsWith(".Proxy.newProxyInstance")) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            if (node.isStatic() && imported.endsWith(".Runtime.getRuntime")) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            return super.visitImport(node, signals);
        }

        @Override
        public Void visitNewClass(final NewClassTree node, final Set<ForbiddenMechanism> signals) {
            if (node.getIdentifier().toString().equals("ProcessBuilder")
                || node.getIdentifier().toString().equals("java.lang.ProcessBuilder")) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            return super.visitNewClass(node, signals);
        }

        @Override
        public Void visitMethodInvocation(final MethodInvocationTree node,
                                          final Set<ForbiddenMechanism> signals) {
            final String name = methodName(node);
            if (name.equals("defineClass") || name.equals("defineHiddenClass") || name.equals("defineHiddenClassWithClassData")) {
                signals.add(ForbiddenMechanism.STATE_BEHAVIOR_SPLITTING);
            }
            if (name.equals("newProxyInstance") && node.getMethodSelect().toString().endsWith("Proxy.newProxyInstance")) {
                signals.add(ForbiddenMechanism.FORWARDING_SURROGATES);
            }
            if (name.equals("exec") && node.getMethodSelect() instanceof MemberSelectTree exec
                && isRuntimeReceiver(exec.getExpression())) {
                signals.add(ForbiddenMechanism.PROCESS_RELAUNCH);
            }
            if (invokesInsertedSuperclassConstructor(node)) {
                signals.add(ForbiddenMechanism.INSERTED_SUPERCLASS_INITIALIZATION);
            }
            if ((name.equals("replace") || name.equals("replaceAll") || name.equals("replaceFirst"))
                && looksLikeClassNameReplacement(node)
                && node.getArguments().stream().anyMatch(this::isSyntheticNameMarker)) {
                signals.add(ForbiddenMechanism.SYNTHETIC_NAME_REMAP);
            }
            return super.visitMethodInvocation(node, signals);
        }

        private static boolean isMutableDispatchType(final String type) {
            return type.equals("MutableCallSite") || type.endsWith(".MutableCallSite")
                || type.equals("VolatileCallSite") || type.endsWith(".VolatileCallSite")
                || type.equals("SwitchPoint") || type.endsWith(".SwitchPoint");
        }

        private static boolean isReflectionProxyType(final String type) {
            return type.equals("InvocationHandler") || type.endsWith(".InvocationHandler")
                || type.equals("Proxy") || type.endsWith(".Proxy");
        }

        private static String methodName(final MethodInvocationTree invocation) {
            final ExpressionTree select = invocation.getMethodSelect();
            return select instanceof MemberSelectTree member ? member.getIdentifier().toString() : select.toString();
        }

        private boolean isSyntheticNameMarker(final ExpressionTree argument) {
            return containsSyntheticMarker(argument);
        }

        private boolean containsSyntheticMarker(final ExpressionTree expression) {
            if (expression instanceof LiteralTree literal) {
                final Object value = literal.getValue();
                return Character.valueOf('$').equals(value) || "$".equals(value);
            }
            if (expression instanceof IdentifierTree identifier) {
                return syntheticMarkerIdentifiers.contains(identifier.getName().toString());
            }
            if (expression instanceof BinaryTree binary) {
                return containsSyntheticMarker(binary.getLeftOperand())
                    || containsSyntheticMarker(binary.getRightOperand());
            }
            if (expression instanceof ParenthesizedTree parenthesized) {
                return containsSyntheticMarker(parenthesized.getExpression());
            }
            return expression instanceof TypeCastTree cast && containsSyntheticMarker(cast.getExpression());
        }

        private boolean invokesInsertedSuperclassConstructor(final MethodInvocationTree invocation) {
            if (!methodName(invocation).equals("newInstance")
                || !(invocation.getMethodSelect() instanceof MemberSelectTree newInstance)) {
                return false;
            }
            final ExpressionTree receiver = unwrap(newInstance.getExpression());
            return receiver instanceof IdentifierTree identifier
                && superclassConstructorIdentifiers.contains(identifier.getName().toString())
                || isConstructorLookupOnSuperclass(receiver);
        }

        private boolean isConstructorLookupOnSuperclass(final ExpressionTree expression) {
            final ExpressionTree unwrapped = unwrap(expression);
            if (!(unwrapped instanceof MethodInvocationTree constructor)
                || !(methodName(constructor).equals("getConstructor")
                || methodName(constructor).equals("getDeclaredConstructor"))
                || !(constructor.getMethodSelect() instanceof MemberSelectTree select)) {
                return false;
            }
            final ExpressionTree receiver = unwrap(select.getExpression());
            return receiver instanceof IdentifierTree identifier
                && superclassIdentifiers.contains(identifier.getName().toString())
                || receiver instanceof MethodInvocationTree method && methodName(method).equals("getSuperclass");
        }

        private boolean isRuntimeReceiver(final ExpressionTree expression) {
            final ExpressionTree receiver = unwrap(expression);
            return receiver instanceof IdentifierTree identifier
                && runtimeIdentifiers.contains(identifier.getName().toString())
                || receiver instanceof MethodInvocationTree method && methodName(method).equals("getRuntime")
                || receiver.toString().equals("Runtime") || receiver.toString().equals("java.lang.Runtime");
        }

        private static boolean invokesMethod(final ExpressionTree expression, final String name) {
            final ExpressionTree unwrapped = unwrap(expression);
            return unwrapped instanceof MethodInvocationTree invocation && methodName(invocation).equals(name);
        }

        private static ExpressionTree unwrap(final ExpressionTree expression) {
            ExpressionTree current = expression;
            while (current instanceof ParenthesizedTree parenthesized) {
                current = parenthesized.getExpression();
            }
            while (current instanceof TypeCastTree cast) {
                current = cast.getExpression();
            }
            return current;
        }

        private static boolean looksLikeClassNameReplacement(final MethodInvocationTree invocation) {
            if (!(invocation.getMethodSelect() instanceof MemberSelectTree member)) {
                return false;
            }
            final String receiver = member.getExpression().toString().toLowerCase(java.util.Locale.ROOT);
            return receiver.contains("class") || receiver.contains("binary") || receiver.contains("internal")
                || receiver.contains("synthetic") || receiver.contains("fingerprint") || receiver.equals("name");
        }
    }
}

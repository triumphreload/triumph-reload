package com.triumphinteractive.reload.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Follows the methods and closures that the initializers of one class run.
 *
 * <p>Order and branches are ignored: a place counts as holding every closure that any executed method
 * stores there. A closure that is only stored stays out. Every method runs at most once here, so
 * recursion ends.</p>
 *
 * <p>The class and its instances are followed the same way through variables, fields, arguments, and
 * results. A call by name runs the methods, closures, and accessors of that name once one of them reaches
 * its receiver.</p>
 */
final class InitializerRun {
    private static final String ANY_FIELD = InitializerClosures.FIELD + "*";
    private static final Pattern GETTER = Pattern.compile("(get|is)[^a-z(][^(]*\\(\\).*");
    private static final Pattern SETTER = Pattern.compile("set[^a-z(][^(]*\\([^)]+\\).*");
    /** Inherited properties whose value is the class, the instance, or something that acts for it. */
    private static final Set<String> SELF_PROPERTIES = Set.of("class", "metaClass", "thisObject", "owner", "delegate");

    private final String owner;
    private final Map<String, InitializerClosures> methods;
    private final Function<String, byte[]> classBytes;
    private final Set<String> executed = new LinkedHashSet<>();
    private final Set<String> used = new HashSet<>();
    private final Map<String, Set<String>> stored = new HashMap<>();
    private final Set<String> closureClasses = new LinkedHashSet<>();
    /** Places that may hold the class or an instance of it, and where their values go next. */
    private final Set<String> selves = new HashSet<>();
    private final Map<String, Set<String>> selfFlows = new HashMap<>();
    private final Map<String, InitializerCallSite> receivers = new HashMap<>();
    private final Set<String> activated = new HashSet<>();
    private boolean closureHandlesSelf;

    /**
     * @param owner internal name of the class
     * @param methods its methods by name and descriptor
     * @param classBytes class bytes by binary name, or null where unknown
     */
    InitializerRun(final String owner, final Map<String, InitializerClosures> methods,
        final Function<String, byte[]> classBytes) {
        this.owner = owner;
        this.methods = methods;
        this.classBytes = classBytes;
        selves.add(InitializerClosures.SELF);
    }

    /** Returns name and descriptor of every method that ran. */
    Set<String> executed() {
        return executed;
    }

    /** Returns the internal names of the generated closure classes that ran. */
    Set<String> closureClasses() {
        return closureClasses;
    }

    /** Runs one method. A name that this class only inherits cannot be followed. */
    void execute(final String key) {
        final InitializerClosures method = methods.get(key);
        if (method == null || !executed.add(key)) {
            return;
        }
        final List<InitializerCallSite> sites = method.sites();
        sites.forEach(site -> receivers.put(site.receiver(), site));
        for (final InitializerClosures.Flow flow : method.flows()) {
            if (flow.target().equals(InitializerClosures.USED)) {
                use(flow.value());
            } else {
                store(flow.value(), flow.target());
            }
        }
        connectParameters(key, method.hasSelf());
        method.selfFlows().forEach(flow -> connect(flow.value(), flow.target()));
        for (final String call : method.calls()) {
            if (call.startsWith(InitializerClosures.RETURN)) {
                execute(after(call, InitializerClosures.RETURN));
            } else {
                final String name = after(call, InitializerClosures.CALL);
                for (final String called : named(name)) {
                    connect(InitializerClosures.RETURN + called, call);
                    execute(called);
                }
                // Groovy also resolves name() to a closure in the property of that name.
                useProperty(name);
            }
        }
        for (final InitializerCallSite site : sites) {
            if (site.instance()) {
                receivedSelf(site);
            } else if (site.own()) {
                activate(site);
            } else {
                // An unknown method may return an argument.
                connect(site.arguments(), site.result());
            }
        }
    }

    /** The first variable of an instance method is the instance. The others get the arguments. */
    private void connectParameters(final String key, final boolean hasSelf) {
        final String variable = InitializerClosures.LOCAL + key + "#";
        if (hasSelf) {
            markSelf(variable + 0);
        }
        final int start = key.indexOf('(');
        int variables = hasSelf && !owner.endsWith("$Trait$Helper") ? 1 : 0;
        for (final Type argument : Type.getArgumentTypes(key.substring(start))) {
            variables += argument.getSize();
        }
        for (int index = hasSelf ? 1 : 0; index < variables; index++) {
            connect(InitializerClosures.PARAMETER + key.substring(0, start), variable + index);
        }
    }

    private void store(final String value, final String target) {
        stored.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(value);
        if (used.contains(target) || used.contains(ANY_FIELD) && target.startsWith(InitializerClosures.FIELD)) {
            use(value);
        }
    }

    private void connect(final String value, final String target) {
        if (selfFlows.computeIfAbsent(value, ignored -> new LinkedHashSet<>()).add(target) && selves.contains(value)) {
            markSelf(target);
        }
    }

    private void markSelf(final String place) {
        if (!selves.add(place)) {
            return;
        }
        final InitializerCallSite site = receivers.get(place);
        if (site != null) {
            receivedSelf(site);
        }
        List.copyOf(selfFlows.getOrDefault(place, Set.of())).forEach(this::markSelf);
    }

    /** Runs a call whose receiver is the class or an instance of it. */
    private void receivedSelf(final InitializerCallSite site) {
        activate(site);
        if (site.constructs() && site.namedArguments()) {
            write(site, null);
        }
        final boolean read = site.operation() == InitializerCallSite.Operation.READ;
        final boolean reads = read || InitializerCallSite.reflective(site.name()) == InitializerCallSite.Operation.READ;
        final String name = reads && !read ? site.argument() : site.name();
        // An unknown method may return the instance it is called on, but a getter hardly ever does.
        final String property = reads ? name : name == null ? null : property(name);
        if (name == null || site.constructs() || property != null && SELF_PROPERTIES.contains(property)
            || property == null && named(name).isEmpty()) {
            markSelf(site.result());
        }
    }

    /** Runs whatever a call by name may run in this class. */
    private void activate(final InitializerCallSite site) {
        if (!activated.add(site.id())) {
            return;
        }
        String name = site.name();
        InitializerCallSite.Operation operation = site.operation();
        final InitializerCallSite.Operation reflective = InitializerCallSite.reflective(name);
        if (operation == InitializerCallSite.Operation.INVOKE && reflective != null) {
            // The class may define this method itself.
            invoke(site, name);
            operation = reflective;
            name = site.argument();
        }
        switch (operation) {
            case INVOKE -> invoke(site, name);
            case READ -> read(site, name);
            case WRITE -> write(site, name);
        }
    }

    /** A null name is unknown, so every method counts. */
    private void invoke(final InitializerCallSite site, final String name) {
        final List<String> targets = name == null ? List.copyOf(methods.keySet()) : named(name);
        for (final String key : targets) {
            connect(site.arguments(), InitializerClosures.PARAMETER + key.substring(0, key.indexOf('(')));
            connect(InitializerClosures.RETURN + key, site.result());
            store(InitializerClosures.METHOD_BODY + key, site.result());
            execute(key);
        }
        if (name == null) {
            use(ANY_FIELD);
        } else {
            useProperty(name);
        }
    }

    private void read(final InitializerCallSite site, final String name) {
        final List<String> targets = name == null ? matching(GETTER) : accessors(name);
        for (final String key : targets) {
            connect(InitializerClosures.RETURN + key, site.result());
            store(InitializerClosures.METHOD_BODY + key, site.result());
            execute(key);
        }
        if (name == null) {
            store(ANY_FIELD, site.result());
        } else {
            connect(InitializerClosures.FIELD + name, site.result());
            store(InitializerClosures.FIELD + name, site.result());
        }
    }

    private void write(final InitializerCallSite site, final String name) {
        final List<String> targets = name == null ? matching(SETTER) : setters(name);
        for (final String key : targets) {
            connect(site.arguments(), InitializerClosures.PARAMETER + key.substring(0, key.indexOf('(')));
            execute(key);
        }
        if (name != null) {
            connect(site.arguments(), InitializerClosures.FIELD + name);
        }
    }

    /** Runs everything that a value or place may hold. */
    private void use(final String value) {
        if (!used.add(value)) {
            return;
        }
        List.copyOf(stored.getOrDefault(value, Set.of())).forEach(this::use);
        if (value.equals(ANY_FIELD)) {
            List.copyOf(stored.keySet()).stream().filter(place -> place.startsWith(InitializerClosures.FIELD))
                .forEach(this::use);
        } else if (value.startsWith(InitializerClosures.CLOSURE_CLASS)) {
            runClosureClass(after(value, InitializerClosures.CLOSURE_CLASS));
        } else if (value.startsWith(InitializerClosures.METHOD_BODY)) {
            executeAndUse(List.of(after(value, InitializerClosures.METHOD_BODY)));
        } else if (value.startsWith(InitializerClosures.METHOD_POINTER)) {
            executeAndUse(named(after(value, InitializerClosures.METHOD_POINTER)));
        } else if (value.startsWith(InitializerClosures.CALL)) {
            executeAndUse(named(after(value, InitializerClosures.CALL)));
        }
    }

    private void useProperty(final String name) {
        executeAndUse(accessors(name));
        use(InitializerClosures.FIELD + name);
    }

    private void executeAndUse(final Collection<String> keys) {
        for (final String key : keys) {
            execute(key);
            use(InitializerClosures.RETURN + key);
        }
    }

    private List<String> named(final String name) {
        return methods.keySet().stream().filter(key -> key.startsWith(name + "(")).toList();
    }

    private List<String> accessors(final String property) {
        return property.isEmpty() ? List.of() : Stream.concat(named("get" + capitalized(property)).stream(), named("is" + capitalized(property)).stream())
            .toList();
    }

    private List<String> setters(final String property) {
        return property.isEmpty() ? List.of() : named("set" + capitalized(property));
    }

    private static String capitalized(final String property) {
        return Character.toUpperCase(property.charAt(0)) + property.substring(1);
    }

    /** Returns the property that a getter name reads, or null when the name is not a getter name. */
    private static String property(final String method) {
        if (!GETTER.matcher(method + "()").matches()) {
            return null;
        }
        final String name = method.substring(method.startsWith("is") ? 2 : 3);
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private List<String> matching(final Pattern pattern) {
        return methods.keySet().stream().filter(key -> pattern.matcher(key).matches()).toList();
    }

    /** A running closure can call back into the class that declares it, so its body is followed too. */
    private void runClosureClass(final String closure) {
        if (!closureClasses.add(closure) || !closure.startsWith(owner + "$")) {
            return;
        }
        final byte[] bytes = classBytes.apply(closure.replace('/', '.'));
        if (bytes == null) {
            // Nothing shows what the closure calls, so it may call everything.
            methods.keySet().forEach(this::execute);
            List.copyOf(stored.keySet()).forEach(this::use);
            return;
        }
        final Set<String> names = new LinkedHashSet<>();
        final Set<String> values = new LinkedHashSet<>();
        final List<InitializerClosures> scans = new ArrayList<>();
        final ClassReader reader = new ClassReader(bytes);
        final Map<Integer, String> callSites = InitializerComparator.callSites(reader);
        closureHandlesSelf = false;
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                final ClosureBody body = new ClosureBody(name.startsWith("$createCallSiteArray"), names, values);
                final InitializerClosures scan = new InitializerClosures(body, closure, name + descriptor,
                    (access & Opcodes.ACC_STATIC) != 0, callSites);
                scans.add(scan);
                return scan;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (final String name : names) {
            executeAndUse(named(name));
            useProperty(name);
        }
        values.forEach(this::use);
        final boolean handlesSelf = closureHandlesSelf;
        // The receivers in a closure are not followed, so each one may be the class that declares it.
        for (final InitializerClosures scan : scans) {
            for (final InitializerCallSite site : scan.sites()) {
                if (!site.constructs()) {
                    if (handlesSelf) {
                        markSelf(site.arguments());
                    }
                    activate(site);
                    use(site.result());
                }
            }
        }
    }

    private static String after(final String value, final String prefix) {
        return value.substring(prefix.length());
    }

    /** Collects what a closure body refers to: names it calls dynamically, and members of the owner. */
    private final class ClosureBody extends MethodVisitor {
        private final boolean callSiteNames;
        private final Set<String> names;
        private final Set<String> values;
        private final Set<String> literals = new LinkedHashSet<>();

        private ClosureBody(final boolean callSiteNames, final Set<String> names, final Set<String> values) {
            super(Opcodes.ASM9);
            this.callSiteNames = callSiteNames;
            this.names = names;
            this.values = values;
        }

        @Override
        public void visitLdcInsn(final Object value) {
            if (value instanceof String literal) {
                (callSiteNames ? names : literals).add(literal);
            }
            closureHandlesSelf |= value instanceof Type type && type.getSort() == Type.OBJECT
                && type.getInternalName().equals(owner) || value instanceof String name && SELF_PROPERTIES.contains(name);
        }

        @Override
        public void visitFieldInsn(final int opcode, final String fieldOwner, final String name, final String descriptor) {
            if (fieldOwner.equals(owner) && (opcode == Opcodes.GETSTATIC || opcode == Opcodes.GETFIELD)) {
                values.add(InitializerClosures.FIELD + name);
            }
            // A captured variable may hold the instance.
            closureHandlesSelf |= descriptor.equals("Lgroovy/lang/Reference;");
        }

        @Override
        public void visitMethodInsn(final int opcode, final String methodOwner, final String name,
            final String descriptor, final boolean isInterface) {
            final String property = property(name);
            closureHandlesSelf |= property != null && SELF_PROPERTIES.contains(property);
            if (methodOwner.equals(owner)) {
                values.add(InitializerClosures.METHOD_BODY + name + descriptor);
            } else if (name.equals("<init>") && InitializerClosures.isGeneratedClass(methodOwner)) {
                values.add(InitializerClosures.CLOSURE_CLASS + methodOwner);
            } else if (methodOwner.equals("org/codehaus/groovy/runtime/ScriptBytecodeAdapter")
                && (name.startsWith("invoke") || name.startsWith("get"))) {
                names.addAll(literals);
            }
        }

        @Override
        public void visitInvokeDynamicInsn(final String name, final String descriptor, final Handle bootstrap,
            final Object... arguments) {
            if (arguments.length > 0 && arguments[0] instanceof String called) {
                names.add(called);
            }
            for (final Object argument : arguments) {
                if (argument instanceof Handle body && body.getOwner().equals(owner)) {
                    values.add(InitializerClosures.METHOD_BODY + body.getName() + body.getDesc());
                }
            }
        }
    }
}

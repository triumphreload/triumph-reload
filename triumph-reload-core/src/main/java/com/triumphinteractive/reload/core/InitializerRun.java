package com.triumphinteractive.reload.core;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
 *
 * <p>A closure is followed as a value too, because the method that gets it may run it with its receiver or
 * with another argument. Initializers of a trait call the implementing class, so the helper class of the
 * trait is included when the class calls it.</p>
 */
final class InitializerRun {
    private static final String ANY_FIELD = InitializerClosures.FIELD + "*";
    /** Prefix of the place of every argument and captured value of a closure class. */
    private static final String CLOSURE_VALUES = "values:";
    private static final Pattern GETTER = Pattern.compile("(get|is)[^a-z(][^(]*\\(\\).*");
    private static final Pattern SETTER = Pattern.compile("set[^a-z(][^(]*\\([^)]+\\).*");
    /** Inherited properties whose value is the class, the instance, or something that acts for it. */
    private static final Set<String> SELF_PROPERTIES = Set.of("class", "metaClass", "thisObject", "owner", "delegate");
    /** Methods that Groovy finds on every object for exact argument counts, so {@code methodMissing} never runs. */
    private static final Map<String, Set<Integer>> COMMON_METHOD_ARITIES = Map.ofEntries(
        Map.entry("toString", Set.of(0)),
        Map.entry("hashCode", Set.of(0)),
        Map.entry("equals", Set.of(1)),
        Map.entry("getClass", Set.of(0)),
        Map.entry("getMetaClass", Set.of(0)),
        Map.entry("asBoolean", Set.of(0)),
        Map.entry("isCase", Set.of(1)),
        Map.entry("is", Set.of(1)),
        Map.entry("print", Set.of(1)),
        Map.entry("println", Set.of(0, 1))
    );
    /** Methods that keep an argument in their receiver. */
    private static final Set<String> COLLECTING_METHODS = Set.of("leftShift", "add", "addAll", "addFirst", "addLast",
        "push", "offer", "put", "putAll", "putIfAbsent", "putAt", "set");

    private final String owner;
    private final Map<String, InitializerClosures> methods;
    private final Set<String> fields;
    private final boolean interceptable;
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
    private final Set<String> hooked = new HashSet<>();
    /** Closures that a place may hold, and the places of the values that code running them passes. */
    private final Map<String, Set<String>> held = new HashMap<>();
    private final Map<String, Set<String>> callers = new HashMap<>();
    /** Included classes, and what follows the keys of their methods. */
    private final Map<String, String> homes = new HashMap<>();
    private boolean closureHandlesSelf;

    /**
     * @param owner internal name of the class
     * @param methods its methods by name and descriptor
     * @param fields names of its fields
     * @param interceptable whether Groovy may send every call to {@code invokeMethod} first
     * @param classBytes class bytes by binary name, or null where unknown
     */
    InitializerRun(final String owner, final Map<String, InitializerClosures> methods, final Set<String> fields,
        final boolean interceptable, final Function<String, byte[]> classBytes) {
        this.owner = owner;
        this.methods = new TreeMap<>(methods);
        this.fields = fields;
        this.interceptable = interceptable;
        this.classBytes = classBytes;
        selves.add(InitializerClosures.SELF);
        homes.put(owner, "");
    }

    /** Returns name and descriptor of every method of the class itself that ran. */
    Set<String> executed() {
        return executed.stream().filter(key -> key.indexOf(InitializerClosures.HOME) < 0)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Returns the internal names of the generated closure classes that ran. */
    Set<String> closureClasses() {
        return closureClasses;
    }

    /** Runs one method. A name that this class only inherits cannot be followed. */
    void execute(final String key) {
        final int home = key.indexOf(InitializerClosures.HOME);
        if (home >= 0) {
            include(key.substring(home + 1));
        }
        final InitializerClosures method = methods.get(key);
        if (method == null || !executed.add(key)) {
            return;
        }
        final List<InitializerCallSite> sites = method.sites();
        sites.forEach(this::register);
        for (final InitializerClosures.Flow flow : method.flows()) {
            if (flow.target().equals(InitializerClosures.USED)) {
                use(flow.value());
            } else {
                store(flow.value(), flow.target());
            }
        }
        connectParameters(key, method.hasSelf());
        connectFlows(method, sites);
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

    /** Runs the initializers of another trait. */
    void initialize(final String helper) {
        include(helper);
        List.copyOf(methods.keySet()).stream().filter(key -> key.endsWith(InitializerClosures.HOME + helper)
            && (key.startsWith("$init$(") || key.startsWith("$static$init$("))).forEach(this::execute);
    }

    /** Adds the methods of a trait helper class, which work on an instance of this class. */
    private void include(final String helper) {
        final String home = InitializerClosures.HOME + helper;
        if (homes.putIfAbsent(helper, home) != null) {
            return;
        }
        final byte[] bytes = classBytes.apply(helper.replace('/', '.'));
        if (bytes == null) {
            executeEverything();
            return;
        }
        final ClassReader reader = new ClassReader(bytes);
        final Map<Integer, String> callSites = InitializerComparator.callSites(reader);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                if (InitializerComparator.managesCallSites(name)) {
                    return null;
                }
                final String key = name + descriptor + home;
                final InitializerClosures scan = new InitializerClosures(null, helper, key, access, callSites);
                methods.put(key, scan);
                return scan;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    /** Runs all code, because nothing shows what unknown code calls. */
    void executeEverything() {
        List.copyOf(methods.keySet()).forEach(this::execute);
        List.copyOf(stored.keySet()).forEach(this::use);
    }

    /** Makes the receiver of a call known, and what it may pass to the closures that it gets. */
    private void register(final InitializerCallSite site) {
        receivers.put(site.receiver(), site);
        if (site.own() && site.name() != null && !named(site.name()).isEmpty()) {
            // The method is followed itself, so it shows what it passes.
            return;
        }
        for (final String closure : List.of(site.receiver(), site.arguments())) {
            calledWith(closure, site.receiver());
            calledWith(closure, site.arguments());
        }
    }

    private void connectFlows(final InitializerClosures method, final List<InitializerCallSite> sites) {
        final Set<InitializerClosures.Flow> flows = method.selfFlows();
        flows.forEach(flow -> connect(flow.value(), flow.target()));
        method.callbacks().forEach(arguments -> calledWith(arguments, arguments));
        for (final InitializerCallSite site : sites) {
            if (!site.own() && (site.operation() == InitializerCallSite.Operation.WRITE
                || site.name() != null && COLLECTING_METHODS.contains(site.name()))) {
                // A collection holds its new element from now on, wherever it came from.
                flows.stream().filter(flow -> flow.target().equals(site.receiver()) && !selves.contains(flow.value()))
                    .forEach(flow -> connect(site.arguments(), flow.value()));
            }
        }
    }

    /** The first variable of an instance method is the instance. The others get the arguments. */
    private void connectParameters(final String key, final boolean hasSelf) {
        final String variable = InitializerClosures.LOCAL + key + "#";
        if (hasSelf) {
            markSelf(variable + 0);
        }
        final int variables = variables(key, hasSelf && !ofTraitHelper(key));
        for (int index = hasSelf ? 1 : 0; index < variables; index++) {
            connect(InitializerClosures.PARAMETER + key.substring(0, key.indexOf('(')), variable + index);
        }
    }

    private static int variables(final String key, final boolean instance) {
        int variables = instance ? 1 : 0;
        for (final Type argument : Type.getArgumentTypes(key.substring(key.indexOf('(')))) {
            variables += argument.getSize();
        }
        return variables;
    }

    /** Returns whether the first parameter of a method is the instance that it works on. */
    private boolean ofTraitHelper(final String key) {
        return key.indexOf(InitializerClosures.HOME) >= 0 || owner.endsWith(InitializerClosures.TRAIT_HELPER);
    }

    /** Returns the parameters that a caller by name passes. */
    private List<Type> parameters(final String key) {
        final List<Type> types = List.of(Type.getArgumentTypes(key.substring(key.indexOf('('))));
        return ofTraitHelper(key) && !types.isEmpty() ? types.subList(1, types.size()) : types;
    }

    private void store(final String value, final String target) {
        stored.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(value);
        if (used.contains(target) || used.contains(ANY_FIELD) && target.startsWith(InitializerClosures.FIELD)) {
            use(value);
        }
    }

    private void connect(final String value, final String target) {
        if (!selfFlows.computeIfAbsent(value, ignored -> new LinkedHashSet<>()).add(target)) {
            return;
        }
        if (selves.contains(value)) {
            markSelf(target);
        }
        if (parameterPlace(value) != null) {
            hold(value, target);
        }
        List.copyOf(held.getOrDefault(value, Set.of())).forEach(closure -> hold(closure, target));
    }

    /** Records that a place may hold a closure, and passes it on like {@link #markSelf} does for the class. */
    private void hold(final String closure, final String place) {
        if (!held.computeIfAbsent(place, ignored -> new LinkedHashSet<>()).add(closure)) {
            return;
        }
        List.copyOf(callers.getOrDefault(place, Set.of()))
            .forEach(argument -> connect(argument, parameterPlace(closure)));
        final InitializerCallSite site = receivers.get(place);
        if (site != null) {
            hold(closure, site.result());
        }
        if (place.startsWith(InitializerClosures.FIELD)) {
            hold(closure, ANY_FIELD);
        }
        List.copyOf(selfFlows.getOrDefault(place, Set.of())).forEach(target -> hold(closure, target));
    }

    /** Records that a closure in one place may run with the values of another place. */
    private void calledWith(final String place, final String argument) {
        if (callers.computeIfAbsent(place, ignored -> new LinkedHashSet<>()).add(argument)) {
            List.copyOf(held.getOrDefault(place, Set.of()))
                .forEach(closure -> connect(argument, parameterPlace(closure)));
        }
    }

    /** Returns the place that the arguments of a closure value reach, or null for any other value. */
    private static String parameterPlace(final String value) {
        if (value.startsWith(InitializerClosures.CLOSURE_CLASS)) {
            return CLOSURE_VALUES + after(value, InitializerClosures.CLOSURE_CLASS);
        }
        if (value.startsWith(InitializerClosures.METHOD_POINTER)) {
            return InitializerClosures.PARAMETER + after(value, InitializerClosures.METHOD_POINTER);
        }
        return value.startsWith(InitializerClosures.METHOD_BODY) ? InitializerClosures.PARAMETER
            + value.substring(InitializerClosures.METHOD_BODY.length(), value.indexOf('(')) : null;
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
        if (hooked.add(site.id())) {
            runHooks(site);
        }
        if (site.constructs() && site.namedArguments()) {
            write(site, null);
        }
        final boolean read = site.operation() == InitializerCallSite.Operation.READ;
        final boolean reads = read || InitializerCallSite.reflective(site.name()) == InitializerCallSite.Operation.READ;
        final String name = reads && !read ? site.argument() : site.name();
        // An unknown method may return the instance it is called on, but a getter of this class hardly ever does.
        // A collection that holds the instance may return it for an index, or for a name that the class doesn't have.
        final String property = reads ? name : name == null ? null : property(name);
        if (name == null || site.constructs()
            || property != null && (SELF_PROPERTIES.contains(property) || !readable(property))
            || property == null && mayReturnReceiver(name)) {
            markSelf(site.result());
        }
    }

    /** An operator method for a compound assignment changes its receiver, which is then the result. */
    private boolean mayReturnReceiver(final String name) {
        final int separator = name.indexOf(InitializerCallSite.OPERATOR_SEPARATOR);
        return separator < 0 ? named(name).isEmpty()
            : !named(name.substring(0, separator)).isEmpty() || named(name.substring(separator + 1)).isEmpty();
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

    /** Runs the methods that Groovy gives a call by name to instead of, or after not finding, the named member. */
    private void runHooks(final InitializerCallSite site) {
        final String name = site.name();
        if (site.constructs()) {
            if (site.namedArguments()) {
                runHooks(site, InitializerCallSite.Operation.WRITE, null);
            }
            return;
        }
        final InitializerCallSite.Operation reflective = site.operation() == InitializerCallSite.Operation.INVOKE
            ? InitializerCallSite.reflective(name) : null;
        if (reflective == null) {
            runHooks(site, site.operation(), name);
        } else {
            // Every object has this method, but the member that its argument names can be missing.
            if (interceptable) {
                runHook(site, "invokeMethod", 2);
            }
            runHooks(site, reflective, site.argument());
        }
    }

    private void runHooks(final InitializerCallSite site, final InitializerCallSite.Operation operation, final String name) {
        if (InitializerClosures.INDEX.equals(name)) {
            return;
        }
        switch (operation) {
            case READ -> {
                runHook(site, "getProperty", 1);
                if (name == null || !name.equals("class") && !name.equals("metaClass") && !readable(name)) {
                    runHook(site, "propertyMissing", 1);
                    runGenericAccessor(site, "get", 1);
                }
            }
            case WRITE -> {
                runHook(site, "setProperty", 2);
                if (name == null || !fields.contains(name)
                    && setters(name).stream().noneMatch(key -> parameters(key).size() == 1)) {
                    runHook(site, "propertyMissing", 2);
                    runGenericAccessor(site, "set", 2);
                }
            }
            case INVOKE -> {
                final int separator = name == null ? -1 : name.indexOf(InitializerCallSite.OPERATOR_SEPARATOR);
                final boolean found = name != null && (
                    COMMON_METHOD_ARITIES.getOrDefault(name, Set.of()).contains(site.argumentCount())
                    || resolves(name.substring(0, Math.max(separator, 0)), site.argumentCount())
                    || resolves(name.substring(separator + 1), site.argumentCount()));
                if (!found) {
                    runHook(site, "methodMissing", 2);
                }
                if (!found || interceptable) {
                    runHook(site, "invokeMethod", 2);
                }
            }
        }
    }

    /** Returns whether the class has a property. */
    private boolean readable(final String name) {
        return fields.contains(name) || accessors(name).stream().anyMatch(key -> parameters(key).isEmpty());
    }

    private void runHook(final InitializerCallSite site, final String hook, final int parameters) {
        named(hook).stream().filter(key -> parameters(key).size() == parameters).forEach(key -> run(site, key));
    }

    /** Groovy uses {@code get(String)} and {@code set(String, value)} for a property that is missing. */
    private void runGenericAccessor(final InitializerCallSite site, final String accessor, final int parameters) {
        named(accessor).stream().filter(key -> parameters(key).size() == parameters
            && parameters(key).getFirst().getDescriptor().equals("Ljava/lang/String;")).forEach(key -> run(site, key));
    }

    /** Runs a method with the arguments of a call, whose result is then that of the method. */
    private void run(final InitializerCallSite site, final String key) {
        connect(site.arguments(), InitializerClosures.PARAMETER + key.substring(0, key.indexOf('(')));
        connect(InitializerClosures.RETURN + key, site.result());
        store(InitializerClosures.METHOD_BODY + key, site.result());
        execute(key);
    }

    /** Returns whether a call certainly finds a method of this name, whatever the types of its arguments are. */
    private boolean resolves(final String name, final int argumentCount) {
        return named(name).stream().anyMatch(key -> {
            final List<Type> types = parameters(key);
            return types.size() == argumentCount && !methods.get(key).isPrivate()
                && types.stream().allMatch(type -> type.getDescriptor().equals("Ljava/lang/Object;"));
        });
    }

    /** A null name is unknown, so every method counts. */
    private void invoke(final InitializerCallSite site, final String name) {
        final int separator = name == null ? -1 : name.indexOf(InitializerCallSite.OPERATOR_SEPARATOR);
        if (separator >= 0) {
            final String assignment = name.substring(0, separator);
            invoke(site, assignment);
            // Groovy uses the plain operator only when the assignment operator doesn't accept the value.
            if (!resolves(assignment, 1)) {
                invoke(site, name.substring(separator + 1));
            }
            return;
        }
        if (site.operator() && "equals".equals(name)) {
            // Groovy compares two comparable values this way.
            invoke(site, "compareTo");
        }
        final List<String> targets = name == null ? List.copyOf(methods.keySet()) : named(name);
        for (final String key : targets) {
            run(site, key);
        }
        if (name == null) {
            calledWith(ANY_FIELD, site.arguments());
            use(ANY_FIELD);
        } else {
            calledWith(InitializerClosures.FIELD + name, site.arguments());
            accessors(name).forEach(key -> calledWith(InitializerClosures.RETURN + key, site.arguments()));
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
        final String declaring = homes.keySet().stream().filter(home -> closure.startsWith(home + "$"))
            .max(Comparator.comparingInt(String::length)).orElse(null);
        if (!closureClasses.add(closure) || declaring == null) {
            return;
        }
        final byte[] bytes = classBytes.apply(closure.replace('/', '.'));
        if (bytes == null) {
            executeEverything();
            return;
        }
        final Set<String> names = new LinkedHashSet<>();
        final Set<String> values = new LinkedHashSet<>();
        final Map<String, InitializerClosures> scans = new LinkedHashMap<>();
        final ClassReader reader = new ClassReader(bytes);
        final Map<Integer, String> callSites = InitializerComparator.callSites(reader);
        closureHandlesSelf = false;
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                if (name.equals("$getStaticMetaClass")) {
                    // Every closure has this method, and its class is that of the closure itself.
                    return null;
                }
                final ClosureBody body = new ClosureBody(
                    declaring, name.startsWith("$createCallSiteArray"), names, values);
                final String key = name + descriptor + InitializerClosures.HOME + closure;
                final InitializerClosures scan = new InitializerClosures(body, closure, key, access, callSites)
                    .declaredBy(declaring, homes.get(declaring));
                scans.put(key, scan);
                return scan;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (final String name : names) {
            executeAndUse(named(name));
            useProperty(name);
        }
        values.forEach(this::use);
        // Any value in the closure may be the class when it reads the class itself or gets it as an argument.
        final String closureValues = CLOSURE_VALUES + closure;
        if (closureHandlesSelf) {
            markSelf(closureValues);
        }
        scans.forEach((key, scan) -> {
            if (!key.startsWith("<")) {
                followClosureMethod(key, scan, closureValues);
            }
        });
    }

    private void followClosureMethod(final String key, final InitializerClosures scan, final String closureValues) {
        final List<InitializerCallSite> sites = scan.sites();
        sites.forEach(this::register);
        // A name that the closure doesn't have itself belongs to the class that declares it.
        final String variable = InitializerClosures.LOCAL + key + "#";
        markSelf(variable + 0);
        for (int index = 1; index < variables(key, true); index++) {
            connect(closureValues, variable + index);
        }
        connectFlows(scan, sites);
        for (final InitializerCallSite site : sites) {
            if (site.constructs()) {
                continue;
            }
            connect(closureValues, site.arguments());
            connect(closureValues, site.receiver());
            if (!site.operator()) {
                // Not every receiver in a closure can be followed, so each one may be the class that declares it.
                activate(site);
                use(site.result());
            }
        }
    }

    private static String after(final String value, final String prefix) {
        return value.substring(prefix.length());
    }

    /** Collects what a closure body refers to: names it calls dynamically, and members of the owner. */
    private final class ClosureBody extends MethodVisitor {
        private final String declaring;
        private final boolean callSiteNames;
        private final Set<String> names;
        private final Set<String> values;
        private final Set<String> literals = new LinkedHashSet<>();

        private ClosureBody(final String declaring, final boolean callSiteNames, final Set<String> names,
            final Set<String> values) {
            super(Opcodes.ASM9);
            this.declaring = declaring;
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
                && (type.getInternalName().equals(owner) || type.getInternalName().equals(declaring))
                || value instanceof String name && SELF_PROPERTIES.contains(name);
        }

        @Override
        public void visitFieldInsn(final int opcode, final String fieldOwner, final String name, final String descriptor) {
            if (fieldOwner.equals(declaring) && (opcode == Opcodes.GETSTATIC || opcode == Opcodes.GETFIELD)) {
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
            if (methodOwner.equals(declaring)) {
                values.add(InitializerClosures.METHOD_BODY + name + descriptor + homes.get(declaring));
            } else if (declaring.equals(methodOwner + InitializerClosures.TRAIT_HELPER)) {
                // The trait interface declares the method, and the implementing class has it.
                names.add(name);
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
            // A property write is not a call. Like a compound assignment, it is followed as a call site.
            if (arguments.length > 0 && arguments[0] instanceof String called && !name.equals("setProperty")) {
                names.add(called);
            }
            for (final Object argument : arguments) {
                if (argument instanceof Handle body && body.getOwner().equals(declaring)) {
                    values.add(InitializerClosures.METHOD_BODY + body.getName() + body.getDesc() + homes.get(declaring));
                }
            }
        }
    }
}

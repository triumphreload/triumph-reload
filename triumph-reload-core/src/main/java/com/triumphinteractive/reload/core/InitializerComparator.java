package com.triumphinteractive.reload.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Detects changed class initializer and constructor code.
 *
 * <p>The JVM never reruns {@code <clinit>} or {@code <init>} after redefining a class, so a static
 * field initializer, an instance field initializer, a constructor body, or the declaration order of
 * enum constants stays at its old value even though the redefinition itself succeeds.</p>
 *
 * <p>Line numbers, local variable tables, stack frames, constant pool layout, and member order are
 * ignored. Classic Groovy call sites are compared by the name they dispatch to, because the compiler
 * numbers them across the whole class and an unrelated method body edit can renumber them.</p>
 *
 * <p>Groovy moves some initializer work out of those two methods, so three more places count:</p>
 * <ul>
 *   <li>{@code __$swapInit} holds every decimal, long, and other boxed literal of the class, including
 *   literals used in method bodies. Only {@code <clinit>} calls it, so an edited literal stays stale
 *   wherever it is used. Unused constants are ignored.</li>
 *   <li>{@code $init$} and {@code $static$init$} of a trait helper initialize trait fields.</li>
 *   <li>A closure or lambda that an initializer runs, directly or after reading it back from a field or
 *   variable, rather than only stores for later.</li>
 * </ul>
 *
 * <p>A method of the same class that an initializer calls, directly or through other such methods,
 * counts as initializer code too. So does a property accessor that it uses. Dynamic Groovy calls are
 * matched by name when their receiver may be the class or an instance of it. That includes operators,
 * and the hooks that Groovy calls for a property or method, such as {@code propertyMissing}.</p>
 *
 * <p>The initializer of a trait runs in the constructor of an implementing class and can call its methods, so
 * it is followed from there. If the helper class of the trait is unknown, all methods count.</p>
 */
public final class InitializerComparator {
    private static final String CREATE_CALL_SITES = "$createCallSiteArray";
    private static final String GET_CALL_SITES = "$getCallSiteArray";
    private static final String CREATE_CONSTANTS = "__$swapInit";
    private static final String CONSTANT_PREFIX = "$const$";

    private InitializerComparator() {
    }

    /**
     * Returns whether any class initializer or constructor code differs.
     *
     * @param previous complete class bytes before the change
     * @param current complete class bytes after the change
     * @return whether redefinition alone would leave initializer results stale
     */
    public static boolean changed(final byte[] previous, final byte[] current) {
        return !read(Objects.requireNonNull(previous, "previous"), name -> null).initializers()
            .equals(read(Objects.requireNonNull(current, "current"), name -> null).initializers());
    }

    /**
     * Returns whether redefining a modified class would leave initializer results stale, including a
     * generated closure class whose body its enclosing class runs while it initializes.
     *
     * @param change modified class with both versions of its bytes
     * @param classBytes current bytes by binary class name, or null where unknown
     * @return whether the change needs a new class or instance to take effect
     */
    public static boolean changed(final FileChange change, final Function<String, byte[]> classBytes) {
        final ClassCode previous = read(change.previousBytes(), classBytes);
        final ClassCode current = read(change.currentBytes(), classBytes);
        return !previous.initializers().equals(current.initializers())
            || InitializerClosures.isGeneratedClass(current.name())
                && !previous.everything().equals(current.everything())
                && runByInitializer(current.name(), classBytes);
    }

    /**
     * Compares everything an initializer could run in this class: its initializers and, for a class
     * generated from a closure or lambda, its whole body.
     *
     * @param previous complete class bytes before the change
     * @param previousClasses other class bytes before the change by binary class name, or null where unknown
     * @param current complete class bytes after the change
     * @param currentClasses other class bytes after the change by binary class name, or null where unknown
     * @return whether the class could produce another initializer result
     */
    public static boolean possiblyChanged(
        final byte[] previous,
        final Function<String, byte[]> previousClasses,
        final byte[] current,
        final Function<String, byte[]> currentClasses
    ) {
        final ClassCode before = read(previous, previousClasses);
        final ClassCode after = read(current, currentClasses);
        return !before.initializers().equals(after.initializers())
            || InitializerClosures.isGeneratedClass(after.name()) && !before.everything().equals(after.everything());
    }

    private static boolean runByInitializer(final String closure, final Function<String, byte[]> classBytes) {
        boolean ownerFound = false;
        for (int end = closure.indexOf('$', 1); end > 0; end = closure.indexOf('$', end + 1)) {
            final String owner = closure.substring(0, end);
            final byte[] bytes = classBytes.apply(owner.replace('/', '.'));
            if (bytes == null) {
                continue;
            }
            ownerFound |= !InitializerClosures.isGeneratedClass(owner);
            for (final String invoked : read(bytes, classBytes).invoked()) {
                // A closure nested in one that runs now may run with it.
                if (closure.equals(invoked) || closure.startsWith(invoked + "$")) {
                    return true;
                }
            }
        }
        // Without the enclosing class nothing shows how the closure is used.
        return !ownerFound;
    }

    /** Normalized code of one class. {@code invoked} names closure classes run by its initializers. */
    private record ClassCode(String name, Map<String, List<String>> initializers,
        Map<String, List<String>> everything, Set<String> invoked) {
    }

    private static ClassCode read(final byte[] bytes, final Function<String, byte[]> classBytes) {
        final ClassReader reader = new ClassReader(bytes);
        final String owner = reader.getClassName();
        final Map<Integer, String> callSites = callSites(reader);
        final Map<String, List<String>> methods = new TreeMap<>();
        final Map<String, InitializerClosures> closures = new TreeMap<>();
        final Map<String, List<String>> constants = new TreeMap<>();
        final Set<String> usedConstants = new HashSet<>();
        final Set<String> starts = new HashSet<>();
        final Set<String> fields = new HashSet<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(final int access, final String name, final String descriptor,
                final String signature, final Object value) {
                fields.add(name);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                if (managesCallSites(name)) {
                    return null;
                }
                final List<String> code = new ArrayList<>();
                if (name.equals(CREATE_CONSTANTS)) {
                    return new Instructions(code, callSites, constants, null);
                }
                final String key = name + descriptor;
                methods.put(key, code);
                if (initializes(owner, name)) {
                    starts.add(key);
                }
                final InitializerClosures scan = new InitializerClosures(
                    new Instructions(code, callSites, null, usedConstants), owner, key, access, callSites);
                closures.put(key, scan);
                return scan;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        constants.keySet().retainAll(usedConstants);

        final Map<String, List<String>> initializers = new TreeMap<>(constants);
        final InitializerRun run = new InitializerRun(owner, closures, fields, interceptable(reader), classBytes);
        starts.forEach(run::execute);
        final SuperTraits superTraits = superTraits(owner, classBytes);
        if (superTraits.incomplete()) {
            run.executeEverything();
        } else {
            superTraits.helpers().forEach(run::initialize);
        }
        run.executed().forEach(key -> initializers.put(key, methods.get(key)));
        methods.putAll(constants);
        return new ClassCode(owner, initializers, methods, run.closureClasses());
    }

    private record SuperTraits(Set<String> helpers, boolean incomplete) {
    }

    /** Returns the helper classes of the traits that a trait extends, whose initializers can call its methods. */
    private static SuperTraits superTraits(final String owner, final Function<String, byte[]> classBytes) {
        final Set<String> helpers = new LinkedHashSet<>();
        if (!owner.endsWith(InitializerClosures.TRAIT_HELPER)) {
            // The constructor of a class calls the initializers of all its traits itself.
            return new SuperTraits(helpers, false);
        }
        final Set<String> visited = new HashSet<>();
        final Deque<String> pending = new ArrayDeque<>();
        final String startingTrait = owner.substring(0, owner.length() - InitializerClosures.TRAIT_HELPER.length());
        visited.add(startingTrait);
        pending.add(startingTrait);
        while (!pending.isEmpty()) {
            final byte[] trait = classBytes.apply(pending.remove().replace('/', '.'));
            if (trait == null) {
                return new SuperTraits(helpers, true);
            }
            for (final String parent : new ClassReader(trait).getInterfaces()) {
                if (!visited.add(parent) || isBuiltinInterface(parent)) {
                    continue;
                }
                final String helper = parent + InitializerClosures.TRAIT_HELPER;
                if (classBytes.apply(helper.replace('/', '.')) != null) {
                    helpers.add(helper);
                }
                pending.add(parent);
            }
        }
        return new SuperTraits(helpers, false);
    }

    private static boolean isBuiltinInterface(final String internalName) {
        return internalName.equals("groovy/lang/GroovyObject")
            || internalName.startsWith("java/")
            || internalName.startsWith("javax/")
            || internalName.startsWith("jakarta/");
    }

    /** An unknown supertype may be {@code GroovyInterceptable}. */
    private static boolean interceptable(final ClassReader reader) {
        return !"java/lang/Object".equals(reader.getSuperName())
            || !Set.of("groovy/lang/GroovyObject").containsAll(List.of(reader.getInterfaces()))
            || reader.getClassName().endsWith(InitializerClosures.TRAIT_HELPER);
    }

    /** Matches the generated methods that set up classic Groovy call sites. */
    static boolean managesCallSites(final String method) {
        return method.startsWith(CREATE_CALL_SITES) || method.equals(GET_CALL_SITES);
    }

    /** Returns the names of the classic Groovy call sites of a class by index. */
    static Map<Integer, String> callSites(final ClassReader reader) {
        final Map<Integer, String> callSites = new TreeMap<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions) {
                return name.startsWith(CREATE_CALL_SITES) ? new CallSiteNames(callSites) : null;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return callSites;
    }

    private static boolean initializes(final String owner, final String method) {
        return method.equals("<clinit>") || method.equals("<init>")
            || owner.endsWith(InitializerClosures.TRAIT_HELPER) && (method.equals("$init$") || method.equals("$static$init$"));
    }

    private static Integer smallConstant(final int opcode) {
        return opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5 ? opcode - Opcodes.ICONST_0 : null;
    }

    /** Collects the {@code names[index] = "method"} assignments of a classic Groovy call site table. */
    private static final class CallSiteNames extends MethodVisitor {
        private final Map<Integer, String> names;
        private Integer index;

        CallSiteNames(final Map<Integer, String> names) {
            super(Opcodes.ASM9);
            this.names = names;
        }

        @Override
        public void visitInsn(final int opcode) {
            index = smallConstant(opcode);
        }

        @Override
        public void visitIntInsn(final int opcode, final int operand) {
            index = opcode == Opcodes.NEWARRAY ? null : operand;
        }

        @Override
        public void visitLdcInsn(final Object value) {
            if (value instanceof Integer number) {
                index = number;
            } else if (value instanceof String name && index != null) {
                names.put(index, name);
                index = null;
            }
        }
    }

    /** Records instructions as text, with labels numbered in order of appearance. */
    private static final class Instructions extends MethodVisitor {
        private final List<String> code;
        private final Map<Integer, String> callSites;
        private final Map<Label, Integer> labels = new IdentityHashMap<>();
        private Integer constant;
        private int callSiteVariable = -1;
        private boolean callSitesOnStack;
        private String callSiteCall;
        private final Map<String, List<String>> assignedConstants;
        private final Set<String> readConstants;
        private int constantStart;

        Instructions(final List<String> code, final Map<Integer, String> callSites,
            final Map<String, List<String>> assignedConstants, final Set<String> readConstants) {
            super(Opcodes.ASM9);
            this.code = code;
            this.callSites = callSites;
            this.assignedConstants = assignedConstants;
            this.readConstants = readConstants;
        }

        private void add(final Object... parts) {
            final StringBuilder text = new StringBuilder();
            for (final Object part : parts) {
                final String value = String.valueOf(part);
                text.append(value.length()).append(':').append(value);
            }
            code.add(text.toString());
            constant = null;
            callSitesOnStack = false;
        }

        private void addInteger(final int value) {
            add("int", value);
            constant = value;
        }

        private int label(final Label label) {
            return labels.computeIfAbsent(label, ignored -> labels.size());
        }

        @Override
        public void visitInsn(final int opcode) {
            final Integer small = smallConstant(opcode);
            if (small != null) {
                addInteger(small);
                return;
            }
            if (opcode == Opcodes.AALOAD && constant != null && loadsCallSites()) {
                final String name = callSites.get(constant);
                if (name != null) {
                    code.removeLast();
                    add("callsite", name);
                }
            }
            add(opcode);
        }

        private boolean loadsCallSites() {
            // Constructors keep the table in a local variable. Class initializers index the call result.
            final String table = code.size() > 1 ? code.get(code.size() - 2) : "";
            return table.equals(callSiteCall)
                || callSiteVariable >= 0 && table.equals(variable(Opcodes.ALOAD, callSiteVariable));
        }

        private static String variable(final int opcode, final int index) {
            final String text = opcode + "," + index;
            return text.length() + ":" + text;
        }

        @Override
        public void visitVarInsn(final int opcode, final int variable) {
            final boolean storesCallSites = opcode == Opcodes.ASTORE && callSitesOnStack;
            if (opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE && variable == callSiteVariable) {
                callSiteVariable = -1;
            }
            if (storesCallSites) {
                callSiteVariable = variable;
            }
            add(opcode + "," + variable);
        }

        @Override
        public void visitIntInsn(final int opcode, final int operand) {
            if (opcode == Opcodes.NEWARRAY) {
                add(opcode, operand);
            } else {
                addInteger(operand);
            }
        }

        @Override
        public void visitLdcInsn(final Object value) {
            if (value instanceof Integer number) {
                addInteger(number);
            } else {
                add("ldc", describe(value));
            }
        }

        @Override
        public void visitTypeInsn(final int opcode, final String type) {
            add(opcode, type);
        }

        @Override
        public void visitFieldInsn(final int opcode, final String owner, final String name, final String descriptor) {
            add(opcode, owner, name, descriptor);
            if (name.startsWith(CONSTANT_PREFIX)) {
                if (opcode == Opcodes.GETSTATIC && readConstants != null) {
                    readConstants.add(name);
                } else if (opcode == Opcodes.PUTSTATIC && assignedConstants != null) {
                    assignedConstants.put(name, List.copyOf(code.subList(constantStart, code.size())));
                }
            }
            constantStart = code.size();
        }

        @Override
        public void visitMethodInsn(final int opcode, final String owner, final String name,
            final String descriptor, final boolean isInterface) {
            add(opcode, owner, name, descriptor, isInterface);
            callSitesOnStack = opcode == Opcodes.INVOKESTATIC && name.equals(GET_CALL_SITES);
            if (callSitesOnStack) {
                callSiteCall = code.getLast();
            }
        }

        @Override
        public void visitInvokeDynamicInsn(final String name, final String descriptor, final Handle bootstrap,
            final Object... arguments) {
            final List<String> described = new ArrayList<>();
            for (final Object argument : arguments) {
                described.add(describe(argument));
            }
            add("indy", name, descriptor, bootstrap, described);
        }

        @Override
        public void visitJumpInsn(final int opcode, final Label target) {
            add(opcode, "L" + label(target));
        }

        @Override
        public void visitLabel(final Label label) {
            add("label", label(label));
        }

        @Override
        public void visitIincInsn(final int variable, final int increment) {
            add(Opcodes.IINC, variable, increment);
        }

        @Override
        public void visitTableSwitchInsn(final int minimum, final int maximum, final Label fallback,
            final Label... targets) {
            add("table", minimum, maximum, label(fallback), labels(targets));
        }

        @Override
        public void visitLookupSwitchInsn(final Label fallback, final int[] keys, final Label[] targets) {
            add("lookup", label(fallback), java.util.Arrays.toString(keys), labels(targets));
        }

        @Override
        public void visitMultiANewArrayInsn(final String descriptor, final int dimensions) {
            add("multianewarray", descriptor, dimensions);
        }

        @Override
        public void visitTryCatchBlock(final Label start, final Label end, final Label handler, final String type) {
            add("try", label(start), label(end), label(handler), type);
        }

        private List<Integer> labels(final Label[] targets) {
            final List<Integer> numbers = new ArrayList<>();
            for (final Label target : targets) {
                numbers.add(label(target));
            }
            return numbers;
        }

        private static String describe(final Object value) {
            if (value instanceof Float number) {
                return "float:" + Float.floatToRawIntBits(number);
            }
            if (value instanceof Double number) {
                return "double:" + Double.doubleToRawLongBits(number);
            }
            if (value instanceof ConstantDynamic dynamic) {
                final List<String> arguments = new ArrayList<>();
                for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                    arguments.add(describe(dynamic.getBootstrapMethodArgument(index)));
                }
                return "condy:" + dynamic.getName() + dynamic.getDescriptor() + dynamic.getBootstrapMethod() + arguments;
            }
            return (value instanceof Type ? "type" : value.getClass().getSimpleName()) + ":" + value;
        }
    }
}

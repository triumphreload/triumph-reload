package com.triumphinteractive.reload.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Records what one method body calls, and where the closures and lambdas it handles go.
 *
 * <p>A closure whose value goes straight into a field, a local variable, or a collection literal runs
 * later and picks up a redefined body, unless something reads that place again and uses the value. Any
 * other use, including passing the closure to an unknown method, may run it right away, so it counts as
 * used. {@link InitializerComparator} connects the places across methods.</p>
 *
 * <p>Dynamic Groovy calls name their target only by a string. Each one becomes an
 * {@link InitializerCallSite}, and {@link SelfReferences} finds out which values reach its receiver.</p>
 *
 * <p>Trait helpers rebind a closure to the implementing object and store it through a generated setter.
 * Those two calls are recognized by name, in both of Groovy's call styles.</p>
 */
final class InitializerClosures extends MethodVisitor {
    private static final Pattern GENERATED = Pattern.compile(".*_(closure|lambda)\\d+");
    private static final Set<String> COLLECTION_FACTORIES = Set.of("of", "ofEntries", "entry", "asList");
    private static final Set<String> GROOVY_WRAPPERS = Set.of(
        "createMap", "createList", "castToType", "asType", "createPojoWrapper", "createGroovyObjectWrapper");

    /** Prefixes of a value or place. A place can hold values that other places held before. */
    static final String CLOSURE_CLASS = "class:";
    static final String METHOD_BODY = "method:";
    static final String METHOD_POINTER = "pointer:";
    static final String FIELD = "field:";
    static final String RETURN = "return:";
    static final String CALL = "call:";
    /** Every argument that a method of this name gets. */
    static final String PARAMETER = "parameter:";
    static final String LOCAL = "local:";
    /** The class itself, or an instance of it. */
    static final String SELF = "self";
    /** Destination of a value that may run right away. */
    static final String USED = "used";
    private static final String TRAIT_HELPER = "$Trait$Helper";
    private static final String GROOVY_RUNTIME = "org/codehaus/groovy/runtime/";
    private static final String ADAPTER = GROOVY_RUNTIME + "ScriptBytecodeAdapter";
    /** Stands for a list index, which names no member. */
    private static final String INDEX = "";

    enum Kind { OTHER, UNKNOWN, END, LABEL, JUMP, GOTO, DUPLICATE, SWAP, STORE, ARRAY_STORE, DISCARD, WRAP }

    /**
     * One instruction with its stack effect in slots.
     *
     * @param opcode set for casts and for instructions that only rearrange the stack, otherwise -1
     * @param value value or place that the instruction leaves on top, or null
     * @param target place where it stores the top value, or null
     * @param call details of a method call, or null
     * @param keepsArguments whether the value on top afterwards may hold or be a value that it takes
     */
    record Step(Kind kind, int opcode, int pops, int pushes, Label label, String value, String target, Call call,
        boolean keepsArguments) {
    }

    /**
     * One method call. Slots count from the top of the stack, and a missing one is -1.
     *
     * @param site the call when it is made by name, or null
     * @param receiver slot of the receiver
     * @param name slot of the member name
     * @param argument slot of the first argument
     * @param arguments place that gets the arguments, or null
     */
    record Call(InitializerCallSite site, int receiver, int name, int argument, String arguments) {
    }

    /** A value and one destination, which is a place or {@link #USED}. */
    record Flow(String value, String target) {
    }

    /** A tracked value during the walk: its slots from the top, and whether an array literal holds it. */
    private record Position(int index, int above, boolean inArray) {
    }

    private final String owner;
    /** The trait of a trait helper class, or the owner itself. */
    private final String trait;
    private final String method;
    private final boolean hasSelf;
    private final List<Step> steps = new ArrayList<>();
    private final Set<String> calls = new LinkedHashSet<>();
    private final Set<String> literals = new LinkedHashSet<>();
    private final Map<Integer, String> callSites;
    /** Names of the loaded classic call sites. Calls nest, so the last loaded one is called next. */
    private final Deque<String> openCallSites = new ArrayDeque<>();
    /** Constant names by the index of the instruction that loads them. */
    private final Map<Integer, String> texts = new HashMap<>();
    private int lastMap = -1;
    private Integer constant;
    private String text = "";
    private String traitSetter;

    /**
     * @param next visitor that gets the same instructions, or null
     * @param owner internal name of the class
     * @param method name and descriptor of the method
     * @param isStatic whether the method is static
     * @param callSites names of the classic Groovy call sites by index
     */
    InitializerClosures(final MethodVisitor next, final String owner, final String method, final boolean isStatic,
        final Map<Integer, String> callSites) {
        super(Opcodes.ASM9, next);
        this.owner = owner;
        this.method = method;
        this.callSites = callSites;
        trait = owner.endsWith(TRAIT_HELPER)
            ? owner.substring(0, owner.length() - TRAIT_HELPER.length()) : owner;
        // A trait helper gets the implementing object as its first argument.
        hasSelf = !isStatic || !trait.equals(owner);
    }

    /** Returns whether the first local variable is the class or an instance of it. */
    boolean hasSelf() {
        return hasSelf;
    }

    /** Matches the class names that Groovy generates for closures and lambdas. */
    static boolean isGeneratedClass(final String internalName) {
        return GENERATED.matcher(internalName).matches();
    }

    /**
     * Returns what this method calls in its own class: {@link #RETURN} with name and descriptor, or
     * {@link #CALL} with a name only.
     */
    Set<String> calls() {
        return calls;
    }

    /** Returns every call by name, whatever its receiver is. */
    List<InitializerCallSite> sites() {
        final Map<List<Integer>, String> constants = new SelfReferences(steps).constants(texts);
        final List<InitializerCallSite> sites = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) {
            final Call call = steps.get(index).call();
            if (call != null && call.site() != null) {
                sites.add(call.site().withConstants(constants.get(List.of(index, call.name())),
                    constants.get(List.of(index, call.argument()))));
            }
        }
        return sites;
    }

    /** Returns every place that each value reaches, for finding the class and its instances. */
    Set<Flow> selfFlows() {
        return new SelfReferences(steps).flows();
    }

    /** Returns every destination of every value that could hold a closure. */
    Set<Flow> flows() {
        final Set<Flow> flows = new LinkedHashSet<>();
        for (int index = 0; index < steps.size(); index++) {
            if (steps.get(index).value() != null) {
                follow(index + 1, steps.get(index).value(), flows);
            }
        }
        return flows;
    }

    private void follow(final int start, final String value, final Set<Flow> flows) {
        final Set<Position> visited = new HashSet<>();
        final Deque<Position> pending = new ArrayDeque<>();
        pending.add(new Position(start, 0, false));
        while (!pending.isEmpty()) {
            final Position position = pending.remove();
            if (!visited.add(position)) {
                continue;
            }
            if (position.index() >= steps.size()) {
                flows.add(new Flow(value, USED));
                continue;
            }
            final Step step = steps.get(position.index());
            final int next = position.index() + 1;
            // Stack slots above the value, or above the array or wrapper that now holds it.
            final int above = position.above();
            if (step.kind() == Kind.UNKNOWN || step.kind() == Kind.END) {
                flows.add(new Flow(value, USED));
            } else if (step.kind() == Kind.GOTO) {
                pending.add(new Position(target(step.label()), above, position.inArray()));
            } else if (step.kind() == Kind.SWAP && above < 2) {
                pending.add(new Position(next, 1 - above, position.inArray()));
            } else if (step.kind() == Kind.DUPLICATE && above == 0) {
                pending.add(new Position(next, 1, position.inArray()));
                if (!position.inArray()) {
                    // An array literal duplicates its reference only to store the next element.
                    pending.add(new Position(next, 0, false));
                }
            } else if (step.pops() <= above) {
                final int remaining = above + step.pushes() - step.pops();
                pending.add(new Position(next, remaining, position.inArray()));
                if (step.kind() == Kind.JUMP) {
                    pending.add(new Position(target(step.label()), remaining, position.inArray()));
                }
            } else if (step.kind() == Kind.STORE && above == 0) {
                if (step.target() != null) {
                    flows.add(new Flow(value, step.target()));
                }
            } else if (step.kind() == Kind.WRAP || step.kind() == Kind.ARRAY_STORE) {
                // The array literal, or the wrapper, is now on top and holds the closure.
                pending.add(new Position(next, 0, step.kind() == Kind.ARRAY_STORE));
            } else if (step.kind() != Kind.DISCARD) {
                flows.add(new Flow(value, USED));
            }
        }
    }

    private int target(final Label label) {
        for (int index = 0; index < steps.size(); index++) {
            if (steps.get(index).kind() == Kind.LABEL && steps.get(index).label() == label) {
                return index;
            }
        }
        return steps.size();
    }

    private void add(final Kind kind, final int pops, final int pushes) {
        addValue(kind, pops, pushes, null);
    }

    private void addValue(final Kind kind, final int pops, final int pushes, final String value) {
        steps.add(new Step(kind, -1, pops, pushes, null, value, null, null, false));
    }

    private void addStore(final int pops, final String target) {
        steps.add(new Step(Kind.STORE, -1, pops, 0, null, null, target, null, false));
    }

    private void addOpcode(final Kind kind, final int opcode, final int pops, final int pushes) {
        steps.add(new Step(kind, opcode, pops, pushes, null, null, null, null, false));
    }

    /** Adds an instruction whose result may hold or be a value that it takes. */
    private void addKeeping(final Kind kind, final int opcode, final int pops, final int pushes) {
        steps.add(new Step(kind, opcode, pops, pushes, null, null, null, null, true));
    }

    /** Adds a call by name. A null name means that the name is in a stack slot. */
    private void addSite(final InitializerCallSite site, final int pops, final int pushes, final int receiverSlot,
        final int nameSlot, final int argumentSlot) {
        steps.add(new Step(Kind.OTHER, -1, pops, pushes, null, pushes == 0 ? null : site.result(), null,
            new Call(site, receiverSlot, nameSlot, argumentSlot, site.arguments()), false));
    }

    private String nextSite() {
        return owner + "." + method + "#" + steps.size();
    }

    @Override
    public void visitInsn(final int opcode) {
        super.visitInsn(opcode);
        if (opcode == Opcodes.AALOAD && constant != null && callSites.containsKey(constant)) {
            openCallSites.push(callSites.get(constant));
        }
        constant = opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5 ? opcode - Opcodes.ICONST_0 : null;
        switch (opcode) {
            case Opcodes.NOP -> add(Kind.OTHER, 0, 0);
            case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 -> add(Kind.OTHER, 0, 2);
            case Opcodes.POP -> add(Kind.DISCARD, 1, 0);
            case Opcodes.DUP -> addOpcode(Kind.DUPLICATE, opcode, 1, 2);
            case Opcodes.SWAP -> addOpcode(Kind.SWAP, opcode, 2, 2);
            case Opcodes.AALOAD -> addKeeping(Kind.OTHER, -1, 2, 1);
            case Opcodes.AASTORE -> add(Kind.ARRAY_STORE, 3, 0);
            case Opcodes.ARETURN -> addStore(1, RETURN + method);
            case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.RETURN, Opcodes.ATHROW ->
                add(Kind.END, 0, 0);
            default -> {
                if (opcode <= Opcodes.FCONST_2) {
                    add(Kind.OTHER, 0, 1);
                } else {
                    final int effect = stackEffect(opcode);
                    addOpcode(Kind.UNKNOWN, opcode, effect / 10, effect % 10);
                }
            }
        }
    }

    /** Returns ten times the popped slots plus the pushed slots of an instruction without operands. */
    private static int stackEffect(final int opcode) {
        return switch (opcode) {
            case Opcodes.IALOAD, Opcodes.FALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD,
                Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
                Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM,
                Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR,
                Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.L2I, Opcodes.L2F, Opcodes.D2I, Opcodes.D2F -> 21;
            case Opcodes.LALOAD, Opcodes.DALOAD, Opcodes.LNEG, Opcodes.DNEG, Opcodes.L2D, Opcodes.D2L -> 22;
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
                Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM,
                Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR -> 42;
            case Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> 32;
            case Opcodes.LCMP, Opcodes.DCMPL, Opcodes.DCMPG -> 41;
            case Opcodes.IASTORE, Opcodes.FASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> 30;
            case Opcodes.LASTORE, Opcodes.DASTORE -> 40;
            case Opcodes.I2L, Opcodes.I2D, Opcodes.F2L, Opcodes.F2D -> 12;
            case Opcodes.POP2 -> 20;
            case Opcodes.DUP_X1 -> 23;
            case Opcodes.DUP_X2 -> 34;
            case Opcodes.DUP2 -> 24;
            case Opcodes.DUP2_X1 -> 35;
            case Opcodes.DUP2_X2 -> 46;
            case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> 10;
            // INEG, FNEG, ARRAYLENGTH, and conversions between types of one slot.
            default -> 11;
        };
    }

    @Override
    public void visitIntInsn(final int opcode, final int operand) {
        super.visitIntInsn(opcode, operand);
        constant = opcode == Opcodes.NEWARRAY ? null : operand;
        add(Kind.OTHER, opcode == Opcodes.NEWARRAY ? 1 : 0, 1);
    }

    @Override
    public void visitLdcInsn(final Object value) {
        super.visitLdcInsn(value);
        constant = value instanceof Integer number ? number : null;
        if (value instanceof String literal) {
            text = literal;
            texts.put(steps.size(), literal);
            literals.add(literal);
            if (literal.endsWith("$set")) {
                traitSetter = literal;
            }
        }
        final boolean self = value instanceof Type type && type.getSort() == Type.OBJECT
            && (type.getInternalName().equals(owner) || type.getInternalName().equals(trait));
        addValue(Kind.OTHER, 0, value instanceof Long || value instanceof Double ? 2 : 1, self ? SELF : null);
    }

    @Override
    public void visitVarInsn(final int opcode, final int variable) {
        super.visitVarInsn(opcode, variable);
        if (opcode == Opcodes.ALOAD) {
            addValue(Kind.OTHER, 0, 1, LOCAL + method + "#" + variable);
            return;
        }
        if (opcode == Opcodes.ASTORE) {
            addStore(1, LOCAL + method + "#" + variable);
            return;
        }
        final int size = switch (opcode) {
            case Opcodes.LLOAD, Opcodes.DLOAD, Opcodes.LSTORE, Opcodes.DSTORE -> 2;
            default -> 1;
        };
        final boolean load = opcode < Opcodes.ISTORE;
        add(Kind.OTHER, load ? 0 : size, load ? size : 0);
    }

    @Override
    public void visitTypeInsn(final int opcode, final String type) {
        super.visitTypeInsn(opcode, type);
        if (opcode == Opcodes.CHECKCAST) {
            addKeeping(Kind.WRAP, opcode, 1, 1);
        } else {
            add(Kind.OTHER, opcode == Opcodes.NEW ? 0 : 1, 1);
        }
    }

    @Override
    public void visitFieldInsn(final int opcode, final String fieldOwner, final String name, final String descriptor) {
        super.visitFieldInsn(opcode, fieldOwner, name, descriptor);
        final int size = Type.getType(descriptor).getSize();
        final String place = fieldOwner.equals(owner) ? FIELD + name : null;
        // A primitive cannot hold a closure.
        final String value = descriptor.length() > 1 ? place : null;
        switch (opcode) {
            case Opcodes.GETSTATIC -> addValue(Kind.OTHER, 0, size, value);
            case Opcodes.GETFIELD -> addValue(Kind.OTHER, 1, size, value);
            case Opcodes.PUTSTATIC -> addStore(size, place);
            default -> addStore(size + 1, place);
        }
    }

    @Override
    public void visitMethodInsn(final int opcode, final String methodOwner, final String name,
        final String descriptor, final boolean isInterface) {
        super.visitMethodInsn(opcode, methodOwner, name, descriptor, isInterface);
        final int sizes = Type.getArgumentsAndReturnSizes(descriptor);
        final int pops = (sizes >> 2) - (opcode == Opcodes.INVOKESTATIC ? 1 : 0);
        final int pushes = sizes & 3;
        if (methodOwner.equals("org/codehaus/groovy/runtime/callsite/CallSite")) {
            final String called = openCallSites.isEmpty() ? "" : openCallSites.pop();
            final boolean own = name.equals("callCurrent") || name.equals("callStatic");
            final Type[] types = Type.getArgumentTypes(descriptor);
            // The call site itself is below the receiver.
            final int receiver = pops - 2;
            dynamicCall(new InitializerCallSite(nextSite(), name.contains("GetProperty")
                ? InitializerCallSite.Operation.READ : InitializerCallSite.Operation.INVOKE, called, null, own, own,
                lastMap >= 0 && lastMap == steps.size() - 1), pops, pushes, receiver,
                types.length > 1 && types[1].getSort() == Type.OBJECT ? receiver - 1 : -1);
            return;
        }
        final boolean adapter = methodOwner.equals(ADAPTER);
        if (adapter && name.equals("getMethodPointer")) {
            addValue(Kind.OTHER, pops, pushes, METHOD_POINTER + text);
            return;
        }
        if (adapter && (name.startsWith("invokeMethod") || name.startsWith("invokeStaticMethod")
            || name.startsWith("get") && name.contains("Property"))) {
            // These take the name as an argument, which is one of the literals loaded before.
            literals.forEach(literal -> calls.add(CALL + literal));
        }
        if (methodOwner.endsWith("FieldHelper") && name.endsWith("$set")) {
            addStore(pops, traitField(name));
            return;
        }
        if (methodOwner.endsWith("FieldHelper") && name.endsWith("$get")) {
            addValue(Kind.OTHER, pops, pushes, traitField(name));
            return;
        }
        // Statically compiled trait helpers pass the method name as a literal.
        if (name.equals("invokeMethodN") && text.equals("rehydrate")
            || name.equals("invokeStaticMethod") && traitSetter != null && owner.endsWith(TRAIT_HELPER)) {
            dynamicCall(new InitializerCallSite(nextSite(), InitializerCallSite.Operation.INVOKE,
                name.equals("invokeMethodN") ? text : name, null, false, false, false), pops, pushes, -1, -1);
            return;
        }
        if (namedCall(opcode, methodOwner, name, descriptor, pops, pushes)) {
            return;
        }
        final boolean returnsObject = Type.getReturnType(descriptor).getSort() >= Type.ARRAY;
        // The first argument of a trait helper method is the receiver.
        final boolean ownCall = methodOwner.equals(owner) || methodOwner.equals(trait);
        final int receiver = opcode != Opcodes.INVOKESTATIC || ownCall && owner.endsWith(TRAIT_HELPER) ? pops - 1 : -1;
        String value = null;
        boolean keepsArguments = returnsObject;
        String arguments = null;
        if (name.equals("<init>")) {
            final boolean closure = isGeneratedClass(methodOwner);
            value = closure && methodOwner.startsWith(owner + "$") ? CLOSURE_CLASS + methodOwner
                : methodOwner.equals(owner) ? SELF : null;
            // The new object is on top now. A closure body is followed on its own.
            keepsArguments = !closure;
            arguments = methodOwner.equals(owner) ? PARAMETER + name : null;
        } else if (methodOwner.equals("groovy/lang/Reference")) {
            // Groovy keeps a variable that a closure captures in a reference.
            final String captured = LOCAL + method + "#captured";
            value = returnsObject ? captured : null;
            arguments = returnsObject ? null : captured;
        } else if (methodOwner.equals(owner)) {
            calls.add(RETURN + name + descriptor);
            value = pushes == 0 ? null : RETURN + name + descriptor;
            arguments = PARAMETER + name;
        } else if (methodOwner.equals(trait)) {
            // The trait interface declares the method, and its helper class holds the body.
            calls.add(CALL + name);
            value = pushes == 0 ? null : CALL + name;
            arguments = PARAMETER + name;
        }
        if (adapter && name.equals("createMap")) {
            lastMap = steps.size();
        }
        if (methodOwner.equals("java/lang/Integer") && name.equals("valueOf") && descriptor.startsWith("(I)")) {
            texts.put(steps.size(), INDEX);
        }
        final boolean wrapper = adapter ? GROOVY_WRAPPERS.contains(name)
            : opcode == Opcodes.INVOKESTATIC && methodOwner.startsWith("java/util/") && COLLECTION_FACTORIES.contains(name);
        steps.add(new Step(wrapper ? Kind.WRAP : Kind.OTHER, -1, pops, pushes, null, value, null,
            ownCall || name.equals("<init>") || arguments != null ? new Call(null, receiver, -1, -1, arguments) : null,
            keepsArguments));
    }

    /**
     * Adds a call to a Groovy runtime method that takes the name of the real target as an argument.
     *
     * <p>Dynamic property writes, attribute reads, and names built from a string use the script bytecode
     * adapter. Statically compiled code calls {@code GroovyObject} or the default Groovy methods.</p>
     *
     * @return whether the method is such a method
     */
    private boolean namedCall(final int opcode, final String methodOwner, final String name, final String descriptor,
        final int pops, final int pushes) {
        final boolean isStatic = opcode == Opcodes.INVOKESTATIC;
        final Type[] types = Type.getArgumentTypes(descriptor);
        final int[] slots = new int[types.length];
        for (int index = types.length - 2; index >= 0; index--) {
            slots[index] = slots[index + 1] + types[index + 1].getSize();
        }
        if (isStatic && (methodOwner.equals(ADAPTER) || methodOwner.equals(GROOVY_RUNTIME + "InvokerHelper"))) {
            final InitializerCallSite.Operation operation = name.startsWith("invoke") ? InitializerCallSite.Operation.INVOKE
                : name.startsWith("get") ? InitializerCallSite.Operation.READ
                : name.startsWith("set") ? InitializerCallSite.Operation.WRITE : null;
            for (int index = 1; operation != null && index < types.length; index++) {
                if (types[index].getDescriptor().equals("Ljava/lang/String;")) {
                    addSite(new InitializerCallSite(nextSite(), operation, null, null, false, false, false),
                        pops, pushes, slots[index - 1], slots[index], -1);
                    return true;
                }
            }
            return false;
        }
        final int argument = isStatic ? 1 : 0;
        if (InitializerCallSite.reflective(name) == null || types.length <= argument
            || isStatic && !methodOwner.startsWith(GROOVY_RUNTIME)) {
            return false;
        }
        final boolean own = methodOwner.equals(owner);
        addSite(new InitializerCallSite(nextSite(), InitializerCallSite.Operation.INVOKE, name,
            types[argument].getSort() < Type.ARRAY ? INDEX : null, own, own, false),
            pops, pushes, isStatic ? slots[0] : pops - 1, -1, slots[argument]);
        return true;
    }

    private void dynamicCall(final InitializerCallSite site, final int pops, final int pushes, final int receiverSlot,
        final int argumentSlot) {
        final String name = site.name();
        if (owner.endsWith(TRAIT_HELPER)) {
            if (name.equals("rehydrate")) {
                add(Kind.WRAP, pops, pushes);
                return;
            }
            if (name.endsWith("$set") || name.equals("invokeStaticMethod") && traitSetter != null) {
                // The setter call leaves its result on the stack, and the compiler discards it.
                addStore(pops, traitField(name.endsWith("$set") ? name : traitSetter));
                addValue(Kind.OTHER, 0, pushes, null);
                traitSetter = null;
                return;
            }
        }
        if (name.endsWith("$get")) {
            addValue(Kind.OTHER, pops, pushes, traitField(name));
            return;
        }
        addSite(site, pops, pushes, receiverSlot, -1, argumentSlot);
    }

    /** Trait accessors are named {@code pkg_Trait__field$set}. */
    private static String traitField(final String accessor) {
        final String name = accessor.substring(0, accessor.lastIndexOf('$'));
        final int separator = name.lastIndexOf("__");
        return FIELD + (separator < 0 ? name : name.substring(separator + 2));
    }

    @Override
    public void visitInvokeDynamicInsn(final String name, final String descriptor, final Handle bootstrap,
        final Object... arguments) {
        super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
        final int sizes = Type.getArgumentsAndReturnSizes(descriptor);
        final int pops = (sizes >> 2) - 1;
        final int pushes = sizes & 3;
        final boolean lambda = bootstrap.getOwner().equals("java/lang/invoke/LambdaMetafactory");
        if (lambda && arguments.length > 1 && arguments[1] instanceof Handle body) {
            addValue(Kind.WRAP, pops, pushes, body.getOwner().equals(owner) ? METHOD_BODY + body.getName() + body.getDesc()
                : isGeneratedClass(body.getOwner()) ? CLOSURE_CLASS + body.getOwner() : null);
        } else if (lambda || name.equals("cast")) {
            // Groovy names its type conversion call site "cast".
            if (lambda) {
                add(Kind.WRAP, pops, pushes);
            } else {
                addKeeping(Kind.WRAP, Opcodes.CHECKCAST, pops, pushes);
            }
        } else if (bootstrap.getOwner().startsWith("org/codehaus/groovy/")
            && arguments.length > 0 && arguments[0] instanceof String called) {
            // Groovy passes the method or property name as first argument.
            final Type[] types = Type.getArgumentTypes(descriptor);
            final String type = types.length > 0 ? types[0].getDescriptor() : "";
            final boolean instance = type.equals("L" + owner + ";") || type.equals("L" + trait + ";");
            // Any class may be this one, and a field helper is the trait instance itself.
            final boolean own = instance || type.equals("Ljava/lang/Class;")
                || type.startsWith("L" + trait + "$Trait$") && type.endsWith("FieldHelper;");
            final int receiver = types.length > 0 ? pops - types[0].getSize() : -1;
            dynamicCall(new InitializerCallSite(nextSite(), name.equals("getProperty")
                ? InitializerCallSite.Operation.READ : InitializerCallSite.Operation.INVOKE, called,
                types.length > 1 && types[1].getSort() < Type.ARRAY ? INDEX : null, own, instance,
                types.length == 2 && types[1].getDescriptor().equals("Ljava/util/Map;")), pops, pushes,
                receiver, types.length > 1 ? receiver - types[1].getSize() : -1);
        } else {
            add(Kind.OTHER, pops, pushes);
        }
    }

    @Override
    public void visitJumpInsn(final int opcode, final Label label) {
        super.visitJumpInsn(opcode, label);
        final boolean single = opcode <= Opcodes.IFLE || opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL;
        steps.add(new Step(opcode == Opcodes.GOTO ? Kind.GOTO : opcode == Opcodes.JSR ? Kind.UNKNOWN : Kind.JUMP,
            -1, single ? 1 : 2, 0, label, null, null, null, false));
    }

    @Override
    public void visitLabel(final Label label) {
        super.visitLabel(label);
        steps.add(new Step(Kind.LABEL, -1, 0, 0, label, null, null, null, false));
    }

    @Override
    public void visitIincInsn(final int variable, final int increment) {
        super.visitIincInsn(variable, increment);
        add(Kind.OTHER, 0, 0);
    }

    @Override
    public void visitTableSwitchInsn(final int minimum, final int maximum, final Label fallback,
        final Label... labels) {
        super.visitTableSwitchInsn(minimum, maximum, fallback, labels);
        add(Kind.UNKNOWN, 1, 0);
    }

    @Override
    public void visitLookupSwitchInsn(final Label fallback, final int[] keys, final Label[] labels) {
        super.visitLookupSwitchInsn(fallback, keys, labels);
        add(Kind.UNKNOWN, 1, 0);
    }

    @Override
    public void visitMultiANewArrayInsn(final String descriptor, final int dimensions) {
        super.visitMultiANewArrayInsn(descriptor, dimensions);
        add(Kind.OTHER, dimensions, 1);
    }
}

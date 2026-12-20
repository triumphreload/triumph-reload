package com.triumphinteractive.reload.grails;

import com.triumphinteractive.reload.agent.ClassBytesCache;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** A single literal size limit in a plain Validateable command's existing constraints closure. */
record GrailsCommandConstraints(Class<?> closure, Class<?> root, Method clear) {
    static GrailsCommandConstraints detect(final Path source, final Class<?> closure,
        final byte[] previous, final byte[] candidate) {
        if (!source.getFileName().toString().endsWith("Command.groovy")
            || !source.toAbsolutePath().normalize().toString().replace('\\', '/').contains("/grails-app/controllers/")
            || !closure.getName().contains("$__clinit__closure")
            || !closure.getSuperclass().getName().equals("groovy.lang.Closure")) {
            return null;
        }
        final Class<?> root = closure.getEnclosingClass();
        if (root == null || root.getSuperclass() != Object.class || root.getClassLoader() != closure.getClassLoader()
            || !source.getFileName().toString().equals(root.getSimpleName() + ".groovy")
            || !closure.getName().startsWith(root.getName() + "$__clinit__closure")
            || Arrays.stream(root.getInterfaces()).noneMatch(t -> t.getName().equals("grails.validation.Validateable"))
            || Arrays.stream(root.getInterfaces()).anyMatch(t -> !java.util.Set.of("groovy.lang.GroovyObject",
                "grails.validation.Validateable", "grails.validation.Validateable$Trait$FieldHelper").contains(t.getName()))) {
            return null;
        }
        if (Arrays.stream(root.getDeclaredMethods()).anyMatch(m -> !m.isSynthetic()
                && Arrays.stream(m.getDeclaredAnnotations()).noneMatch(a ->
                    a.annotationType().getName().equals("groovy.transform.Generated")))
            || Arrays.stream(root.getDeclaredFields()).anyMatch(field -> Modifier.isStatic(field.getModifiers())
                && !field.isSynthetic() && !isAllowedStaticField(root, closure, field))) {
            return null;
        }
        try {
            final Method clear = root.getDeclaredMethod("clearConstraintsMapCache");
            if (!Modifier.isStatic(clear.getModifiers()) || clear.getReturnType() != void.class
                || Arrays.stream(clear.getDeclaredAnnotations()).noneMatch(a ->
                    a.annotationType().getName().equals("org.codehaus.groovy.transform.trait.Traits$TraitBridge"))) {
                return null;
            }
            final var before = shape(root, closure, previous);
            final var after = shape(root, closure, candidate);
            return before != null && after != null && before.limit != after.limit
                && Arrays.equals(before.bytes, after.bytes) ? new GrailsCommandConstraints(closure, root, clear) : null;
        } catch (ReflectiveOperationException unsupported) {
            return null;
        }
    }

    // Subclasses cache inherited constraints separately. Require real servlet use of both
    // validate() and this closure, and veto any startup or non-request consumer.
    boolean eligible(final boolean requireHit) {
        return GrailsRequestExecution.commandUse(root, closure, requireHit)
            && InstrumentationHolder.get().map(agent -> Arrays.stream(agent.getAllLoadedClasses())
                .noneMatch(type -> type != root && root.isAssignableFrom(type))).orElse(false);
    }

    boolean refresh(final GrailsRefreshSequencer.ChangedArtefact artefact) {
        if (artefact.loadedClass() != root || artefact.type() != GrailsArtefactType.OTHER
            || artefact.newlyCreated() || artefact.structural()) {
            return false;
        }
        try {
            final Field field = root.getDeclaredField("constraints");
            return Modifier.isStatic(field.getModifiers()) && field.trySetAccessible()
                && closure.isInstance(field.get(null)) && clearCache();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    boolean clearCache() {
        try {
            clear.invoke(null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private record Shape(int limit, byte[] bytes) { }

    // Recognize Groovy's single property(sizeKey: integer) map call (either invokedynamic or classic
    // call-site bytecode). Reject any additional instruction, helper, branch or validator.
    // Re-emit the entire class with only that integer normalized.
    private static Shape shape(final Class<?> root, final Class<?> closure, final byte[] bytes)
        throws NoSuchFieldException {
        final ClassReader reader = new ClassReader(bytes);
        if (!reader.getClassName().equals(Type.getInternalName(closure))) {
            return null;
        }
        final ClassNode node = new ClassNode();
        reader.accept(node, 0);
        final MethodNode body = node.methods.stream().filter(m -> m.name.equals("doCall")
            && m.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")).findFirst().orElse(null);
        if (body == null || (body.access & Opcodes.ACC_STATIC) != 0 || !body.tryCatchBlocks.isEmpty()) {
            return null;
        }
        final var code = Arrays.stream(body.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        final AbstractInsnNode value = matchIndyConstraintValue(root, node, code);
        final AbstractInsnNode matchedValue = value != null
            ? value : matchClassicConstraintValue(root, reader, node, code);
        if (matchedValue == null) {
            return null;
        }
        final int limit = switch (matchedValue) {
            case InsnNode n when n.getOpcode() >= Opcodes.ICONST_0 && n.getOpcode() <= Opcodes.ICONST_5 ->
                n.getOpcode() - Opcodes.ICONST_0;
            case IntInsnNode n when n.getOpcode() == Opcodes.BIPUSH || n.getOpcode() == Opcodes.SIPUSH -> n.operand;
            case LdcInsnNode n when n.cst instanceof Integer number -> number;
            default -> -1;
        };
        if (limit < 0) {
            return null;
        }
        body.instructions.set(matchedValue, new InsnNode(Opcodes.ICONST_0));
        final ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return new Shape(limit, writer.toByteArray());
    }

    private static AbstractInsnNode matchIndyConstraintValue(final Class<?> root, final ClassNode node,
        final java.util.List<AbstractInsnNode> code) throws NoSuchFieldException {
        final int[] pattern = {Opcodes.ALOAD, Opcodes.ICONST_2, Opcodes.ANEWARRAY, Opcodes.DUP, Opcodes.ICONST_0,
            Opcodes.LDC, Opcodes.AASTORE, Opcodes.DUP, Opcodes.ICONST_1, -1, Opcodes.INVOKESTATIC,
            Opcodes.AASTORE, Opcodes.INVOKESTATIC, Opcodes.INVOKEDYNAMIC, Opcodes.ARETURN};
        if (code.size() != pattern.length) {
            return null;
        }
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i] >= 0 && code.get(i).getOpcode() != pattern[i]) {
                return null;
            }
        }
        if (!(code.get(0) instanceof VarInsnNode self && self.var == 0)
            || !(code.get(2) instanceof TypeInsnNode arrayType && "java/lang/Object".equals(arrayType.desc))) {
            return null;
        }
        final Object key = ((LdcInsnNode) code.get(5)).cst;
        if (!("maxSize".equals(key) || "minSize".equals(key))
            || !calls(code.get(10), "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
            || !calls(code.get(12), "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "createMap",
                "([Ljava/lang/Object;)Ljava/util/Map;", false)) {
            return null;
        }
        if (!(code.get(13) instanceof InvokeDynamicInsnNode indy)
            || !"invoke".equals(indy.name)
            || !("(L" + node.name + ";Ljava/util/Map;)Ljava/lang/Object;").equals(indy.desc)) {
            return null;
        }
        final Handle bsm = indy.bsm;
        if (bsm == null || bsm.getTag() != Opcodes.H_INVOKESTATIC || bsm.isInterface()
            || !"org/codehaus/groovy/vmplugin/v8/IndyInterface".equals(bsm.getOwner())
            || !"bootstrap".equals(bsm.getName())
            || !"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;I)Ljava/lang/invoke/CallSite;"
                .equals(bsm.getDesc())
            || indy.bsmArgs == null || indy.bsmArgs.length != 2
            || !(indy.bsmArgs[0] instanceof String propertyName)
            || !(indy.bsmArgs[1] instanceof Integer flags) || flags != 2) {
            return null;
        }
        if (Modifier.isStatic(root.getDeclaredField(propertyName).getModifiers())) {
            return null;
        }
        return code.get(9);
    }

    private static AbstractInsnNode matchClassicConstraintValue(final Class<?> root, final ClassReader reader,
        final ClassNode node, final java.util.List<AbstractInsnNode> code) throws NoSuchFieldException {
        final Map<Integer, String> sites = GrailsRequestExecution.callSiteNames(reader);
        if (sites.size() != 1 || !sites.containsKey(0)
            || Modifier.isStatic(root.getDeclaredField(sites.get(0)).getModifiers())) {
            return null;
        }
        final int[] pattern = {Opcodes.NOP, Opcodes.INVOKESTATIC, Opcodes.ASTORE, Opcodes.ALOAD, -1,
            Opcodes.AALOAD, Opcodes.ALOAD, Opcodes.ICONST_2, Opcodes.ANEWARRAY, Opcodes.DUP, Opcodes.ICONST_0,
            Opcodes.LDC, Opcodes.AASTORE, Opcodes.DUP, Opcodes.ICONST_1, -1, Opcodes.INVOKESTATIC,
            Opcodes.AASTORE, Opcodes.INVOKESTATIC, Opcodes.INVOKEINTERFACE, Opcodes.ARETURN};
        if (code.size() != pattern.length) {
            return null;
        }
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i] >= 0 && code.get(i).getOpcode() != pattern[i]) {
                return null;
            }
        }
        final AbstractInsnNode siteIdxInsn = code.get(4);
        final boolean zeroSiteIndex = siteIdxInsn.getOpcode() == Opcodes.ICONST_0
            || (siteIdxInsn instanceof LdcInsnNode siteIdx && Integer.valueOf(0).equals(siteIdx.cst));
        if (!(code.get(2) instanceof VarInsnNode csStore) || csStore.var < 1
            || !(code.get(3) instanceof VarInsnNode csLoad) || csLoad.var != csStore.var
            || !zeroSiteIndex
            || !(code.get(6) instanceof VarInsnNode self) || self.var != 0
            || !(code.get(8) instanceof TypeInsnNode arrayType) || !"java/lang/Object".equals(arrayType.desc)) {
            return null;
        }
        final Object key = ((LdcInsnNode) code.get(11)).cst;
        if (!("maxSize".equals(key) || "minSize".equals(key))
            || !calls(code.get(1), node.name, "$getCallSiteArray",
                "()[Lorg/codehaus/groovy/runtime/callsite/CallSite;", false)
            || !calls(code.get(16), "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
            || !calls(code.get(18), "org/codehaus/groovy/runtime/ScriptBytecodeAdapter", "createMap",
                "([Ljava/lang/Object;)Ljava/util/Map;", false)
            || !calls(code.get(19), "org/codehaus/groovy/runtime/callsite/CallSite", "callCurrent",
                "(Lgroovy/lang/GroovyObject;Ljava/lang/Object;)Ljava/lang/Object;", true)) {
            return null;
        }
        return code.get(15);
    }

    private static boolean isAllowedStaticField(final Class<?> root, final Class<?> closure, final Field field) {
        final String name = field.getName();
        if (name.equals("constraints") || name.equals("grails_validation_Validateable__constraintsMapInternal")) {
            return true;
        }
        if (!name.equals("$defaultDatabindingWhiteList") && !name.equals("$legacyDatabindingWhiteList")) {
            return false;
        }
        return hasGeneratedDatabindingWhitelists(root, closure);
    }

    // Grails 8.1+ DatabindingWhiteListASTTransformation injects both public static final List
    // whitelist fields and records @GeneratedDatabindingWhiteList(value, denyByDefault, explicitlyBindable)
    // on the command class. Verify exact field shapes, annotation agreement (including @BindAllowed),
    // and exact <clinit> bytecode provenance (without executing <clinit>) so any user-authored or
    // computed whitelist field fails closed.
    private static boolean hasGeneratedDatabindingWhitelists(final Class<?> root, final Class<?> closure) {
        final Field defaultList;
        final Field legacyList;
        try {
            defaultList = root.getDeclaredField("$defaultDatabindingWhiteList");
            legacyList = root.getDeclaredField("$legacyDatabindingWhiteList");
        } catch (NoSuchFieldException missing) {
            return false;
        }
        if (!isGeneratedWhitelistFieldShape(defaultList) || !isGeneratedWhitelistFieldShape(legacyList)) {
            return false;
        }
        final java.lang.annotation.Annotation marker = Arrays.stream(root.getDeclaredAnnotations())
            .filter(a -> a.annotationType().getName().equals("org.grails.web.databinding.GeneratedDatabindingWhiteList"))
            .findFirst()
            .orElse(null);
        if (marker == null) {
            return false;
        }
        try {
            final Class<?> markerType = marker.annotationType();
            final String[] legacyValues = (String[]) markerType.getMethod("value").invoke(marker);
            final String[] denyByDefault = (String[]) markerType.getMethod("denyByDefault").invoke(marker);
            final String[] explicitlyBindable = (String[]) markerType.getMethod("explicitlyBindable").invoke(marker);
            final var declaredFields = Arrays.stream(root.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()
                    && !f.getName().equals("metaClass")
                    && !f.getName().startsWith("grails_validation_Validateable__"))
                .toList();
            final var expectedProperties = declaredFields.stream()
                .map(Field::getName)
                .collect(java.util.stream.Collectors.toSet());
            final boolean classBindAllowed = hasBindAllowed(root.getDeclaredAnnotations());
            final var expectedDenyByDefault = declaredFields.stream()
                .filter(f -> classBindAllowed || hasBindAllowed(f.getDeclaredAnnotations()))
                .map(Field::getName)
                .collect(java.util.stream.Collectors.toSet());
            final var legacySet = java.util.Set.of(legacyValues);
            final var denySet = java.util.Set.of(denyByDefault);
            if (expectedProperties.isEmpty()
                || explicitlyBindable.length != 0
                || legacyValues.length != legacySet.size()
                || denyByDefault.length != denySet.size()
                || !legacySet.equals(expectedProperties)
                || !denySet.equals(expectedDenyByDefault)) {
                return false;
            }
            final byte[] rootBytes = ClassBytesCache.agentCache()
                .get(root.getClassLoader(), root.getName())
                .orElse(null);
            return rootBytes != null
                && verifyGeneratedWhitelistClinit(rootBytes, root, closure, denySet, legacySet);
        } catch (ReflectiveOperationException | RuntimeException unsupported) {
            return false;
        }
    }

    private static boolean hasBindAllowed(final java.lang.annotation.Annotation[] annotations) {
        return Arrays.stream(annotations).anyMatch(a ->
            a.annotationType().getName().equals("grails.web.databinding.BindAllowed"));
    }

    private static boolean isGeneratedWhitelistFieldShape(final Field field) {
        return field.getModifiers() == (Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL)
            && field.getType() == java.util.List.class
            && field.getDeclaredAnnotations().length == 0;
    }

    // Verify <clinit> consists strictly of:
    //   1) constraints = new <closure>(root, root)
    //   2) $defaultDatabindingWhiteList = ScriptBytecodeAdapter.createList(new Object[]{...}) [no LineNumberNode]
    //   3) $legacyDatabindingWhiteList  = ScriptBytecodeAdapter.createList(new Object[]{...}) [no LineNumberNode]
    //   4) Validateable$Trait$Helper.$static$init$(root)
    //   5) return
    private static boolean verifyGeneratedWhitelistClinit(final byte[] rootBytes, final Class<?> root,
        final Class<?> closure, final java.util.Set<String> denySet, final java.util.Set<String> legacySet) {
        final ClassNode node = new ClassNode();
        new ClassReader(rootBytes).accept(node, 0);
        final String rootInternal = Type.getInternalName(root);
        final String closureInternal = Type.getInternalName(closure);
        if (!rootInternal.equals(node.name)) {
            return false;
        }
        // Grails AST weaving appends $defaultDatabindingWhiteList then $legacyDatabindingWhiteList
        // after the Validateable trait fields, whereas user-authored declarations precede trait fields
        // even when debug line-number metadata is stripped.
        int lastTraitField = -1;
        int defaultField = -1;
        int legacyField = -1;
        for (int i = 0; i < node.fields.size(); i++) {
            final String fieldName = node.fields.get(i).name;
            if (fieldName.startsWith("grails_validation_Validateable__")) {
                lastTraitField = i;
            } else if (fieldName.equals("$defaultDatabindingWhiteList")) {
                defaultField = i;
            } else if (fieldName.equals("$legacyDatabindingWhiteList")) {
                legacyField = i;
            }
        }
        if (lastTraitField < 0 || defaultField <= lastTraitField || legacyField != defaultField + 1) {
            return false;
        }
        final MethodNode clinit = node.methods.stream()
            .filter(m -> m.name.equals("<clinit>") && m.desc.equals("()V"))
            .findFirst()
            .orElse(null);
        if (clinit == null || !clinit.tryCatchBlocks.isEmpty()) {
            return false;
        }
        final var instructions = clinit.instructions.toArray();
        final var code = Arrays.stream(instructions).filter(i -> i.getOpcode() >= 0).toList();
        int idx = 0;
        // 1) new <closure>; dup; ldc <root>; ldc <root>; invokespecial <closure>.<init>; putstatic constraints
        if (code.size() < 9
            || !(code.get(idx) instanceof TypeInsnNode newInsn && newInsn.getOpcode() == Opcodes.NEW
                && newInsn.desc.equals(closureInternal))
            || code.get(idx + 1).getOpcode() != Opcodes.DUP
            || !isClassLdc(code.get(idx + 2), rootInternal)
            || !isClassLdc(code.get(idx + 3), rootInternal)
            || !(code.get(idx + 4) instanceof MethodInsnNode init && init.getOpcode() == Opcodes.INVOKESPECIAL
                && init.owner.equals(closureInternal) && init.name.equals("<init>")
                && init.desc.equals("(Ljava/lang/Object;Ljava/lang/Object;)V"))
            || !(code.get(idx + 5) instanceof FieldInsnNode putConstraints
                && putConstraints.getOpcode() == Opcodes.PUTSTATIC
                && putConstraints.owner.equals(rootInternal) && putConstraints.name.equals("constraints")
                && putConstraints.desc.equals("Ljava/lang/Object;"))) {
            return false;
        }
        final AbstractInsnNode constraintsPut = code.get(idx + 5);
        idx += 6;
        // 2) $defaultDatabindingWhiteList literal list
        final var defaultResult = matchConstantStringList(code, idx, rootInternal, "$defaultDatabindingWhiteList");
        if (defaultResult == null || !matchesWhitelistNames(defaultResult.entries(), denySet, true)) {
            return false;
        }
        idx = defaultResult.nextIndex();
        // 3) $legacyDatabindingWhiteList literal list
        final var legacyResult = matchConstantStringList(code, idx, rootInternal, "$legacyDatabindingWhiteList");
        if (legacyResult == null || !matchesWhitelistNames(legacyResult.entries(), legacySet, false)) {
            return false;
        }
        final AbstractInsnNode legacyPut = code.get(legacyResult.nextIndex() - 1);
        idx = legacyResult.nextIndex();
        // 4) Validateable$Trait$Helper.$static$init$(root); return
        if (idx + 3 != code.size()
            || !isClassLdc(code.get(idx), rootInternal)
            || !(code.get(idx + 1) instanceof MethodInsnNode traitInit
                && traitInit.getOpcode() == Opcodes.INVOKESTATIC
                && traitInit.owner.equals("grails/validation/Validateable$Trait$Helper")
                && traitInit.name.equals("$static$init$")
                && traitInit.desc.equals("(Ljava/lang/Class;)V"))
            || code.get(idx + 2).getOpcode() != Opcodes.RETURN) {
            return false;
        }
        // Reject any source LineNumberNode inside the whitelist initializers: Grails AST addField uses line -1,
        // whereas user-authored Groovy fields emit a LineNumberNode before their initializer.
        boolean inWhitelists = false;
        for (final AbstractInsnNode insn : instructions) {
            if (insn == constraintsPut) {
                inWhitelists = true;
                continue;
            }
            if (inWhitelists && insn instanceof LineNumberNode) {
                return false;
            }
            if (insn == legacyPut) {
                break;
            }
        }
        return true;
    }

    private record ParsedList(java.util.List<String> entries, int nextIndex) { }

    private static ParsedList matchConstantStringList(final java.util.List<AbstractInsnNode> code,
        final int start, final String owner, final String fieldName) {
        if (start + 4 > code.size()) {
            return null;
        }
        final int size = intConstant(code.get(start));
        if (size < 0
            || !(code.get(start + 1) instanceof TypeInsnNode anew && anew.getOpcode() == Opcodes.ANEWARRAY
                && anew.desc.equals("java/lang/Object"))) {
            return null;
        }
        int idx = start + 2;
        final var entries = new java.util.ArrayList<String>(size);
        for (int i = 0; i < size; i++) {
            if (idx + 4 > code.size()
                || code.get(idx).getOpcode() != Opcodes.DUP
                || intConstant(code.get(idx + 1)) != i
                || !(code.get(idx + 2) instanceof LdcInsnNode ldc && ldc.cst instanceof String text)
                || code.get(idx + 3).getOpcode() != Opcodes.AASTORE) {
                return null;
            }
            entries.add(text);
            idx += 4;
        }
        if (idx + 2 > code.size()
            || !(code.get(idx) instanceof MethodInsnNode create && create.getOpcode() == Opcodes.INVOKESTATIC
                && create.owner.equals("org/codehaus/groovy/runtime/ScriptBytecodeAdapter")
                && create.name.equals("createList")
                && create.desc.equals("([Ljava/lang/Object;)Ljava/util/List;"))
            || !(code.get(idx + 1) instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
                && put.owner.equals(owner) && put.name.equals(fieldName)
                && put.desc.equals("Ljava/util/List;"))) {
            return null;
        }
        return new ParsedList(entries, idx + 2);
    }

    private static boolean matchesWhitelistNames(final java.util.List<String> entries,
        final java.util.Set<String> declaredNames, final boolean emptySentinel) {
        if (declaredNames.isEmpty()) {
            return emptySentinel
                ? entries.size() == 1 && "$_NO_BINDABLE_PROPERTIES_$".equals(entries.getFirst())
                : entries.isEmpty();
        }
        final var allowed = new java.util.HashSet<String>();
        for (final String name : declaredNames) {
            allowed.add(name);
            allowed.add(name + ".id");
            allowed.add(name + "Id");
        }
        final var seen = new java.util.HashSet<String>();
        for (final String entry : entries) {
            if (!allowed.contains(entry) || !seen.add(entry)) {
                return false;
            }
        }
        return seen.containsAll(declaredNames);
    }

    private static boolean isClassLdc(final AbstractInsnNode insn, final String internalName) {
        return insn instanceof LdcInsnNode ldc
            && ldc.cst instanceof Type type
            && type.getSort() == Type.OBJECT
            && internalName.equals(type.getInternalName());
    }

    private static int intConstant(final AbstractInsnNode insn) {
        return switch (insn) {
            case InsnNode n when n.getOpcode() >= Opcodes.ICONST_0 && n.getOpcode() <= Opcodes.ICONST_5 ->
                n.getOpcode() - Opcodes.ICONST_0;
            case IntInsnNode n when n.getOpcode() == Opcodes.BIPUSH || n.getOpcode() == Opcodes.SIPUSH -> n.operand;
            case LdcInsnNode n when n.cst instanceof Integer number -> number;
            default -> -1;
        };
    }

    private static boolean calls(final AbstractInsnNode instruction, final String owner, final String name,
        final String desc, final boolean itf) {
        return instruction instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
            && call.desc.equals(desc) && call.itf == itf;
    }
}

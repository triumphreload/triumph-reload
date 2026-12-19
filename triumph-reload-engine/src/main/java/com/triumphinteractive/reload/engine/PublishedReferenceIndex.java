package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/** Read-only dependencies and inlinable constants in the currently published class files. */
final class PublishedReferenceIndex {
    private static final Pattern DESCRIPTOR_CLASS = Pattern.compile("L([\\w/$]+)(?=[;<])");
    private final Map<String, Set<String>> dependents;
    private final Map<String, Set<String>> namedOnly;
    private final Map<String, Set<String>> parents;
    private final Map<String, Set<String>> members;
    private final Set<String> constantOwners;
    private final Map<String, Stamp> stamps;

    private PublishedReferenceIndex(
        final Map<String, Set<String>> dependents,
        final Map<String, Set<String>> namedOnly,
        final Map<String, Set<String>> parents,
        final Map<String, Set<String>> members,
        final Set<String> constantOwners,
        final Map<String, Stamp> stamps
    ) {
        this.dependents = Map.copyOf(dependents);
        namedOnly.replaceAll((ignored, names) -> Set.copyOf(names));
        this.namedOnly = Map.copyOf(namedOnly);
        this.parents = Map.copyOf(parents);
        this.members = Map.copyOf(members);
        this.constantOwners = Set.copyOf(constantOwners);
        this.stamps = Map.copyOf(stamps);
    }

    static PublishedReferenceIndex scan(final Path outputDirectory) throws IOException {
        final Map<String, byte[]> bytesByName = new HashMap<>();
        final Map<String, Stamp> stamps = new HashMap<>();
        for (final Path file : classFiles(outputDirectory)) {
            final String className = name(outputDirectory, file);
            bytesByName.put(className, Files.readAllBytes(file));
            stamps.put(className, stamp(file));
        }
        final Set<String> known = Set.copyOf(bytesByName.keySet());
        final Map<String, Set<String>> reverse = new HashMap<>();
        final Map<String, Set<String>> namedOnly = new HashMap<>();
        final Map<String, Set<String>> parents = new HashMap<>();
        final Map<String, Set<String>> members = new HashMap<>();
        final Set<String> constantOwners = new HashSet<>();
        for (final Map.Entry<String, byte[]> entry : bytesByName.entrySet()) {
            final byte[] bytes = entry.getValue();
            for (final String reference : references(bytes, known, entry.getKey(), namedOnly)) {
                reverse.computeIfAbsent(reference, ignored -> new HashSet<>()).add(entry.getKey());
            }
            parents.put(entry.getKey(), parentsOf(bytes));
            members.put(entry.getKey(), memberNames(bytes));
            if (!constants(bytes).isEmpty()) {
                constantOwners.add(entry.getKey());
            }
        }
        reverse.replaceAll((ignored, names) -> Set.copyOf(names));
        parents.replaceAll((ignored, names) -> Set.copyOf(names));
        return new PublishedReferenceIndex(reverse, namedOnly, parents, members, constantOwners, stamps);
    }

    boolean matches(final Path outputDirectory) throws IOException {
        final Map<String, Stamp> current = new HashMap<>();
        // Directory enumeration already supplied attributes for ordinary files. Avoid
        // opening every class twice more on the reload path to obtain the same information.
        if (Files.isDirectory(outputDirectory)) {
            Files.walkFileTree(outputDirectory, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                    throws IOException {
                    if (file.getFileName().toString().endsWith(".class")) {
                        if (attributes.isRegularFile()) {
                            current.put(name(outputDirectory, file), new Stamp(attributes.size(), attributes.lastModifiedTime()));
                        } else if (attributes.isSymbolicLink() && Files.isRegularFile(file)) {
                            current.put(name(outputDirectory, file), stamp(file));
                        }
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        }
        return stamps.equals(current);
    }

    Set<String> dependentsOf(final String binaryName) {
        return dependents.getOrDefault(binaryName, Set.of());
    }

    boolean contains(final String binaryName) {
        return stamps.containsKey(binaryName);
    }

    Set<String> ancestorsOf(final String binaryName) {
        final Set<String> found = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(
            parents.getOrDefault(binaryName, Set.of()));
        while (!pending.isEmpty()) {
            final String parent = pending.removeFirst();
            if (found.add(parent)) {
                pending.addAll(parents.getOrDefault(parent, Set.of()));
            }
        }
        return Set.copyOf(found);
    }

    /** Field shadowing or a new supertype can change inherited constants absent from caller bytecode. */
    boolean mayChangeInheritedConstant(final byte[] previous, final byte[] current) {
        return mayChangeInheritedConstant(previous, current, false);
    }

    boolean mayChangeInheritedConstant(final byte[] previous, final byte[] current,
                                       final boolean equivalentHierarchy) {
        if (equivalentHierarchy ? fields(previous).equals(fields(current)) : !changedFieldOrHierarchy(previous, current)) {
            return false;
        }
        final Set<String> visited = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(parentsOf(previous));
        pending.addAll(parentsOf(current));
        pending.addAll(subclassesOf(new ClassReader(previous).getClassName().replace('/', '.')));
        while (!pending.isEmpty()) {
            final String parent = pending.removeFirst();
            if (!visited.add(parent)) {
                continue;
            }
            if (contains(parent)) {
                if (constantOwners.contains(parent)) {
                    return true;
                }
                pending.addAll(parents.getOrDefault(parent, Set.of()));
            } else {
                try (var input = PublishedReferenceIndex.class.getClassLoader()
                    .getResourceAsStream(parent.replace('.', '/') + ".class")) {
                    if (input == null) {
                        return true;
                    }
                    final byte[] bytes = input.readAllBytes();
                    if (!constants(bytes).isEmpty()) {
                        return true;
                    }
                    pending.addAll(parentsOf(bytes));
                } catch (final IOException | RuntimeException unreadable) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Published classes that extend or implement {@code binaryName}, including indirect subclasses. */
    Set<String> subclassesOf(final String binaryName) {
        final Set<String> found = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
        parents.forEach((className, supers) -> {
            if (supers.contains(binaryName)) {
                pending.add(className);
            }
        });
        while (!pending.isEmpty()) {
            final String child = pending.removeFirst();
            if (!found.add(child)) {
                continue;
            }
            parents.forEach((className, supers) -> {
                if (supers.contains(child)) {
                    pending.add(className);
                }
            });
        }
        return Set.copyOf(found);
    }

    /** New members must not rebind inherited names, including names erased from caller bytecode. */
    boolean safeInstanceFieldAdditions(final byte[] previous, final byte[] current) {
        return unsafeMemberAdditionReason(previous, current) == null;
    }

    /** Null means the existing member-addition proof succeeded; otherwise names its failing guard. */
    String unsafeMemberAdditionReason(final byte[] previous, final byte[] current) {
        final Map<String, Integer> before = fieldAccess(previous);
        final Map<String, Integer> after = fieldAccess(current);
        if (!after.entrySet().containsAll(before.entrySet())) {
            return "field-removed-or-access-changed";
        }
        final Set<String> added = new HashSet<>();
        for (final Map.Entry<String, Integer> field : after.entrySet()) {
            if (!before.containsKey(field.getKey())) {
                if ((field.getValue() & Opcodes.ACC_STATIC) != 0) {
                    return "static-field-added:" + field.getKey();
                }
                added.add(field.getKey().substring(0, field.getKey().indexOf(':')));
            }
        }
        final Set<String> previousMethods = methods(previous);
        final Set<String> currentMethods = methods(current);
        if (!currentMethods.containsAll(previousMethods)) {
            return "method-removed-or-descriptor-or-access-changed";
        }
        for (final String method : currentMethods) {
            if (!previousMethods.contains(method)) {
                final String name = method.substring(0, method.indexOf(':'));
                added.add(name);
                final String prefix = name.startsWith("is") ? "is"
                    : name.startsWith("get") ? "get" : name.startsWith("set") ? "set" : null;
                if (prefix != null && name.length() > prefix.length()) {
                    added.add(java.beans.Introspector.decapitalize(name.substring(prefix.length())));
                }
            }
        }
        if (added.isEmpty()) {
            return null;
        }
        return unsafeAddedNames(previous, added);
    }

    String simultaneousAdditionBlock(final byte[] previous, final byte[] current) {
        final Set<String> added = new HashSet<>();
        final Map<String, Integer> beforeFields = fieldAccess(previous);
        final Map<String, Integer> afterFields = fieldAccess(current);
        for (final Map.Entry<String, Integer> field : afterFields.entrySet()) {
            if (!beforeFields.containsKey(field.getKey())) {
                if ((field.getValue() & Opcodes.ACC_STATIC) != 0) {
                    return "static-field-added:" + field.getKey();
                }
                added.add(field.getKey().substring(0, field.getKey().indexOf(':')));
            }
        }
        final Set<String> previousSignatures = methodSignatures(previous);
        final Set<String> currentSignatures = methodSignatures(current);
        final Set<String> previousNames = new HashSet<>();
        final Set<String> retainedNames = new HashSet<>();
        for (final String signature : previousSignatures) {
            previousNames.add(signatureName(signature));
        }
        for (final String signature : currentSignatures) {
            if (previousSignatures.contains(signature)) {
                retainedNames.add(signatureName(signature));
            }
        }
        for (final String signature : currentSignatures) {
            if (previousSignatures.contains(signature)) {
                continue;
            }
            final String name = signatureName(signature);
            // Replacing every previous descriptor is a signature edit. An overload keeps one.
            if (previousNames.contains(name) && !retainedNames.contains(name)) {
                continue;
            }
            added.add(name);
            final String prefix = name.startsWith("is") ? "is"
                : name.startsWith("get") ? "get" : name.startsWith("set") ? "set" : null;
            if (prefix != null && name.length() > prefix.length()) {
                added.add(java.beans.Introspector.decapitalize(name.substring(prefix.length())));
            }
        }
        if (added.isEmpty()) {
            return null;
        }
        return unsafeAddedNames(previous, added);
    }

    private String unsafeAddedNames(final byte[] previous, final Set<String> added) {
        final String changed = new ClassReader(previous).getClassName().replace('/', '.');
        // A field can shadow this class's own member type, even in an inlined annotation.
        final Set<String> ownTypes = memberTypeNames(previous);
        if (added.stream().anyMatch(ownTypes::contains)) {
            return "own-member-type-shadowed";
        }
        // Any application ancestor makes additions unsafe: old callers can name only that ancestor.
        // Library ancestors are inspected below; missing evidence also fails closed.
        final String applicationAncestor = ancestorsOf(changed).stream().filter(this::contains).sorted().findFirst().orElse(null);
        if (applicationAncestor != null) {
            return "application-ancestor:" + applicationAncestor;
        }
        final Set<String> visited = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(parentsOf(previous));
        for (final String subclass : subclassesOf(changed)) {
            final Set<String> declared = members.get(subclass);
            if (declared == null || added.stream().anyMatch(declared::contains)) {
                return "subclass-member-conflict:" + subclass;
            }
            pending.addAll(parents.getOrDefault(subclass, Set.of()));
        }
        while (!pending.isEmpty()) {
            final String parent = pending.removeFirst();
            if (!visited.add(parent)) {
                continue;
            }
            final Set<String> inherited;
            if (contains(parent)) {
                inherited = members.get(parent);
                pending.addAll(parents.getOrDefault(parent, Set.of()));
            } else {
                try (var input = PublishedReferenceIndex.class.getClassLoader()
                    .getResourceAsStream(parent.replace('.', '/') + ".class")) {
                    if (input == null) {
                        return "library-ancestor-unreadable:" + parent;
                    }
                    final byte[] bytes = input.readAllBytes();
                    inherited = memberNames(bytes);
                    pending.addAll(parentsOf(bytes));
                } catch (final IOException | RuntimeException unreadable) {
                    return "library-ancestor-unreadable:" + parent;
                }
            }
            if (inherited == null || added.stream().anyMatch(inherited::contains)) {
                return "inherited-member-conflict:" + parent + ":"
                    + (inherited == null ? "unknown" : added.stream().filter(inherited::contains).sorted().toList());
            }
        }
        return null;
    }

    String signatureClosureBlock(final byte[] previous, final byte[] current) {
        if (sourceRetentionAnnotation(previous) || sourceRetentionAnnotation(current)) {
            return "source-retention-annotation";
        }
        final Set<String> changedNames = changedMethodNames(previous, current);
        if (changedNames.isEmpty()) {
            return "signature-methods-unreadable";
        }
        final Set<String> visited = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(parentsOf(previous));
        while (!pending.isEmpty()) {
            final String parent = pending.removeFirst();
            if (!visited.add(parent)) {
                continue;
            }
            final Set<String> declared;
            if (contains(parent)) {
                declared = members.get(parent);
                if (declared == null) {
                    return "signature-ancestor-unreadable:" + parent;
                }
                pending.addAll(parents.getOrDefault(parent, Set.of()));
            } else {
                try (var input = PublishedReferenceIndex.class.getClassLoader()
                    .getResourceAsStream(parent.replace('.', '/') + ".class")) {
                    if (input == null) {
                        return "signature-ancestor-missing:" + parent;
                    }
                    final byte[] bytes = input.readAllBytes();
                    declared = memberNames(bytes);
                    pending.addAll(parentsOf(bytes));
                } catch (final IOException | RuntimeException unreadable) {
                    return "signature-ancestor-unreadable:" + parent;
                }
            }
            if (changedNames.stream().anyMatch(declared::contains)) {
                return "signature-ancestor-name:" + parent;
            }
        }
        return null;
    }

    private static Set<String> changedMethodNames(final byte[] previous, final byte[] current) {
        final Set<String> before = methods(previous);
        final Set<String> after = methods(current);
        final Set<String> names = new HashSet<>();
        for (final String method : before) {
            if (!after.contains(method)) {
                names.add(method.substring(0, method.indexOf(':')));
            }
        }
        return names;
    }

    private static boolean sourceRetentionAnnotation(final byte[] bytes) {
        final boolean[] annotation = {false};
        final boolean[] source = {false};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(
                final int version, final int access, final String name, final String signature,
                final String superName, final String[] interfaces
            ) {
                annotation[0] = (access & Opcodes.ACC_ANNOTATION) != 0;
            }

            @Override
            public org.objectweb.asm.AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
                if (!annotation[0] || !"Ljava/lang/annotation/Retention;".equals(descriptor)) {
                    return null;
                }
                return new org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitEnum(final String name, final String descriptor, final String value) {
                        source[0] |= "SOURCE".equals(value);
                    }

                    @Override
                    public void visit(final String name, final Object value) {
                        source[0] |= "SOURCE".equals(String.valueOf(value));
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return annotation[0] && source[0];
    }

    private static Set<String> methods(final byte[] bytes) {
        final Set<String> methods = new HashSet<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(
                final int access, final String name, final String descriptor, final String signature,
                final String[] exceptions
            ) {
                if (!name.startsWith("<")) {
                    methods.add(name + ':' + descriptor + ':' + access);
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return methods;
    }

    private static Set<String> methodSignatures(final byte[] bytes) {
        final Set<String> signatures = new HashSet<>();
        for (final String method : methods(bytes)) {
            signatures.add(method.substring(0, method.lastIndexOf(':')));
        }
        return signatures;
    }

    private static String signatureName(final String signature) {
        return signature.substring(0, signature.indexOf(':'));
    }

    /**
     * Returns a copy with only {@code publishedNames} re-read from disk. Other class stamps are kept,
     * so this stays valid across a reload that published just those classes.
     */
    PublishedReferenceIndex replacing(final Path outputDirectory, final Set<String> publishedNames) throws IOException {
        final Set<String> nextNames = new HashSet<>(stamps.keySet());
        boolean universeChanged = false;
        for (final String published : publishedNames) {
            final Path file = outputDirectory.resolve(published.replace('.', '/') + ".class");
            if (Files.isRegularFile(file)) {
                universeChanged |= nextNames.add(published);
            } else {
                universeChanged |= nextNames.remove(published);
            }
        }
        // A new or removed class changes which strings count as references, including strings in
        // classes this reload did not republish. Incremental replacement cannot see those.
        if (universeChanged) {
            return scan(outputDirectory);
        }
        final Set<String> known = Set.copyOf(stamps.keySet());
        final Map<String, Set<String>> reverse = new HashMap<>();
        dependents.forEach((reference, names) -> reverse.put(reference, new HashSet<>(names)));
        final Map<String, Set<String>> nextNamedOnly = new HashMap<>();
        namedOnly.forEach((reference, names) -> nextNamedOnly.put(reference, new HashSet<>(names)));
        final Map<String, Set<String>> nextParents = new HashMap<>(parents);
        final Map<String, Set<String>> nextMembers = new HashMap<>(members);
        final Set<String> nextConstantOwners = new HashSet<>(constantOwners);
        final Map<String, Stamp> nextStamps = new HashMap<>(stamps);
        for (final String published : publishedNames) {
            reverse.values().forEach(names -> names.remove(published));
            nextNamedOnly.values().forEach(names -> names.remove(published));
            nextConstantOwners.remove(published);
            final Path file = outputDirectory.resolve(published.replace('.', '/') + ".class");
            if (!Files.isRegularFile(file)) {
                nextStamps.remove(published);
                nextParents.remove(published);
                nextMembers.remove(published);
                continue;
            }
            final byte[] bytes = Files.readAllBytes(file);
            nextStamps.put(published, stamp(file));
            nextParents.put(published, parentsOf(bytes));
            nextMembers.put(published, memberNames(bytes));
            if (!constants(bytes).isEmpty()) {
                nextConstantOwners.add(published);
            }
            for (final String reference : references(bytes, known, published, nextNamedOnly)) {
                reverse.computeIfAbsent(reference, ignored -> new HashSet<>()).add(published);
            }
        }
        reverse.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        reverse.replaceAll((ignored, names) -> Set.copyOf(names));
        nextNamedOnly.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        nextParents.replaceAll((ignored, names) -> Set.copyOf(names));
        return new PublishedReferenceIndex(reverse, nextNamedOnly, nextParents, nextMembers, nextConstantOwners, nextStamps);
    }

    static boolean changedInlinedConstant(final byte[] previous, final byte[] current) {
        if (previous == null || current == null) {
            return true;
        }
        try {
            final Map<String, Object> before = constants(previous);
            final Map<String, Object> after = constants(current);
            return !before.equals(after);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    static boolean changedFieldOrHierarchy(final byte[] previous, final byte[] current) {
        return changedHierarchy(previous, current) || !fields(previous).equals(fields(current));
    }

    static boolean changedHierarchy(final byte[] previous, final byte[] current) {
        final ClassReader before = new ClassReader(previous);
        final ClassReader after = new ClassReader(current);
        return !java.util.Objects.equals(before.getSuperName(), after.getSuperName())
            || !java.util.Arrays.equals(before.getInterfaces(), after.getInterfaces());
    }

    private static Set<String> fields(final byte[] bytes) {
        final Set<String> fields = new HashSet<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                final int access, final String name, final String descriptor, final String signature, final Object value
            ) {
                fields.add(name + ':' + descriptor + ':' + (access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)));
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return fields;
    }

    private static Map<String, Integer> fieldAccess(final byte[] bytes) {
        final Map<String, Integer> fields = new HashMap<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                final int access, final String name, final String descriptor, final String signature, final Object value
            ) {
                fields.put(name + ':' + descriptor, access);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return fields;
    }

    private static Set<String> memberTypeNames(final byte[] bytes) {
        final ClassReader reader = new ClassReader(bytes);
        final Set<String> names = new HashSet<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitInnerClass(final String name, final String outerName, final String innerName,
                final int access) {
                if (reader.getClassName().equals(outerName) && innerName != null) {
                    names.add(innerName);
                }
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return names;
    }

    private static Set<String> memberNames(final byte[] bytes) {
        final ClassReader reader = new ClassReader(bytes);
        final Set<String> names = new HashSet<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                final int access, final String name, final String descriptor, final String signature, final Object value
            ) {
                names.add(name);
                return null;
            }

            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(
                final int access, final String name, final String descriptor, final String signature,
                final String[] exceptions
            ) {
                names.add(name);
                final String prefix = name.startsWith("is") ? "is"
                    : name.startsWith("get") ? "get" : name.startsWith("set") ? "set" : null;
                if (prefix != null && name.length() > prefix.length()) {
                    names.add(java.beans.Introspector.decapitalize(name.substring(prefix.length())));
                }
                return null;
            }

            @Override
            public void visitInnerClass(final String name, final String outerName, final String innerName,
                final int access) {
                if (reader.getClassName().equals(outerName) && innerName != null) {
                    names.add(innerName);
                }
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return Set.copyOf(names);
    }

    private static Map<String, Object> constants(final byte[] bytes) {
        final Map<String, Object> values = new HashMap<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                final int access, final String name, final String descriptor, final String signature, final Object value
            ) {
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)
                    && (descriptor.length() == 1 && "ZBCSIJFD".contains(descriptor)
                        || "Ljava/lang/String;".equals(descriptor))
                    && value != null) {
                    values.put(name + ':' + descriptor, value);
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return values;
    }

    private static Set<String> parentsOf(final byte[] bytes) {
        final ClassReader reader = new ClassReader(bytes);
        final Set<String> parents = new HashSet<>();
        if (reader.getSuperName() != null) {
            parents.add(reader.getSuperName().replace('/', '.'));
        }
        for (final String iface : reader.getInterfaces()) {
            parents.add(iface.replace('/', '.'));
        }
        return parents;
    }

    private static Set<String> references(final byte[] bytes, final Set<String> knownNames,
        final String caller, final Map<String, Set<String>> namedOnly) {
        final Set<String> named = new HashSet<>();
        final ClassReader reader = new ClassReader(bytes);
        final Set<String> names = new HashSet<>();
        final char[] buffer = new char[reader.getMaxStringLength()];
        // Constant-pool Class entries include instruction owners, casts, allocations, handles,
        // invokedynamic bootstrap owners and array element classes, even when absent from signatures.
        // Scan UTF8 descriptors/signatures as well: a type may occur solely in a field, method,
        // annotation or generic signature without a CONSTANT_Class entry. Groovy call sites also
        // name their target as a plain string, so an exact or qualified application class name in a
        // UTF8 constant is a reference too.
        for (int item = 1; item < reader.getItemCount(); item++) {
            final int offset = reader.getItem(item);
            if (offset == 0) {
                continue; // second slot of a long/double
            }
            final int tag = bytes[offset - 1] & 0xff;
            if (tag == 7) {
                addType(names, ((org.objectweb.asm.Type) reader.readConst(item, buffer)).getInternalName());
            } else if (tag == 1) {
                final String text;
                try {
                    text = new java.io.DataInputStream(new java.io.ByteArrayInputStream(
                        bytes, offset, bytes.length - offset)).readUTF();
                } catch (final IOException invalidUtf) {
                    throw new IllegalArgumentException("Invalid class constant pool", invalidUtf);
                }
                if (text != null) {
                    final Matcher matches = DESCRIPTOR_CLASS.matcher(text);
                    while (matches.find()) {
                        addType(names, matches.group(1));
                    }
                    addNamedReferences(named, text, knownNames);
                }
            }
        }
        for (final String name : named) {
            if (names.add(name)) {
                namedOnly.computeIfAbsent(name, ignored -> new HashSet<>()).add(caller);
            }
        }
        return names;
    }

    /** An unchanged Java string naming a class will resolve it again in the replacement
     * context. It is not a Java linkage. Keep actual type references, all Groovy references,
     * and unknown ownership. GORM also checks source mentions and static imports independently. */
    Set<String> compileDependentsOf(final String name, final Map<String, Set<Path>> owners) {
        final Set<String> result = new HashSet<>(dependentsOf(name));
        for (final String caller : namedOnly.getOrDefault(name, Set.of())) {
            final Set<Path> paths = owners.getOrDefault(caller, Set.of());
            if (paths.size() == 1 && paths.iterator().next().toString().endsWith(".java")) {
                result.remove(caller);
            }
        }
        return result;
    }

    /**
     * Records application classes named by a constant-pool string. The whole string matches a
     * binary or internal name, and so does each dotted or slashed token inside it. Bare words are
     * not scanned, because those are usually method names.
     */
    private static void addNamedReferences(
        final Set<String> names,
        final String text,
        final Set<String> knownNames
    ) {
        addKnownName(names, text, knownNames);
        int start = -1;
        for (int index = 0; index <= text.length(); index++) {
            final boolean nameCharacter = index < text.length() && isQualifiedNameCharacter(text.charAt(index));
            if (nameCharacter) {
                if (start < 0) {
                    start = index;
                }
            } else if (start >= 0) {
                addQualifiedToken(names, text.substring(start, index), knownNames);
                start = -1;
            }
        }
    }

    private static void addQualifiedToken(
        final Set<String> names,
        final String token,
        final Set<String> knownNames
    ) {
        if (token.indexOf('.') < 0 && token.indexOf('/') < 0) {
            return;
        }
        addKnownName(names, token, knownNames);
    }

    private static void addKnownName(final Set<String> names, final String token, final Set<String> knownNames) {
        final String binary = token.replace('/', '.');
        if (knownNames.contains(binary) || knownNames.contains(token)) {
            names.add(binary);
        }
    }

    private static boolean isQualifiedNameCharacter(final char character) {
        return Character.isLetterOrDigit(character) || character == '_' || character == '$'
            || character == '.' || character == '/';
    }

    private static void addType(final Set<String> names, final String internal) {
        if (internal == null) {
            return;
        }
        if (internal.startsWith("[")) {
            final Matcher matches = DESCRIPTOR_CLASS.matcher(internal);
            while (matches.find()) {
                addType(names, matches.group(1));
            }
        } else {
            names.add(internal.replace('/', '.'));
        }
    }

    private static String name(final Path root, final Path file) {
        final String relative = root.relativize(file).toString();
        return relative.substring(0, relative.length() - 6).replace('/', '.').replace('\\', '.');
    }

    private static Stamp stamp(final Path file) throws IOException {
        final BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        return new Stamp(attributes.size(), attributes.lastModifiedTime());
    }

    private static java.util.List<Path> classFiles(final Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return java.util.List.of();
        }
        try (Stream<Path> files = Files.find(root, Integer.MAX_VALUE,
            (file, attrs) -> file.getFileName().toString().endsWith(".class")
                && (attrs.isRegularFile() || attrs.isSymbolicLink() && Files.isRegularFile(file)))) {
            return files.toList();
        }
    }

    private record Stamp(long size, java.nio.file.attribute.FileTime modified) { }
}

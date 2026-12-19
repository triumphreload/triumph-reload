package com.triumphinteractive.reload.spring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Array;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Hashes the bean-discovery-relevant shape of compiled application output.
 *
 * <p>Every class contributes its binary name, access flags, declared superclass and interface
 * names, type-level annotations (descriptors plus bytecode-present attribute values), each method
 * that carries at least one annotation (access, name, descriptor, and those annotations with
 * attribute values), and {@code AnnotationDefault} values declared on annotation types. Discovery
 * resources under {@code META-INF/spring.factories} and {@code META-INF/spring/} in compiled and
 * resource output directories are hashed too. Explicit ordered dependency files are hashed as
 * complete byte streams. Method bodies, unannotated members, timestamps, and sizes
 * are outside the key, so method-body and unannotated-member-only edits keep it stable. Adding,
 * removing, or re-annotating a class, adding a {@code @Bean} method, changing a bytecode-present
 * attribute on a captured type-level or method-declaration annotation, changing a declared
 * supertype name, changing class access flags, changing an annotation default, or changing a
 * discovery resource changes it. This differs from {@link ClasspathHasher}, which cheaply
 * detects that any compiled output changed.</p>
 *
 * <p>Interfaces, type-level annotations, annotated methods, and each method's own annotations are
 * all recorded in DECLARATION ORDER, never sorted, because Spring observes each of those orders.
 * It traverses declared interfaces in order for interface {@code @Import} and default
 * {@code @Bean} discovery, restores ASM declaration order for {@code @Bean} methods and registers
 * them sequentially, and collects meta-{@code @Import} candidates from declared annotations into
 * insertion-ordered sets. A reorder alone can therefore change which definition wins, so it must
 * change the key. Class entries are grouped by output-root precedence and sorted by their encoded
 * key within each root, so filesystem walk order cannot affect the digest while caller order can.</p>
 *
 * <p>Supertypes are recorded by NAME only. Dependency files supplied by the caller are hashed in
 * classpath order, so any dependency-jar byte change invalidates the key without interpreting or
 * reordering that classpath.</p>
 *
 * <p>This is selected discovery metadata, not a complete one. Property sources, active profiles,
 * and evaluated condition outcomes remain outside the key. A matching digest is not a license to
 * skip component scanning.</p>
 */
public final class ComponentSetHasher {
    private static final int CLASS_READER_FLAGS = ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES;

    private ComponentSetHasher() {
    }

    /**
     * Hashes class files and Spring discovery resources below the supplied output directories.
     *
     * @param outputDirectories application output directories
     * @return a deterministic SHA-256 hexadecimal digest
     */
    public static String hash(final List<Path> outputDirectories) {
        return hash(outputDirectories, List.of(), List.of());
    }

    /**
     * Hashes class output, resource output, and explicit dependencies in their supplied precedence order.
     *
     * @param outputDirectories application class output directories
     * @param resourceDirectories application resource output directories
     * @param dependencyInputs ordered dependency files, normally runtime classpath jars
     * @return a deterministic SHA-256 hexadecimal digest
     */
    public static String hash(
            final List<Path> outputDirectories,
            final List<Path> resourceDirectories,
            final List<Path> dependencyInputs) {
        Objects.requireNonNull(outputDirectories, "outputDirectories");
        Objects.requireNonNull(resourceDirectories, "resourceDirectories");
        Objects.requireNonNull(dependencyInputs, "dependencyInputs");
        final List<ClassMetadata> metadata = new ArrayList<>();
        final List<ResourceMetadata> resources = new ArrayList<>();
        for (int index = 0; index < outputDirectories.size(); index++) {
            final Path outputDirectory = outputDirectories.get(index);
            final Path normalized = Objects.requireNonNull(outputDirectory, "outputDirectories entry")
                    .toAbsolutePath().normalize();
            collectClassFiles(metadata, index, normalized);
            collectDiscoveryResources(resources, "class-output", index, normalized);
        }
        for (int index = 0; index < resourceDirectories.size(); index++) {
            final Path resourceDirectory = Objects.requireNonNull(
                    resourceDirectories.get(index), "resourceDirectories entry").toAbsolutePath().normalize();
            collectDiscoveryResources(resources, "resource-output", index, resourceDirectory);
        }
        metadata.sort(Comparator.comparingInt(ClassMetadata::rootIndex).thenComparing(ClassMetadata::sortKey));
        resources.sort(Comparator.comparing(ResourceMetadata::relativePath)
                .thenComparing(ResourceMetadata::rootKind)
                .thenComparingInt(ResourceMetadata::rootIndex));
        return digest(metadata, resources, dependencyInputs);
    }

    /** Returns regular jar files from the current process classpath in classpath order. */
    public static List<Path> runtimeClasspathDependencies() {
        return Arrays.stream(System.getProperty("java.class.path", "").split(java.util.regex.Pattern.quote(File.pathSeparator)))
                .filter(entry -> !entry.isBlank())
                .map(Path::of)
                .map(Path::toAbsolutePath)
                .map(Path::normalize)
                .filter(path -> path.getFileName() != null && path.getFileName().toString().endsWith(".jar"))
                .filter(Files::isRegularFile)
                .toList();
    }

    private static void collectDiscoveryResources(
            final List<ResourceMetadata> resources,
            final String rootKind,
            final int rootIndex,
            final Path outputDirectory) {
        if (!Files.exists(outputDirectory)) {
            return;
        }
        try (var paths = Files.walk(outputDirectory)) {
            paths.filter(Files::isRegularFile).forEach(path -> {
                final String relative = outputDirectory.relativize(path).toString().replace('\\', '/');
                if (isDiscoveryResource(relative)) {
                    try {
                        resources.add(new ResourceMetadata(rootKind, rootIndex, relative, Files.readAllBytes(path)));
                    } catch (final IOException exception) {
                        throw new UncheckedIOException("Cannot read discovery resource " + path, exception);
                    }
                }
            });
        } catch (final IOException exception) {
            throw new UncheckedIOException("Cannot inspect output directory " + outputDirectory, exception);
        }
    }

    private static boolean isDiscoveryResource(final String relativePath) {
        return relativePath.equals("META-INF/spring.factories") || relativePath.startsWith("META-INF/spring/");
    }

    private static void collectClassFiles(
            final List<ClassMetadata> metadata, final int rootIndex, final Path outputDirectory) {
        if (!Files.exists(outputDirectory)) {
            return;
        }
        try (var paths = Files.walk(outputDirectory)) {
            paths.filter(path -> Files.isRegularFile(path) && path.toString().endsWith(".class"))
                    .forEach(path -> metadata.add(readMetadata(rootIndex, path)));
        } catch (final IOException exception) {
            throw new UncheckedIOException("Cannot inspect output directory " + outputDirectory, exception);
        }
    }

    private static ClassMetadata readMetadata(final int rootIndex, final Path classFile) {
        try {
            final ClassReader reader = new ClassReader(Files.readAllBytes(classFile));
            final List<String> typeAnnotations = new ArrayList<>();
            final List<MethodMetadata> annotatedMethods = new ArrayList<>();
            final List<String> annotationDefaults = new ArrayList<>();
            final String superName = reader.getSuperName();
            final List<String> interfaces = Arrays.stream(reader.getInterfaces())
                    .map(name -> name.replace('/', '.'))
                    .toList();
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
                    return new CanonicalAnnotationVisitor(descriptor, visible, typeAnnotations::add);
                }

                @Override
                public MethodVisitor visitMethod(
                        final int access,
                        final String name,
                        final String descriptor,
                        final String signature,
                        final String[] exceptions) {
                    final List<String> methodAnnotations = new ArrayList<>();
                    final String[] defaultValue = new String[1];
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(
                                final String annotationDescriptor, final boolean visible) {
                            return new CanonicalAnnotationVisitor(
                                    annotationDescriptor, visible, methodAnnotations::add);
                        }

                        @Override
                        public AnnotationVisitor visitAnnotationDefault() {
                            return new AnnotationDefaultVisitor(encoded -> defaultValue[0] = encoded);
                        }

                        @Override
                        public void visitEnd() {
                            if (!methodAnnotations.isEmpty()) {
                                annotatedMethods.add(new MethodMetadata(
                                        access, name, descriptor, List.copyOf(methodAnnotations)));
                            }
                            if (defaultValue[0] != null) {
                                annotationDefaults.add(encode("default", name, descriptor, defaultValue[0]));
                            }
                        }
                    };
                }
            }, CLASS_READER_FLAGS);
            return new ClassMetadata(
                    rootIndex,
                    reader.getClassName().replace('/', '.'),
                    reader.getAccess(),
                    superName == null ? "" : superName.replace('/', '.'),
                    List.copyOf(interfaces),
                    List.copyOf(typeAnnotations),
                    List.copyOf(annotatedMethods),
                    List.copyOf(annotationDefaults));
        } catch (final IOException exception) {
            throw new UncheckedIOException("Cannot read class file " + classFile, exception);
        }
    }

    private static String digest(
            final List<ClassMetadata> metadata,
            final List<ResourceMetadata> resources,
            final List<Path> dependencyInputs) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (final ClassMetadata entry : metadata) {
                updateUtf16Frame(digest, entry.sortKey());
            }
            for (final ResourceMetadata resource : resources) {
                updateUtf16Frame(digest, encode(
                        "resource", resource.rootKind(), Integer.toString(resource.rootIndex()), resource.relativePath()));
                updateByteFrame(digest, resource.bytes());
            }
            for (int index = 0; index < dependencyInputs.size(); index++) {
                final Path dependency = Objects.requireNonNull(
                        dependencyInputs.get(index), "dependencyInputs entry").toAbsolutePath().normalize();
                if (!Files.isRegularFile(dependency)) {
                    throw new UncheckedIOException(
                            "Dependency input is not a regular file: " + dependency,
                            new IOException("Not a regular file"));
                }
                updateUtf16Frame(digest, encode(
                        "dependency", Integer.toString(index), dependency.getFileName().toString()));
                try {
                    updateByteFrame(digest, Files.readAllBytes(dependency));
                } catch (final IOException exception) {
                    throw new UncheckedIOException("Cannot read dependency input " + dependency, exception);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /** Frames and writes each UTF-16 code unit so values and unpaired surrogates remain injective. */
    private static void updateUtf16Frame(final MessageDigest digest, final String value) {
        updateLong(digest, value.length());
        for (int index = 0; index < value.length(); index++) {
            final char character = value.charAt(index);
            digest.update((byte) (character >>> 8));
            digest.update((byte) character);
        }
    }

    private static void updateByteFrame(final MessageDigest digest, final byte[] value) {
        updateLong(digest, value.length);
        digest.update(value);
    }

    private static void updateLong(final MessageDigest digest, final long value) {
        for (int shift = Long.SIZE - Byte.SIZE; shift >= 0; shift -= Byte.SIZE) {
            digest.update((byte) (value >>> shift));
        }
    }

    private static String encode(final String kind, final String... values) {
        final StringBuilder encoded = new StringBuilder(kind).append('#').append(values.length).append(':');
        for (final String value : values) {
            encoded.append(value.length()).append(':').append(value);
        }
        return encoded.toString();
    }

    private static String canonicalValue(final Object value) {
        Objects.requireNonNull(value, "annotation value");
        if (value.getClass().isArray()) {
            final int length = Array.getLength(value);
            final String[] elements = new String[length];
            for (int index = 0; index < length; index++) {
                elements[index] = canonicalValue(Array.get(value, index));
            }
            return encode("array", elements);
        }
        if (value instanceof String string) {
            return encode("str", string);
        }
        if (value instanceof Type type) {
            return encode("class", type.getDescriptor());
        }
        if (value instanceof Float number) {
            return encode("float", Integer.toUnsignedString(Float.floatToRawIntBits(number), 16));
        }
        if (value instanceof Double number) {
            return encode("double", Long.toUnsignedString(Double.doubleToRawLongBits(number), 16));
        }
        final String type = switch (value) {
            case Byte ignored -> "byte";
            case Boolean ignored -> "boolean";
            case Character ignored -> "char";
            case Short ignored -> "short";
            case Integer ignored -> "int";
            case Long ignored -> "long";
            default -> throw new IllegalArgumentException("Unsupported annotation value: " + value.getClass().getName());
        };
        return encode(type, value instanceof Character character ? Integer.toString(character) : value.toString());
    }

    private record ClassMetadata(
            int rootIndex,
            String binaryClassName,
            int accessFlags,
            String superClassName,
            List<String> interfaceNames,
            List<String> typeAnnotations,
            List<MethodMetadata> annotatedMethods,
            List<String> annotationDefaults) {
        private String sortKey() {
            final String[] methodKeys = annotatedMethods.stream()
                    .map(MethodMetadata::sortKey)
                    .toArray(String[]::new);
            return encode(
                    "class",
                    Integer.toString(rootIndex),
                    binaryClassName,
                    Integer.toUnsignedString(accessFlags),
                    superClassName,
                    encode("interfaces", interfaceNames.toArray(String[]::new)),
                    encode("type-annotations", typeAnnotations.toArray(String[]::new)),
                    encode("annotated-methods", methodKeys),
                    encode("defaults", annotationDefaults.toArray(String[]::new)));
        }
    }

    private record ResourceMetadata(String rootKind, int rootIndex, String relativePath, byte[] bytes) {
    }

    private record MethodMetadata(int access, String name, String descriptor, List<String> annotations) {
        private String sortKey() {
            return encode(
                    "method",
                    Integer.toUnsignedString(access),
                    name,
                    descriptor,
                    encode("annotations", annotations.toArray(String[]::new)));
        }
    }

    private static final class AnnotationDefaultVisitor extends AnnotationVisitor {
        private String encoded;
        private final Consumer<String> completed;

        private AnnotationDefaultVisitor(final Consumer<String> completed) {
            super(Opcodes.ASM9);
            this.completed = completed;
        }

        @Override
        public void visit(final String ignored, final Object value) {
            encoded = canonicalValue(value);
        }

        @Override
        public void visitEnum(final String ignored, final String enumDescriptor, final String value) {
            encoded = encode("enum", enumDescriptor, value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String ignored, final String annotationDescriptor) {
            return new CanonicalAnnotationVisitor(annotationDescriptor, true, annotation ->
                    encoded = encode("annotation", annotation));
        }

        @Override
        public AnnotationVisitor visitArray(final String ignored) {
            return new CanonicalArrayVisitor(array -> encoded = array);
        }

        @Override
        public void visitEnd() {
            completed.accept(encoded == null ? encode("empty") : encoded);
        }
    }

    private static final class CanonicalAnnotationVisitor extends AnnotationVisitor {
        private final String descriptor;
        private final boolean visible;
        private final TreeMap<String, String> values = new TreeMap<>();
        private final Consumer<String> completed;

        private CanonicalAnnotationVisitor(
                final String descriptor, final boolean visible, final Consumer<String> completed) {
            super(Opcodes.ASM9);
            this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
            this.visible = visible;
            this.completed = Objects.requireNonNull(completed, "completed");
        }

        @Override
        public void visit(final String name, final Object value) {
            values.put(Objects.requireNonNull(name, "annotation element name"), canonicalValue(value));
        }

        @Override
        public void visitEnum(final String name, final String enumDescriptor, final String value) {
            values.put(Objects.requireNonNull(name, "annotation element name"), encode("enum", enumDescriptor, value));
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String name, final String annotationDescriptor) {
            return new CanonicalAnnotationVisitor(annotationDescriptor, true, annotation ->
                    values.put(Objects.requireNonNull(name, "annotation element name"), encode("annotation", annotation)));
        }

        @Override
        public AnnotationVisitor visitArray(final String name) {
            return new CanonicalArrayVisitor(array ->
                    values.put(Objects.requireNonNull(name, "annotation element name"), array));
        }

        @Override
        public void visitEnd() {
            final String visibility = visible ? "runtime-visible" : "runtime-invisible";
            if (values.isEmpty()) {
                completed.accept(encode("annotation", visibility, descriptor));
                return;
            }
            final String[] elements = values.entrySet().stream()
                    .map(entry -> encode("element", entry.getKey(), entry.getValue()))
                    .toArray(String[]::new);
            completed.accept(encode("annotation", visibility, descriptor, encode("elements", elements)));
        }
    }

    private static final class CanonicalArrayVisitor extends AnnotationVisitor {
        private final List<String> values = new ArrayList<>();
        private final Consumer<String> completed;

        private CanonicalArrayVisitor(final Consumer<String> completed) {
            super(Opcodes.ASM9);
            this.completed = completed;
        }

        @Override
        public void visit(final String ignored, final Object value) {
            values.add(canonicalValue(value));
        }

        @Override
        public void visitEnum(final String ignored, final String enumDescriptor, final String value) {
            values.add(encode("enum", enumDescriptor, value));
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String ignored, final String annotationDescriptor) {
            return new CanonicalAnnotationVisitor(annotationDescriptor, true, annotation ->
                    values.add(encode("annotation", annotation)));
        }

        @Override
        public AnnotationVisitor visitArray(final String ignored) {
            return new CanonicalArrayVisitor(values::add);
        }

        @Override
        public void visitEnd() {
            completed.accept(encode("array", values.toArray(String[]::new)));
        }
    }
}
